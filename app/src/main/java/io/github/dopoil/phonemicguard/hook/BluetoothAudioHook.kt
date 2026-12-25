package io.github.dopoil.phonemicguard.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.os.Build
import io.github.dopoil.phonemicguard.config.HookConfigStore
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Bluetooth microphone routing control + zero-permission Bluetooth codec telemetry
 * hosted inside system_server.
 */
@SuppressLint("MissingPermission")
object BluetoothAudioHook {

    @Volatile
    private var moduleRef: XposedInterface? = null

    @Volatile
    private var systemClassLoaderRef: ClassLoader? = null

    @Volatile
    private var setForceUseMethod: Method? = null

    @Volatile
    private var setDevicesRoleMethod: Method? = null

    @Volatile
    private var clearDevicesRoleMethod: Method? = null

    @Volatile
    private var cachedPhoneStrategyId: Int? = null

    @Volatile
    private var currentPhoneState: Int = AudioDeviceConstants.MODE_NORMAL

    private val phoneStateLock = Any()

    private val phoneStateReentryDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }

    private val preciseCallReentryDepth = object : ThreadLocal<Int>() {
        override fun initialValue(): Int = 0
    }

    private val internalStrategyGuard = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    private val bootstrapExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "PhoneMicGuard-CallBootstrap").apply { isDaemon = true }
        }

    private val bootstrapController = CallRouteBootstrapController(
        scheduler = { delayMs, task ->
            val future = bootstrapExecutor.schedule({
                runCatching { task() }.onFailure { t ->
                    HookDiagnostics.logError("CallRouteBootstrap.restore", t)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
            CallRouteBootstrapController.CancellableTask { future.cancel(false) }
        },
        clearRouteAction = { snapshot -> performClearPhoneRoute(snapshot) },
        restoreRouteAction = { snapshot -> performRestorePhoneRoute(snapshot) },
        onLog = { msg ->
            HookDiagnostics.logInfo(msg, forceFrameworkLog = true)
        }
    )

    @Volatile
    private var a2dpProxyRef: WeakReference<Any>? = null

    @Volatile
    private var btHelperRef: WeakReference<Any>? = null

    @Volatile
    private var cachedCodecSnapshot: BluetoothCodecSnapshot = BluetoothCodecSnapshot()

    private fun isCellularCallState(state: Int): Boolean {
        return state == AudioDeviceConstants.MODE_IN_CALL ||
            state == AudioDeviceConstants.MODE_RINGTONE
    }

    fun isInCellularCall(): Boolean = isCellularCallState(currentPhoneState)

    fun install(module: XposedInterface, classLoader: ClassLoader) {
        moduleRef = module
        systemClassLoaderRef = classLoader
        installAudioSystemForceUseAndPhoneState(module, classLoader)
        installAudioSystemStrategyHooks(module, classLoader)
        installTelephonyPreciseCallObserver(module, classLoader)
        installAudioDeviceBrokerScoGuard(module, classLoader)
        installBtHelperObserver(module, classLoader)
    }

    private fun installAudioSystemForceUseAndPhoneState(module: XposedInterface, classLoader: ClassLoader) {
        val audioSystemClass = ReflectUtil.findClassOrNull("android.media.AudioSystem", classLoader)
            ?: ReflectUtil.findClassOrNull("android.media.AudioSystem", null)
            ?: return

        // 1. Track cellular phone state so Bluetooth calls stay audible and Tier 2 yields cleanly
        for (method in audioSystemClass.declaredMethods) {
            if (method.name != "setPhoneState") continue
            if (Modifier.isAbstract(method.modifiers)) continue
            val params = method.parameterTypes
            if (params.isEmpty() || params[0] != Int::class.javaPrimitiveType) continue

            runCatching {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val depth = phoneStateReentryDepth.get() ?: 0
                        if (depth > 0) {
                            return@intercept chain.proceed()
                        }

                        phoneStateReentryDepth.set(depth + 1)
                        try {
                            var transitionedOutOfCall = false
                            var pendingBootstrap: CallRouteBootstrapController.PendingBootstrap? = null
                            runCatching {
                                val state = chain.args.firstOrNull() as? Int ?: return@runCatching
                                var transitionedIntoCall = false
                                synchronized(phoneStateLock) {
                                    val prevState = currentPhoneState
                                    if (prevState != state) {
                                        val wasInCall = isCellularCallState(prevState)
                                        val nowInCall = isCellularCallState(state)
                                        currentPhoneState = state
                                        transitionedIntoCall = !wasInCall && nowInCall
                                        transitionedOutOfCall = wasInCall && !nowInCall
                                    }
                                }
                                if (transitionedIntoCall) {
                                    // Restore BT mic BEFORE native AudioPolicyManager::setPhoneState
                                    // computes call routing when allowBluetoothMicInCellularCall=true.
                                    AudioSystemHook.reconcileBluetoothForCallState(inCellularCall = true)
                                }
                                // Trigger 1 (incoming call with in-band SCO): if BT mic stays blocked,
                                // briefly clear STRATEGY_PHONE BT preference before MODE_IN_CALL so
                                // HAL VoiceStart opens cleanly on Earpiece + Built-in Mic first.
                                pendingBootstrap = bootstrapController.onBeforeSetPhoneState(
                                    newState = state,
                                    config = HookConfigStore.current(),
                                    hasBlockedBtInput = AudioSystemHook.hasBlockedBluetoothInput()
                                )
                            }.onFailure { t ->
                                HookDiagnostics.logError("AudioSystem.setPhoneState(before)", t)
                            }

                            val result = chain.proceed()

                            runCatching {
                                bootstrapController.onAfterSetPhoneState(pendingBootstrap)
                            }.onFailure { t ->
                                HookDiagnostics.logError("AudioSystem.setPhoneState(bootstrapAfter)", t)
                            }

                            if (transitionedOutOfCall) {
                                runCatching {
                                    // Re-block BT mic AFTER native call routing has torn down.
                                    AudioSystemHook.reconcileBluetoothForCallState(inCellularCall = false)
                                }.onFailure { t ->
                                    HookDiagnostics.logError("AudioSystem.setPhoneState(after)", t)
                                }
                            }
                            result
                        } finally {
                            phoneStateReentryDepth.set(depth)
                        }
                    }
                val sig = params.joinToString(",") { it.simpleName }
                HookDiagnostics.recordHookPoint("AudioSystem.setPhoneState($sig)")
            }.onFailure { t ->
                HookDiagnostics.logError("hook AudioSystem.setPhoneState", t)
            }
        }

        // 2. Intercept setForceUse(FOR_RECORD / FOR_COMMUNICATION, FORCE_BT_SCO)
        for (method in audioSystemClass.declaredMethods) {
            if (method.name != "setForceUse") continue
            if (Modifier.isAbstract(method.modifiers)) continue
            val params = method.parameterTypes
            if (params.size < 2 ||
                params[0] != Int::class.javaPrimitiveType ||
                params[1] != Int::class.javaPrimitiveType
            ) continue

            if (setForceUseMethod == null) {
                setForceUseMethod = method
            }

            runCatching {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        if (internalStrategyGuard.get() == true) {
                            return@intercept chain.proceed()
                        }

                        var deferLegacyBtSco = false
                        val modifiedArgs = runCatching {
                            val args = chain.args.toTypedArray()
                            val usage = args[0] as? Int ?: return@runCatching null
                            val forceConfig = args[1] as? Int ?: return@runCatching null

                            // Android 10–11 fallback tracking when Strategy Role API is absent
                            if (usage == AudioDeviceConstants.FOR_COMMUNICATION && setDevicesRoleMethod == null) {
                                if (bootstrapController.onExternalLegacyForceCommunication(forceConfig)) {
                                    deferLegacyBtSco = true
                                    return@runCatching null
                                }
                            }

                            val cfg = HookConfigStore.current()
                            if (!cfg.enabled || !cfg.blockBluetoothMic) return@runCatching null

                            if (usage == AudioDeviceConstants.FOR_RECORD &&
                                forceConfig == AudioDeviceConstants.FORCE_BT_SCO &&
                                !(cfg.allowBluetoothMicInCellularCall && isInCellularCall())
                            ) {
                                args[1] = AudioDeviceConstants.FORCE_NONE
                                HookDiagnostics.incrementBtBlocked()
                                HookDiagnostics.logInfo(
                                    "setForceUse(FOR_RECORD, BT_SCO -> NONE)",
                                    forceFrameworkLog = true
                                )
                                return@runCatching args
                            }

                            if (cfg.blockBluetoothScoKeepA2dp &&
                                usage == AudioDeviceConstants.FOR_COMMUNICATION &&
                                forceConfig == AudioDeviceConstants.FORCE_BT_SCO &&
                                !isInCellularCall()
                            ) {
                                args[1] = AudioDeviceConstants.FORCE_NONE
                                HookDiagnostics.incrementBtScoPrevented()
                                HookDiagnostics.logInfo(
                                    "setForceUse(FOR_COMMUNICATION, BT_SCO -> NONE, keep A2DP stereo)",
                                    forceFrameworkLog = true
                                )
                                return@runCatching args
                            }
                            null
                        }.onFailure { t ->
                            HookDiagnostics.logError("AudioSystem.setForceUse", t)
                        }.getOrNull()

                        if (deferLegacyBtSco) {
                            return@intercept AudioDeviceConstants.AUDIO_STATUS_OK
                        }
                        if (modifiedArgs != null) {
                            chain.proceed(modifiedArgs)
                        } else {
                            chain.proceed()
                        }
                    }
                val sig = params.joinToString(",") { it.simpleName }
                HookDiagnostics.recordHookPoint("AudioSystem.setForceUse($sig)")
            }.onFailure { t ->
                HookDiagnostics.logError("hook AudioSystem.setForceUse", t)
            }
        }
    }

    /**
     * Android 12–16 (API 31+) pure-AOSP strategy hooks tracking STRATEGY_PHONE preferred device
     * for non-BT cellular VoiceStart bootstrap without disconnecting Bluetooth HFP SCO.
     */
    private fun installAudioSystemStrategyHooks(module: XposedInterface, classLoader: ClassLoader) {
        val audioSystemClass = ReflectUtil.findClassOrNull("android.media.AudioSystem", classLoader)
            ?: ReflectUtil.findClassOrNull("android.media.AudioSystem", null)
            ?: return

        for (method in audioSystemClass.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers)) continue
            val params = method.parameterTypes

            when (method.name) {
                "setDevicesRoleForStrategy" -> {
                    if (params.size < 3 ||
                        params[0] != Int::class.javaPrimitiveType ||
                        params[1] != Int::class.javaPrimitiveType ||
                        !List::class.java.isAssignableFrom(params[2])
                    ) continue

                    if (setDevicesRoleMethod == null) {
                        setDevicesRoleMethod = method
                    }

                    runCatching {
                        module.hook(method)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept { chain ->
                                if (internalStrategyGuard.get() == true) {
                                    return@intercept chain.proceed()
                                }
                                val defer = runCatching {
                                    val strategy = chain.args.getOrNull(0) as? Int ?: return@runCatching false
                                    val role = chain.args.getOrNull(1) as? Int ?: return@runCatching false
                                    if (role != AudioDeviceConstants.DEVICE_ROLE_PREFERRED ||
                                        strategy != resolvePhoneStrategyId()
                                    ) {
                                        return@runCatching false
                                    }
                                    val devices = (chain.args.getOrNull(2) as? List<*>)
                                        ?.filterNotNull()
                                        .orEmpty()
                                    val hasBtCallOut = devices.any { isBluetoothCallOutputAttr(it) }
                                    bootstrapController.onExternalStrategySet(strategy, devices, hasBtCallOut)
                                }.onFailure { t ->
                                    HookDiagnostics.logError("AudioSystem.setDevicesRoleForStrategy", t)
                                }.getOrDefault(false)

                                if (defer) {
                                    if (HookConfigStore.current().verboseLog) {
                                        HookDiagnostics.logInfo(
                                            "Call-bootstrap deferred concurrent BT strategy re-assertion",
                                            forceFrameworkLog = true
                                        )
                                    }
                                    AudioDeviceConstants.AUDIO_STATUS_OK
                                } else {
                                    chain.proceed()
                                }
                            }
                        val sig = params.joinToString(",") { it.simpleName }
                        HookDiagnostics.recordHookPoint("AudioSystem.setDevicesRoleForStrategy($sig)")
                    }.onFailure { t ->
                        HookDiagnostics.logError("hook AudioSystem.setDevicesRoleForStrategy", t)
                    }
                }

                "clearDevicesRoleForStrategy" -> {
                    if (params.size < 2 ||
                        params[0] != Int::class.javaPrimitiveType ||
                        params[1] != Int::class.javaPrimitiveType
                    ) continue

                    if (clearDevicesRoleMethod == null) {
                        clearDevicesRoleMethod = method
                    }

                    runCatching {
                        module.hook(method)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept { chain ->
                                if (internalStrategyGuard.get() == true) {
                                    return@intercept chain.proceed()
                                }
                                runCatching {
                                    val strategy = chain.args.getOrNull(0) as? Int ?: return@runCatching
                                    val role = chain.args.getOrNull(1) as? Int ?: return@runCatching
                                    if (role == AudioDeviceConstants.DEVICE_ROLE_PREFERRED &&
                                        strategy == resolvePhoneStrategyId()
                                    ) {
                                        bootstrapController.onExternalStrategyCleared()
                                    }
                                }.onFailure { t ->
                                    HookDiagnostics.logError("AudioSystem.clearDevicesRoleForStrategy", t)
                                }
                                chain.proceed()
                            }
                        val sig = params.joinToString(",") { it.simpleName }
                        HookDiagnostics.recordHookPoint("AudioSystem.clearDevicesRoleForStrategy($sig)")
                    }.onFailure { t ->
                        HookDiagnostics.logError("hook AudioSystem.clearDevicesRoleForStrategy", t)
                    }
                }

                "removeDevicesRoleForStrategy" -> {
                    if (params.size < 3 ||
                        params[0] != Int::class.javaPrimitiveType ||
                        params[1] != Int::class.javaPrimitiveType ||
                        !List::class.java.isAssignableFrom(params[2])
                    ) continue

                    runCatching {
                        module.hook(method)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept { chain ->
                                if (internalStrategyGuard.get() == true) {
                                    return@intercept chain.proceed()
                                }
                                runCatching {
                                    val strategy = chain.args.getOrNull(0) as? Int ?: return@runCatching
                                    val role = chain.args.getOrNull(1) as? Int ?: return@runCatching
                                    if (role != AudioDeviceConstants.DEVICE_ROLE_PREFERRED ||
                                        strategy != resolvePhoneStrategyId()
                                    ) {
                                        return@runCatching
                                    }
                                    val devices = (chain.args.getOrNull(2) as? List<*>)
                                        ?.filterNotNull()
                                        .orEmpty()
                                    if (devices.isEmpty() || devices.any { isBluetoothCallOutputAttr(it) }) {
                                        bootstrapController.onExternalStrategyCleared()
                                    }
                                }.onFailure { t ->
                                    HookDiagnostics.logError("AudioSystem.removeDevicesRoleForStrategy", t)
                                }
                                chain.proceed()
                            }
                        val sig = params.joinToString(",") { it.simpleName }
                        HookDiagnostics.recordHookPoint("AudioSystem.removeDevicesRoleForStrategy($sig)")
                    }.onFailure { t ->
                        HookDiagnostics.logError("hook AudioSystem.removeDevicesRoleForStrategy", t)
                    }
                }
            }
        }
    }

    /**
     * Trigger 2 (`com.android.server.TelephonyRegistry.notifyPreciseCallState`):
     * Lives inside system_server (services.jar) with no extra LSPosed scope needed.
     * Detects outgoing DIALING/ALERTING -> ACTIVE transitions when BT SCO connected before
     * modem call_state=2, triggering a deduplicated non-BT VoiceStart bootstrap pulse.
     */
    private fun installTelephonyPreciseCallObserver(module: XposedInterface, classLoader: ClassLoader) {
        val registryClass = ReflectUtil.findClassOrNull(
            "com.android.server.TelephonyRegistry",
            classLoader
        ) ?: return

        for (method in registryClass.declaredMethods) {
            if (method.name != "notifyPreciseCallState") continue
            if (Modifier.isAbstract(method.modifiers)) continue
            val params = method.parameterTypes
            if (params.size < 3) continue

            runCatching {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val depth = preciseCallReentryDepth.get() ?: 0
                        if (depth > 0) {
                            return@intercept chain.proceed()
                        }

                        preciseCallReentryDepth.set(depth + 1)
                        try {
                            val result = chain.proceed()
                            runCatching {
                                val parsed = extractPreciseForegroundState(params, chain.args)
                                if (parsed != null) {
                                    bootstrapController.onPreciseCallStateChanged(
                                        slotIndex = parsed.first,
                                        foregroundCallState = parsed.second,
                                        config = HookConfigStore.current(),
                                        hasBlockedBtInput = AudioSystemHook.hasBlockedBluetoothInput()
                                    )
                                }
                            }.onFailure { t ->
                                HookDiagnostics.logError("TelephonyRegistry.notifyPreciseCallState", t)
                            }
                            result
                        } finally {
                            preciseCallReentryDepth.set(depth)
                        }
                    }
                val sig = params.joinToString(",") { it.simpleName }
                HookDiagnostics.recordHookPoint("TelephonyRegistry.notifyPreciseCallState($sig)")
            }.onFailure { t ->
                HookDiagnostics.logError("hook TelephonyRegistry.notifyPreciseCallState", t)
            }
        }
    }

    private fun extractPreciseForegroundState(
        params: Array<Class<*>>,
        args: List<Any?>
    ): Pair<Int, Int>? {
        val intType = Int::class.javaPrimitiveType
        // Android 12–16 IMS array form: (int slotIndex, int subId, int[] callStates, ...)
        if (params.size >= 3 &&
            params[0] == intType &&
            params[1] == intType &&
            params[2] == IntArray::class.java
        ) {
            val slot = args.getOrNull(0) as? Int ?: 0
            val states = args.getOrNull(2) as? IntArray ?: return null
            val fg = states.getOrNull(1) ?: return null
            return slot to fg
        }
        // Standard multi-SIM form: (int slotIndex, int subId, int ringing, int foreground, int background)
        if (params.size >= 5 &&
            params[0] == intType &&
            params[1] == intType &&
            params[2] == intType &&
            params[3] == intType &&
            params[4] == intType
        ) {
            val slot = args.getOrNull(0) as? Int ?: 0
            val fg = args.getOrNull(3) as? Int ?: return null
            return slot to fg
        }
        // Legacy single-SIM form: (int ringing, int foreground, int background)
        if (params.size == 3 &&
            params[0] == intType &&
            params[1] == intType &&
            params[2] == intType
        ) {
            val fg = args.getOrNull(1) as? Int ?: return null
            return 0 to fg
        }
        return null
    }

    private fun resolvePhoneStrategyId(): Int {
        cachedPhoneStrategyId?.let { return it }
        val resolved = runCatching {
            val strategyClass = ReflectUtil.findClassOrNull(
                "android.media.audiopolicy.AudioProductStrategy",
                systemClassLoaderRef
            ) ?: ReflectUtil.findClassOrNull("android.media.audiopolicy.AudioProductStrategy", null)
                ?: return@runCatching null

            val getAll = strategyClass.getMethod("getAudioProductStrategies")
            val strategies = getAll.invoke(null) as? List<*> ?: return@runCatching null
            if (strategies.isEmpty()) return@runCatching null

            val voiceAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .build()
            val supportsMethod = strategyClass.getMethod(
                "supportsAudioAttributes",
                AudioAttributes::class.java
            )
            val getIdMethod = strategyClass.getMethod("getId")

            for (item in strategies) {
                if (item == null) continue
                val supports = supportsMethod.invoke(item, voiceAttrs) as? Boolean ?: false
                if (supports) {
                    val id = getIdMethod.invoke(item) as? Int
                    if (id != null) return@runCatching id
                }
            }
            null
        }.getOrNull()

        if (resolved != null) {
            cachedPhoneStrategyId = resolved
            if (HookConfigStore.current().verboseLog) {
                HookDiagnostics.logInfo("Resolved STRATEGY_PHONE id=$resolved", forceFrameworkLog = true)
            }
            return resolved
        }
        return AudioDeviceConstants.STRATEGY_PHONE_FALLBACK
    }

    private fun performClearPhoneRoute(snapshot: CallRouteBootstrapController.PhoneRouteSnapshot): Boolean {
        return when (snapshot) {
            is CallRouteBootstrapController.PhoneRouteSnapshot.StrategyDevices -> {
                val method = clearDevicesRoleMethod ?: return false
                invokeStrategyOrigin(method, snapshot.strategyId, AudioDeviceConstants.DEVICE_ROLE_PREFERRED)
            }

            CallRouteBootstrapController.PhoneRouteSnapshot.LegacyForceBtSco -> {
                val method = setForceUseMethod ?: return false
                invokeStrategyOrigin(method, AudioDeviceConstants.FOR_COMMUNICATION, AudioDeviceConstants.FORCE_NONE)
            }
        }
    }

    private fun performRestorePhoneRoute(snapshot: CallRouteBootstrapController.PhoneRouteSnapshot): Boolean {
        return when (snapshot) {
            is CallRouteBootstrapController.PhoneRouteSnapshot.StrategyDevices -> {
                val method = setDevicesRoleMethod ?: return false
                invokeStrategyOrigin(
                    method,
                    snapshot.strategyId,
                    AudioDeviceConstants.DEVICE_ROLE_PREFERRED,
                    ArrayList(snapshot.devices)
                )
            }

            CallRouteBootstrapController.PhoneRouteSnapshot.LegacyForceBtSco -> {
                val method = setForceUseMethod ?: return false
                invokeStrategyOrigin(method, AudioDeviceConstants.FOR_COMMUNICATION, AudioDeviceConstants.FORCE_BT_SCO)
            }
        }
    }

    private fun invokeStrategyOrigin(method: Method, vararg args: Any?): Boolean {
        return runCatching {
            internalStrategyGuard.set(true)
            try {
                val mod = moduleRef
                val res = if (mod != null) {
                    mod.getInvoker(method)
                        .setType(XposedInterface.Invoker.Type.ORIGIN)
                        .invoke(null, *args)
                } else {
                    method.isAccessible = true
                    method.invoke(null, *args)
                }
                res !is Int || res == AudioDeviceConstants.AUDIO_STATUS_OK
            } finally {
                internalStrategyGuard.set(false)
            }
        }.onFailure { t ->
            HookDiagnostics.logError("invokeStrategyOrigin(${method.name})", t)
        }.getOrDefault(false)
    }

    private fun isBluetoothCallOutputAttr(attr: Any): Boolean {
        if (attr.javaClass.name != "android.media.AudioDeviceAttributes") return false
        val parsed = AudioDeviceMatcher.parseFromAttributes(attr)
        return AudioDeviceConstants.isBluetoothCallOutput(parsed.internalType, parsed.publicType)
    }

    /**
     * Tier 2 helper: prevents apps/games from opening an HFP SCO radio link when
     * blockBluetoothScoKeepA2dp is ON and we are NOT in a cellular call.
     */
    private fun installAudioDeviceBrokerScoGuard(module: XposedInterface, classLoader: ClassLoader) {
        val brokerClass = ReflectUtil.findClassOrNull(
            "com.android.server.audio.AudioDeviceBroker",
            classLoader
        ) ?: return

        for (method in brokerClass.declaredMethods) {
            if (Modifier.isAbstract(method.modifiers)) continue

            if (method.name == "startBluetoothScoForClient" || method.name == "startBluetoothSco") {
                runCatching {
                    module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            if (shouldPreventClassicScoActivation()) {
                                HookDiagnostics.incrementBtScoPrevented()
                                HookDiagnostics.logInfo(
                                    "AudioDeviceBroker.${method.name}: prevented SCO (keep A2DP)",
                                    forceFrameworkLog = true
                                )
                                return@intercept defaultValueFor(method.returnType)
                            }
                            chain.proceed()
                        }
                    val sig = method.parameterTypes.joinToString(",") { it.simpleName }
                    HookDiagnostics.recordHookPoint("AudioDeviceBroker.${method.name}($sig)")
                }.onFailure { t ->
                    HookDiagnostics.logError("hook AudioDeviceBroker.${method.name}", t)
                }
            }

            if (method.name == "setCommunicationDevice") {
                runCatching {
                    module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            if (shouldPreventClassicScoActivation() && isRequestingClassicBtSco(chain.args)) {
                                HookDiagnostics.incrementBtScoPrevented()
                                HookDiagnostics.logInfo(
                                    "AudioDeviceBroker.setCommunicationDevice: prevented BT_SCO (keep A2DP)",
                                    forceFrameworkLog = true
                                )
                                return@intercept defaultValueFor(method.returnType)
                            }
                            chain.proceed()
                        }
                    val sig = method.parameterTypes.joinToString(",") { it.simpleName }
                    HookDiagnostics.recordHookPoint("AudioDeviceBroker.setCommunicationDevice($sig)")
                }.onFailure { t ->
                    HookDiagnostics.logError("hook AudioDeviceBroker.setCommunicationDevice", t)
                }
            }
        }
    }

    /**
     * Passively captures BtHelper / BluetoothA2dp reference inside system_server so we can
     * read real-time A2DP codec, sample rate, and bit depth with zero UI permissions.
     */
    private fun installBtHelperObserver(module: XposedInterface, classLoader: ClassLoader) {
        val btHelperClass = ReflectUtil.findClassOrNull(
            "com.android.server.audio.BtHelper",
            classLoader
        ) ?: return

        for (ctor in btHelperClass.declaredConstructors) {
            runCatching {
                module.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val res = chain.proceed()
                        chain.thisObject?.let { btHelperRef = WeakReference(it) }
                        res
                    }
            }
        }

        val watchMethods = setOf(
            "onBtProfileConnected",
            "onSetBtScoActiveDevice",
            "receiveBtEvent",
            "getCodecWithFallback"
        )
        for (method in btHelperClass.declaredMethods) {
            if (method.name !in watchMethods || Modifier.isAbstract(method.modifiers)) continue
            runCatching {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val res = chain.proceed()
                        runCatching {
                            chain.thisObject?.let { helper ->
                                btHelperRef = WeakReference(helper)
                                val a2dp = ReflectUtil.getFieldValue(helper, "mA2dp")
                                if (a2dp != null) {
                                    a2dpProxyRef = WeakReference(a2dp)
                                }
                            }
                        }
                        res
                    }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun initSystemA2dpProxy(context: Context) {
        runCatching {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxyRef = WeakReference(proxy)
                        refreshCodecFromProxy()
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxyRef = null
                    }
                }
            }, BluetoothProfile.A2DP)
        }
    }

    @Suppress("DEPRECATION")
    fun onBluetoothBroadcast(intent: Intent) {
        runCatching {
            when (intent.action) {
                "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED" -> {
                    val status: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(
                            BluetoothCodecStatus.EXTRA_CODEC_STATUS,
                            BluetoothCodecStatus::class.java
                        )
                    } else {
                        intent.getParcelableExtra(BluetoothCodecStatus.EXTRA_CODEC_STATUS)
                    }
                    val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val devName = runCatching { dev?.name }.getOrNull().orEmpty()
                    val parsed = BluetoothCodecSnapshot.fromCodecStatus(status, devName, "A2DP")
                    if (parsed != null) {
                        cachedCodecSnapshot = parsed
                    }
                }

                "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED" -> {
                    val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (dev == null) {
                        cachedCodecSnapshot = BluetoothCodecSnapshot(connected = false)
                    } else {
                        refreshCodecFromProxy()
                    }
                }

                "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED" -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        refreshCodecFromProxy()
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        cachedCodecSnapshot = BluetoothCodecSnapshot(connected = false)
                    }
                }
            }
        }
    }

    fun onBluetoothOutputConnectionEvent(
        device: ParsedAudioDevice,
        state: Int,
        codecFormat: Int
    ) {
        if (AudioDeviceConstants.isBluetoothA2dpOutput(device.internalType, device.publicType)) {
            if (state == AudioDeviceConstants.DEVICE_STATE_AVAILABLE) {
                val refreshed = refreshCodecFromProxy()
                if (refreshed == null || !refreshed.hasDetailedMetrics()) {
                    val fallbackCodec = AudioDeviceConstants.audioFormatToCodecName(codecFormat).orEmpty()
                    cachedCodecSnapshot = BluetoothCodecSnapshot(
                        connected = true,
                        deviceName = device.name,
                        codecName = fallbackCodec.ifEmpty { cachedCodecSnapshot.codecName },
                        sampleRateHz = cachedCodecSnapshot.sampleRateHz,
                        bitsPerSample = cachedCodecSnapshot.bitsPerSample,
                        channelMode = cachedCodecSnapshot.channelMode,
                        bitrateHint = cachedCodecSnapshot.bitrateHint,
                        transportLabel = "A2DP"
                    )
                }
            } else if (state == AudioDeviceConstants.DEVICE_STATE_UNAVAILABLE) {
                if (cachedCodecSnapshot.transportLabel == "A2DP") {
                    cachedCodecSnapshot = BluetoothCodecSnapshot(connected = false)
                }
            }
        } else if (AudioDeviceConstants.isBluetoothBleOutput(device.internalType, device.publicType)) {
            if (state == AudioDeviceConstants.DEVICE_STATE_AVAILABLE) {
                val codecName = AudioDeviceConstants.audioFormatToCodecName(codecFormat) ?: "LC3"
                cachedCodecSnapshot = BluetoothCodecSnapshot(
                    connected = true,
                    deviceName = device.name,
                    codecName = codecName,
                    sampleRateHz = 48000,
                    bitsPerSample = 24,
                    channelMode = "立体声",
                    bitrateHint = "",
                    transportLabel = "LE Audio"
                )
            } else if (state == AudioDeviceConstants.DEVICE_STATE_UNAVAILABLE) {
                if (cachedCodecSnapshot.transportLabel == "LE Audio") {
                    cachedCodecSnapshot = BluetoothCodecSnapshot(connected = false)
                }
            }
        }
    }

    fun queryLatestCodecSnapshot(): BluetoothCodecSnapshot {
        refreshCodecFromProxy()?.let { return it }
        return cachedCodecSnapshot
    }

    private fun refreshCodecFromProxy(): BluetoothCodecSnapshot? {
        return runCatching {
            val proxy = a2dpProxyRef?.get()
                ?: btHelperRef?.get()?.let { ReflectUtil.getFieldValue(it, "mA2dp") }
                ?: return null

            val activeDevice = ReflectUtil.callNoArg(proxy, "getActiveDevice") as? BluetoothDevice
                ?: run {
                    val connected = ReflectUtil.callNoArg(proxy, "getConnectedDevices") as? List<*>
                    connected?.firstOrNull() as? BluetoothDevice
                }
                ?: return null

            val devName = runCatching { activeDevice.name }.getOrNull().orEmpty()
            val getStatusMethod = proxy.javaClass.methods.firstOrNull {
                it.name == "getCodecStatus" && it.parameterTypes.size == 1
            } ?: return null
            val codecStatus = getStatusMethod.invoke(proxy, activeDevice) ?: return null
            val snap = BluetoothCodecSnapshot.fromCodecStatus(codecStatus, devName, "A2DP")
            if (snap != null) {
                cachedCodecSnapshot = snap
            }
            snap
        }.getOrNull()
    }

    fun applyHotForceUseReset(config: ModuleConfig) {
        if (!config.enabled || !config.blockBluetoothMic || !config.hotToggleEnabled) return
        val method = setForceUseMethod ?: return
        runCatching {
            val mod = moduleRef
            val allowBtRecordInCall = config.allowBluetoothMicInCellularCall && isInCellularCall()
            if (!allowBtRecordInCall) {
                if (mod != null) {
                    mod.getInvoker(method)
                        .setType(XposedInterface.Invoker.Type.ORIGIN)
                        .invoke(null, AudioDeviceConstants.FOR_RECORD, AudioDeviceConstants.FORCE_NONE)
                } else {
                    method.isAccessible = true
                    method.invoke(null, AudioDeviceConstants.FOR_RECORD, AudioDeviceConstants.FORCE_NONE)
                }
            }
            if (config.blockBluetoothScoKeepA2dp && !isInCellularCall()) {
                if (mod != null) {
                    mod.getInvoker(method)
                        .setType(XposedInterface.Invoker.Type.ORIGIN)
                        .invoke(null, AudioDeviceConstants.FOR_COMMUNICATION, AudioDeviceConstants.FORCE_NONE)
                } else {
                    method.invoke(null, AudioDeviceConstants.FOR_COMMUNICATION, AudioDeviceConstants.FORCE_NONE)
                }
            }
        }.onFailure { t ->
            HookDiagnostics.logError("applyHotForceUseReset", t)
        }
    }

    private fun shouldPreventClassicScoActivation(): Boolean {
        val cfg = HookConfigStore.current()
        return cfg.enabled &&
            cfg.blockBluetoothMic &&
            cfg.blockBluetoothScoKeepA2dp &&
            !isInCellularCall()
    }

    private fun isRequestingClassicBtSco(args: List<Any?>): Boolean {
        for (arg in args) {
            if (arg == null) continue
            if (arg is AudioDeviceInfo) {
                if (arg.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
            } else if (arg.javaClass.name == "android.media.AudioDeviceAttributes") {
                val parsed = AudioDeviceMatcher.parseFromAttributes(arg)
                if (parsed.publicType == AudioDeviceConstants.TYPE_BLUETOOTH_SCO ||
                    parsed.internalType == AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_SCO ||
                    parsed.internalType == AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_SCO_HEADSET ||
                    parsed.internalType == AudioDeviceConstants.DEVICE_OUT_BLUETOOTH_SCO_CARKIT
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun defaultValueFor(returnType: Class<*>): Any? = when (returnType) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        else -> null
    }
}
