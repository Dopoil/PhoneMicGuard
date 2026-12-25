package io.github.dopoil.phonemicguard.hook

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import io.github.dopoil.phonemicguard.config.HookConfigStore
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight authenticated IPC bridge hosted inside system_server.
 * Supplements libxposed RemotePreferences with live hot-toggle reconciliation and
 * real-time diagnostics/event log streaming to the module UI.
 */
object SystemServerBridge {
    private val receiverRegistered = AtomicBoolean(false)

    fun install(module: XposedInterface, classLoader: ClassLoader) {
        val audioServiceClass = ReflectUtil.findClassOrNull(
            "com.android.server.audio.AudioService",
            classLoader
        ) ?: return

        for (ctor in audioServiceClass.declaredConstructors) {
            runCatching {
                module.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (!receiverRegistered.get()) {
                            runCatching {
                                val ctx = findContext(chain.thisObject, chain.args) ?: return@runCatching
                                registerBridgeReceiver(ctx)
                            }.onFailure { t ->
                                HookDiagnostics.logError("SystemServerBridge.ctor", t)
                            }
                        }
                        result
                    }
            }
        }

        for (method in audioServiceClass.declaredMethods) {
            if (method.name != "systemReady" && method.name != "onSystemReady") continue
            runCatching {
                module.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (!receiverRegistered.get()) {
                            runCatching {
                                val ctx = findContext(chain.thisObject, chain.args) ?: return@runCatching
                                registerBridgeReceiver(ctx)
                            }.onFailure { t ->
                                HookDiagnostics.logError("SystemServerBridge.systemReady", t)
                            }
                        }
                        result
                    }
            }
        }
    }

    private fun findContext(audioService: Any?, args: List<Any?>): Context? {
        args.forEach { arg ->
            if (arg is Context) return arg
        }
        if (audioService != null) {
            val field = ReflectUtil.getFieldValue(audioService, "mContext")
            if (field is Context) return field
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun registerBridgeReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return

        val filter = IntentFilter().apply {
            addAction(ModuleConfig.ACTION_SYNC_CONFIG)
            addAction(ModuleConfig.ACTION_QUERY_STATUS)
            addAction("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED")
            addAction("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED")
            addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                if (intent == null) return
                runCatching {
                    when (intent.action) {
                        "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED",
                        "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED",
                        "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED" -> {
                            BluetoothAudioHook.onBluetoothBroadcast(intent)
                            return
                        }
                    }

                    if (!verifyCaller(intent)) return

                    when (intent.action) {
                        ModuleConfig.ACTION_SYNC_CONFIG -> {
                            val bundle = intent.getBundleExtra(ModuleConfig.EXTRA_CONFIG_BUNDLE)
                            val newConfig = ModuleConfig.fromBundle(bundle)
                            val updatedAtMs = intent.getLongExtra(ModuleConfig.EXTRA_UPDATED_AT_MS, 0L)
                            HookConfigStore.updateLiveConfig(newConfig, updatedAtMs)
                            val hotChanged = AudioSystemHook.reconcileHotToggle(newConfig)
                            HookDiagnostics.logInfo(
                                "Config synced (enabled=${newConfig.enabled}, 3.5mm=${newConfig.block35mmMic}, usb=${newConfig.blockUsbHeadsetMic}, bt=${newConfig.blockBluetoothMic}, keepA2dp=${newConfig.blockBluetoothScoKeepA2dp}, allowBtInCall=${newConfig.allowBluetoothMicInCellularCall}, verbose=${newConfig.verboseLog}, hotApplied=$hotChanged)",
                                forceFrameworkLog = true
                            )
                            sendStatusReply(ctx)
                        }

                        ModuleConfig.ACTION_QUERY_STATUS -> {
                            sendStatusReply(ctx)
                        }
                    }
                }.onFailure { t ->
                    HookDiagnostics.logError("SystemServerBridge.onReceive", t)
                }
            }
        }

        val appCtx = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            appCtx.registerReceiver(receiver, filter)
        }
        BluetoothAudioHook.initSystemA2dpProxy(appCtx)
        HookDiagnostics.recordHookPoint("SystemServerBridge.IPCReceiver")
    }

    @Suppress("DEPRECATION")
    private fun verifyCaller(intent: Intent): Boolean {
        val token: PendingIntent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(ModuleConfig.EXTRA_AUTH_TOKEN, PendingIntent::class.java)
        } else {
            intent.getParcelableExtra(ModuleConfig.EXTRA_AUTH_TOKEN)
        }
        return token?.creatorPackage == ModuleConfig.PACKAGE_NAME
    }

    private fun sendStatusReply(context: Context) {
        val reply = Intent(ModuleConfig.ACTION_STATUS_REPLY).apply {
            setPackage(ModuleConfig.PACKAGE_NAME)
            putExtra(
                ModuleConfig.EXTRA_STATUS_BUNDLE,
                HookDiagnostics.toStatusBundle(AudioSystemHook.snapshotTrackedInputs())
            )
        }
        context.sendBroadcast(reply)
    }
}
