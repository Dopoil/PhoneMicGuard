package io.github.dopoil.phonemicguard.hook

import io.github.dopoil.phonemicguard.config.HookConfigStore
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Core universal chokepoint inside system_server using modern libxposed Hooker chain:
 * Hooks all overloads of android.media.AudioSystem.setDeviceConnectionState(...).
 *
 * Handles 3.5mm wired, Type-C/USB digital, and optional Bluetooth Classic / LE Audio inputs
 * uniformly across Android 10–16 and all OEM ROMs, while never blocking any output sink.
 */
object AudioSystemHook {

    private data class ParsedInvocation(
        val device: ParsedAudioDevice,
        val stateArgIndex: Int,
        val state: Int,
        val codecFormat: Int
    )

    private data class TrackedInput(
        val key: String,
        val method: Method,
        val argsSnapshot: Array<Any?>,
        val stateArgIndex: Int,
        val device: ParsedAudioDevice,
        @Volatile var blockedByUs: Boolean
    )

    @Volatile
    private var moduleRef: XposedInterface? = null

    private val trackedInputs = ConcurrentHashMap<String, TrackedInput>()

    private val internalReplayGuard = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    private val reentryDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }

    fun install(module: XposedInterface, classLoader: ClassLoader) {
        moduleRef = module
        val audioSystemClass = ReflectUtil.findClassOrNull("android.media.AudioSystem", classLoader)
            ?: ReflectUtil.findClassOrNull("android.media.AudioSystem", null)
        if (audioSystemClass == null) {
            HookDiagnostics.logInfo("AudioSystem class not found!", forceFrameworkLog = true)
            return
        }

        var hookedCount = 0
        for (method in audioSystemClass.declaredMethods) {
            if (method.name != "setDeviceConnectionState") continue
            if (Modifier.isAbstract(method.modifiers)) continue

            runCatching {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (internalReplayGuard.get() == true) {
                            return@intercept chain.proceed()
                        }

                        val depth = reentryDepth.get() ?: 0
                        if (depth > 0) {
                            return@intercept chain.proceed()
                        }

                        reentryDepth.set(depth + 1)
                        try {
                            val blockedReturnStatus = runCatching {
                                evaluateAndTrack(method, chain.args.toTypedArray())
                            }.onFailure { t ->
                                HookDiagnostics.logError("AudioSystem.setDeviceConnectionState", t)
                            }.getOrNull()

                            if (blockedReturnStatus != null) {
                                blockedReturnStatus
                            } else {
                                chain.proceed()
                            }
                        } finally {
                            reentryDepth.set(depth)
                        }
                    }
                hookedCount++
                val sig = method.parameterTypes.joinToString(",") { it.simpleName }
                HookDiagnostics.recordHookPoint("AudioSystem.setDeviceConnectionState($sig)")
            }.onFailure { t ->
                HookDiagnostics.logError("hook AudioSystem.setDeviceConnectionState", t)
            }
        }

        if (hookedCount == 0) {
            HookDiagnostics.logInfo(
                "Warning: no AudioSystem.setDeviceConnectionState overload hooked",
                forceFrameworkLog = true
            )
        }
    }

    /**
     * Evaluates an AudioSystem.setDeviceConnectionState invocation.
     * Returns null when the call should proceed normally, or a status code (AUDIO_STATUS_OK for
     * Bluetooth inputs, AUDIO_STATUS_ERROR for wired/USB inputs) when intercepted.
     */
    private fun evaluateAndTrack(method: Method, args: Array<Any?>): Int? {
        val parsed = parseInvocation(args) ?: return null
        val device = parsed.device
        val state = parsed.state
        val config = HookConfigStore.current()

        // 1. Track USB audio outputs so combo USB-C dongles/earphones are distinguished from pure USB mics
        if (device.isUsbOutput) {
            if (state == AudioDeviceConstants.DEVICE_STATE_AVAILABLE) {
                UsbAudioCardRegistry.registerOutputCard(device.address, "audio_sys_out")
                if (config.verboseLog) {
                    HookDiagnostics.logInfo("USB output ON: ${device.summary()}", forceFrameworkLog = true)
                }
            } else if (state == AudioDeviceConstants.DEVICE_STATE_UNAVAILABLE) {
                UsbAudioCardRegistry.unregisterOutputCard(device.address, "audio_sys_out")
                if (config.verboseLog) {
                    HookDiagnostics.logInfo("USB output OFF: ${device.summary()}", forceFrameworkLog = true)
                }
            }
            return null
        }

        // 2. Passively observe Bluetooth outputs (A2DP / LE Audio) for codec telemetry — NEVER block outputs!
        if (device.isBluetooth && device.isOutput) {
            BluetoothAudioHook.onBluetoothOutputConnectionEvent(device, state, parsed.codecFormat)
            return null
        }

        if (!device.isInput) return null

        val key = device.stableKey()

        // 3. ALWAYS allow UNAVAILABLE (disconnect) to avoid stale state / stuck icons
        if (state == AudioDeviceConstants.DEVICE_STATE_UNAVAILABLE) {
            trackedInputs.remove(key)
            if (config.verboseLog) {
                HookDiagnostics.logInfo("Input disconnect pass-through: ${device.summary()}", forceFrameworkLog = true)
            }
            return null
        }

        if (state != AudioDeviceConstants.DEVICE_STATE_AVAILABLE) return null

        val inCellularCall = BluetoothAudioHook.isInCellularCall()
        val decision = AudioDeviceMatcher.evaluateInputConnection(
            device = device,
            config = config,
            usbRegistry = UsbAudioCardRegistry,
            inCellularCall = inCellularCall
        )

        if (AudioDeviceMatcher.isTrackableManagedInput(device)) {
            trackedInputs[key] = TrackedInput(
                key = key,
                method = method,
                argsSnapshot = args.clone(),
                stateArgIndex = parsed.stateArgIndex,
                device = device,
                blockedByUs = decision.shouldBlock
            )
        }

        if (decision.shouldBlock) {
            val returnStatus = AudioDeviceMatcher.blockedReturnStatusFor(device)
            if (device.isBluetooth) {
                HookDiagnostics.incrementBtBlocked()
            } else {
                HookDiagnostics.incrementBlocked()
            }
            HookDiagnostics.logInfo(
                "BLOCKED ${device.summary()} -> ${decision.reason} (ret=$returnStatus)",
                forceFrameworkLog = true
            )
            return returnStatus
        } else {
            if (device.isBluetooth) {
                HookDiagnostics.incrementBtAllowed()
            }
            if (config.verboseLog || decision == FilterDecision.ALLOW_BT_CELLULAR_CALL) {
                HookDiagnostics.logInfo(
                    "ALLOWED ${device.summary()} -> ${decision.reason}",
                    forceFrameworkLog = true
                )
            }
        }
        return null
    }

    /**
     * Reconciles already-connected wired, USB, and Bluetooth inputs when switches toggle live.
     */
    fun reconcileHotToggle(newConfig: ModuleConfig): Int {
        if (!newConfig.hotToggleEnabled) return 0
        var changed = 0
        val inCellularCall = BluetoothAudioHook.isInCellularCall()

        for (entry in trackedInputs.values) {
            synchronized(entry) {
                val decision = AudioDeviceMatcher.evaluateInputConnection(
                    device = entry.device,
                    config = newConfig,
                    usbRegistry = UsbAudioCardRegistry,
                    inCellularCall = inCellularCall
                )
                if (decision.shouldBlock && !entry.blockedByUs) {
                    if (replayOrigin(entry, AudioDeviceConstants.DEVICE_STATE_UNAVAILABLE)) {
                        entry.blockedByUs = true
                        changed++
                        if (entry.device.isBluetooth) {
                            HookDiagnostics.incrementBtBlocked()
                        } else {
                            HookDiagnostics.incrementBlocked()
                        }
                        HookDiagnostics.logInfo("Hot-toggle DISCONNECTED ${entry.device.summary()}", forceFrameworkLog = true)
                    }
                } else if (!decision.shouldBlock && entry.blockedByUs) {
                    if (replayOrigin(entry, AudioDeviceConstants.DEVICE_STATE_AVAILABLE)) {
                        entry.blockedByUs = false
                        changed++
                        HookDiagnostics.logInfo("Hot-toggle RESTORED ${entry.device.summary()}", forceFrameworkLog = true)
                    }
                }
            }
        }

        BluetoothAudioHook.applyHotForceUseReset(newConfig)
        return changed
    }

    /**
     * Dynamically restores blocked Bluetooth inputs when entering a cellular call (MODE_IN_CALL /
     * MODE_RINGTONE) and re-blocks them once the call ends. Runs regardless of hotToggleEnabled
     * and never touches wired or USB inputs.
     */
    fun reconcileBluetoothForCallState(inCellularCall: Boolean): Int {
        val config = HookConfigStore.current()
        var changed = 0

        for (entry in trackedInputs.values) {
            if (!entry.device.isBluetooth) continue
            synchronized(entry) {
                val decision = AudioDeviceMatcher.evaluateInputConnection(
                    device = entry.device,
                    config = config,
                    usbRegistry = UsbAudioCardRegistry,
                    inCellularCall = inCellularCall
                )
                if (!decision.shouldBlock && entry.blockedByUs) {
                    if (replayOrigin(entry, AudioDeviceConstants.DEVICE_STATE_AVAILABLE)) {
                        entry.blockedByUs = false
                        changed++
                        HookDiagnostics.logInfo(
                            "Call-guard RESTORED ${entry.device.summary()} (cellular call)",
                            forceFrameworkLog = true
                        )
                    }
                } else if (decision.shouldBlock && !entry.blockedByUs) {
                    if (replayOrigin(entry, AudioDeviceConstants.DEVICE_STATE_UNAVAILABLE)) {
                        entry.blockedByUs = true
                        changed++
                        HookDiagnostics.logInfo(
                            "Call-guard RE-BLOCKED ${entry.device.summary()} (call ended)",
                            forceFrameworkLog = true
                        )
                    }
                }
            }
        }
        return changed
    }

    private fun replayOrigin(entry: TrackedInput, targetState: Int): Boolean {
        return runCatching {
            val replayArgs = entry.argsSnapshot.clone()
            replayArgs[entry.stateArgIndex] = targetState
            internalReplayGuard.set(true)
            try {
                val mod = moduleRef
                if (mod != null) {
                    mod.getInvoker(entry.method)
                        .setType(XposedInterface.Invoker.Type.ORIGIN)
                        .invoke(null, *replayArgs)
                } else {
                    entry.method.isAccessible = true
                    entry.method.invoke(null, *replayArgs)
                }
                true
            } finally {
                internalReplayGuard.set(false)
            }
        }.onFailure { t ->
            HookDiagnostics.logError("reconcileHotToggle(${entry.device.summary()})", t)
        }.getOrDefault(false)
    }

    fun hasBlockedBluetoothInput(): Boolean {
        return trackedInputs.values.any { it.device.isBluetooth && it.blockedByUs }
    }

    fun snapshotTrackedInputs(): List<String> {
        return trackedInputs.values.map { entry ->
            val stateLabel = if (entry.blockedByUs) "已拦截" else "已放行"
            "${entry.device.summary()} [$stateLabel]"
        }
    }

    private fun parseInvocation(args: Array<Any?>): ParsedInvocation? {
        if (args.size < 2) return null

        val first = args[0]
        if (first != null && first.javaClass.name == "android.media.AudioDeviceAttributes") {
            val state = args[1] as? Int ?: return null
            val codecFormat = args.getOrNull(2) as? Int ?: 0
            return ParsedInvocation(
                device = AudioDeviceMatcher.parseFromAttributes(first),
                stateArgIndex = 1,
                state = state,
                codecFormat = codecFormat
            )
        }

        if (first is Int && args[1] is Int) {
            val codecFormat = args.getOrNull(4) as? Int ?: 0
            return ParsedInvocation(
                device = AudioDeviceMatcher.parseFromLegacyInt(
                    device = first,
                    address = args.getOrNull(2) as? String,
                    name = args.getOrNull(3) as? String
                ),
                stateArgIndex = 1,
                state = args[1] as Int,
                codecFormat = codecFormat
            )
        }

        for (i in args.indices) {
            val arg = args[i]
            if (arg != null && arg.javaClass.name == "android.media.AudioDeviceAttributes") {
                val stateIdx = (i + 1 until args.size).firstOrNull { args[it] is Int } ?: continue
                val codecFormat = args.getOrNull(stateIdx + 1) as? Int ?: 0
                return ParsedInvocation(
                    device = AudioDeviceMatcher.parseFromAttributes(arg),
                    stateArgIndex = stateIdx,
                    state = args[stateIdx] as Int,
                    codecFormat = codecFormat
                )
            }
        }
        return null
    }
}
