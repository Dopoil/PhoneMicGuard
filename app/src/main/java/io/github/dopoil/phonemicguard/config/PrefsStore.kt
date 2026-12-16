package io.github.dopoil.phonemicguard.config

import android.content.Context
import android.content.SharedPreferences
import io.github.dopoil.phonemicguard.ForceMicApp
import io.github.libxposed.api.XposedInterface

/**
 * UI-side preferences store backed by modern libxposed RemotePreferences (via XposedService)
 * with automatic local MODE_PRIVATE mirroring. Zero deprecated MODE_WORLD_READABLE usage.
 */
object UiPrefsStore {

    private fun localPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(ModuleConfig.PREFS_NAME, Context.MODE_PRIVATE)

    private fun remotePrefs(): SharedPreferences? = runCatching {
        ForceMicApp.xposedService?.getRemotePreferences(ModuleConfig.PREFS_NAME)
    }.getOrNull()

    fun isRemotePrefsReady(): Boolean = remotePrefs() != null

    fun load(context: Context): ModuleConfig {
        val remote = remotePrefs()
        val source = if (remote != null && remote.all.isNotEmpty()) remote else localPrefs(context)
        return readFromPrefs(source)
    }

    fun save(context: Context, config: ModuleConfig): Boolean {
        writeToPrefs(localPrefs(context), config)
        val remote = remotePrefs()
        if (remote != null) {
            runCatching { writeToPrefs(remote, config) }
            return true
        }
        return false
    }

    /**
     * Called when XposedService binds asynchronously after app start:
     * if remote prefs haven't been initialized yet, seeds them from local settings.
     */
    fun syncInitialToRemoteIfEmpty(context: Context) {
        val remote = remotePrefs() ?: return
        runCatching {
            if (remote.all.isEmpty()) {
                val local = localPrefs(context)
                if (local.all.isNotEmpty()) {
                    writeToPrefs(remote, readFromPrefs(local))
                }
            }
        }
    }

    internal fun readFromPrefs(prefs: SharedPreferences): ModuleConfig {
        return ModuleConfig(
            enabled = prefs.getBoolean(ModuleConfig.KEY_ENABLED, true),
            block35mmMic = prefs.getBoolean(ModuleConfig.KEY_BLOCK_35MM_MIC, true),
            downgrade35mmHeadsetToHeadphone = prefs.getBoolean(ModuleConfig.KEY_DOWNGRADE_35MM, true),
            blockUsbHeadsetMic = prefs.getBoolean(ModuleConfig.KEY_BLOCK_USB_HEADSET_MIC, true),
            blockPureUsbMic = prefs.getBoolean(ModuleConfig.KEY_BLOCK_PURE_USB_MIC, false),
            blockBluetoothMic = prefs.getBoolean(ModuleConfig.KEY_BLOCK_BT_MIC, false),
            blockBluetoothScoKeepA2dp = prefs.getBoolean(ModuleConfig.KEY_BLOCK_BT_SCO_KEEP_A2DP, false),
            allowBluetoothMicInCellularCall = prefs.getBoolean(ModuleConfig.KEY_ALLOW_BT_MIC_IN_CALL, false),
            hotToggleEnabled = prefs.getBoolean(ModuleConfig.KEY_HOT_TOGGLE, true),
            appFallbackEnabled = prefs.getBoolean(ModuleConfig.KEY_APP_FALLBACK, true),
            appFallbackFilterDeviceList = prefs.getBoolean(ModuleConfig.KEY_APP_FALLBACK_FILTER_LIST, true),
            verboseLog = prefs.getBoolean(ModuleConfig.KEY_VERBOSE_LOG, false)
        )
    }

    private fun writeToPrefs(prefs: SharedPreferences, config: ModuleConfig) {
        prefs.edit()
            .putBoolean(ModuleConfig.KEY_ENABLED, config.enabled)
            .putBoolean(ModuleConfig.KEY_BLOCK_35MM_MIC, config.block35mmMic)
            .putBoolean(ModuleConfig.KEY_DOWNGRADE_35MM, config.downgrade35mmHeadsetToHeadphone)
            .putBoolean(ModuleConfig.KEY_BLOCK_USB_HEADSET_MIC, config.blockUsbHeadsetMic)
            .putBoolean(ModuleConfig.KEY_BLOCK_PURE_USB_MIC, config.blockPureUsbMic)
            .putBoolean(ModuleConfig.KEY_BLOCK_BT_MIC, config.blockBluetoothMic)
            .putBoolean(ModuleConfig.KEY_BLOCK_BT_SCO_KEEP_A2DP, config.blockBluetoothScoKeepA2dp)
            .putBoolean(ModuleConfig.KEY_ALLOW_BT_MIC_IN_CALL, config.allowBluetoothMicInCellularCall)
            .putBoolean(ModuleConfig.KEY_HOT_TOGGLE, config.hotToggleEnabled)
            .putBoolean(ModuleConfig.KEY_APP_FALLBACK, config.appFallbackEnabled)
            .putBoolean(ModuleConfig.KEY_APP_FALLBACK_FILTER_LIST, config.appFallbackFilterDeviceList)
            .putBoolean(ModuleConfig.KEY_VERBOSE_LOG, config.verboseLog)
            .apply()
    }
}

/**
 * Dual-channel config reader used inside libxposed hooks (system_server & App fallback).
 *
 * Channel 1: Modern libxposed RemotePreferences (`module.getRemotePreferences`), synced natively
 *            by the Xposed framework across sandboxes without deprecated world-readable files.
 * Channel 2: Authenticated broadcast live push (`updateLiveConfig`) for immediate hot-toggle
 *            reconciliation and resilient temp-root fallback.
 */
object HookConfigStore {
    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var cachedConfig: ModuleConfig = ModuleConfig()

    @Volatile
    private var remoteChangeCallback: ((ModuleConfig) -> Unit)? = null

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
        runCatching {
            val updated = UiPrefsStore.readFromPrefs(prefs)
            cachedConfig = updated
            remoteChangeCallback?.invoke(updated)
        }
    }

    fun attachModule(module: XposedInterface) {
        val prefs = runCatching { module.getRemotePreferences(ModuleConfig.PREFS_NAME) }.getOrNull()
        if (prefs != null) {
            remotePrefs = prefs
            runCatching {
                if (prefs.all.isNotEmpty()) {
                    cachedConfig = UiPrefsStore.readFromPrefs(prefs)
                }
                prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
            }
        }
    }

    fun setOnRemoteConfigChanged(listener: ((ModuleConfig) -> Unit)?) {
        remoteChangeCallback = listener
    }

    fun updateLiveConfig(config: ModuleConfig) {
        cachedConfig = config
    }

    fun current(): ModuleConfig {
        val prefs = remotePrefs
        if (prefs != null) {
            runCatching {
                if (prefs.all.isNotEmpty()) {
                    val fresh = UiPrefsStore.readFromPrefs(prefs)
                    cachedConfig = fresh
                    return fresh
                }
            }
        }
        return cachedConfig
    }
}
