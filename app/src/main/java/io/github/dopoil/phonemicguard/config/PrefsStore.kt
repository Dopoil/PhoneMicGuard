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
        val local = localPrefs(context)
        val remote = remotePrefs()
        if (remote == null || remote.all.isEmpty()) {
            return readFromPrefs(local)
        }

        val localDirty = readBooleanSafe(local, ModuleConfig.KEY_LOCAL_DIRTY, false)
        val localTs = readUpdatedAtMs(local)
        val remoteTs = readUpdatedAtMs(remote)

        return if (local.all.isNotEmpty() && (localDirty || localTs > remoteTs)) {
            val localCfg = readFromPrefs(local)
            val syncTs = maxOf(localTs, System.currentTimeMillis())
            val synced = runCatching {
                writeToPrefs(remote, localCfg, syncTs, markDirty = null)
                true
            }.getOrDefault(false)
            if (synced) {
                runCatching {
                    local.edit()
                        .putLong(ModuleConfig.KEY_UPDATED_AT_MS, syncTs)
                        .putBoolean(ModuleConfig.KEY_LOCAL_DIRTY, false)
                        .apply()
                }
            }
            localCfg
        } else {
            val remoteCfg = readFromPrefs(remote)
            if (remoteTs > localTs || local.all.isEmpty()) {
                runCatching { writeToPrefs(local, remoteCfg, remoteTs, markDirty = false) }
            }
            remoteCfg
        }
    }

    fun save(context: Context, config: ModuleConfig): Boolean {
        val local = localPrefs(context)
        val remote = remotePrefs()
        val prevTs = maxOf(readUpdatedAtMs(local), remote?.let { readUpdatedAtMs(it) } ?: 0L)
        val nextTs = maxOf(System.currentTimeMillis(), prevTs + 1L)

        val remoteSaved = if (remote != null) {
            runCatching {
                writeToPrefs(remote, config, nextTs, markDirty = null)
                true
            }.getOrDefault(false)
        } else {
            false
        }

        writeToPrefs(local, config, nextTs, markDirty = !remoteSaved)
        return remoteSaved
    }

    fun lastUpdatedAtMs(context: Context): Long {
        val local = localPrefs(context)
        val remote = remotePrefs()
        return maxOf(readUpdatedAtMs(local), remote?.let { readUpdatedAtMs(it) } ?: 0L)
    }

    /**
     * Called when XposedService binds asynchronously after app start:
     * flushes local settings to RemotePreferences whenever remote is empty, a prior save
     * happened before service bind (`local_dirty`), or local has a newer timestamp.
     */
    fun syncPendingToRemote(context: Context) {
        val remote = remotePrefs() ?: return
        runCatching {
            val local = localPrefs(context)
            if (local.all.isEmpty()) return@runCatching
            val localDirty = readBooleanSafe(local, ModuleConfig.KEY_LOCAL_DIRTY, false)
            val localTs = readUpdatedAtMs(local)
            val remoteTs = readUpdatedAtMs(remote)
            if (remote.all.isEmpty() || localDirty || localTs > remoteTs) {
                val syncTs = maxOf(localTs, remoteTs + 1L, System.currentTimeMillis())
                val localCfg = readFromPrefs(local)
                writeToPrefs(remote, localCfg, syncTs, markDirty = null)
                local.edit()
                    .putLong(ModuleConfig.KEY_UPDATED_AT_MS, syncTs)
                    .putBoolean(ModuleConfig.KEY_LOCAL_DIRTY, false)
                    .apply()
            }
        }
    }

    @Deprecated("Use syncPendingToRemote", ReplaceWith("syncPendingToRemote(context)"))
    fun syncInitialToRemoteIfEmpty(context: Context) = syncPendingToRemote(context)

    internal fun readUpdatedAtMs(prefs: SharedPreferences): Long = runCatching {
        prefs.getLong(ModuleConfig.KEY_UPDATED_AT_MS, 0L)
    }.getOrDefault(0L)

    private fun readBooleanSafe(prefs: SharedPreferences, key: String, defaultValue: Boolean): Boolean =
        runCatching { prefs.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)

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

    private fun writeToPrefs(
        prefs: SharedPreferences,
        config: ModuleConfig,
        updatedAtMs: Long,
        markDirty: Boolean?
    ) {
        val editor = prefs.edit()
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
            .putLong(ModuleConfig.KEY_UPDATED_AT_MS, updatedAtMs)
        if (markDirty != null) {
            editor.putBoolean(ModuleConfig.KEY_LOCAL_DIRTY, markDirty)
        }
        editor.apply()
    }
}

/**
 * Dual-channel config reader used inside libxposed hooks (system_server & App fallback).
 *
 * Channel 1: Modern libxposed RemotePreferences (`module.getRemotePreferences`), synced natively
 *            by the Xposed framework across sandboxes without deprecated world-readable files.
 * Channel 2: Authenticated broadcast live push (`updateLiveConfig`) for immediate hot-toggle
 *            reconciliation and resilient temp-root fallback.
 *
 * Precedence is strictly monotonic by `updated_at_ms` so a stale RemotePreferences snapshot can
 * never silently revert a newer config pushed via SystemServerBridge.
 */
object HookConfigStore {
    private val configLock = Any()

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var cachedConfig: ModuleConfig = ModuleConfig()

    @Volatile
    private var cachedUpdatedAtMs: Long = 0L

    @Volatile
    private var hasLiveOverride: Boolean = false

    @Volatile
    private var remoteChangeCallback: ((ModuleConfig) -> Unit)? = null

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ ->
        runCatching {
            val applied = applyRemoteSnapshotIfNewer(prefs, allowEqualTimestamp = true)
            if (applied != null) {
                remoteChangeCallback?.invoke(applied)
            }
        }
    }

    fun attachModule(module: XposedInterface) {
        val prefs = runCatching { module.getRemotePreferences(ModuleConfig.PREFS_NAME) }.getOrNull()
        if (prefs != null) {
            attachRemotePrefs(prefs)
        }
    }

    internal fun attachRemotePrefs(prefs: SharedPreferences) {
        synchronized(configLock) {
            remotePrefs?.let { old ->
                runCatching { old.unregisterOnSharedPreferenceChangeListener(prefChangeListener) }
            }
            remotePrefs = prefs
        }
        runCatching {
            if (prefs.all.isNotEmpty()) {
                applyRemoteSnapshotIfNewer(prefs, allowEqualTimestamp = !hasLiveOverride)
            }
            prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
        }
    }

    fun setOnRemoteConfigChanged(listener: ((ModuleConfig) -> Unit)?) {
        remoteChangeCallback = listener
    }

    fun updateLiveConfig(config: ModuleConfig, updatedAtMs: Long = 0L) {
        synchronized(configLock) {
            val effectiveTs = if (updatedAtMs > 0L) {
                maxOf(updatedAtMs, cachedUpdatedAtMs)
            } else {
                maxOf(System.currentTimeMillis(), cachedUpdatedAtMs + 1L)
            }
            cachedConfig = config
            cachedUpdatedAtMs = effectiveTs
            hasLiveOverride = true
        }
    }

    fun current(): ModuleConfig {
        val prefs = remotePrefs
        if (prefs != null) {
            runCatching {
                if (prefs.all.isNotEmpty()) {
                    val remoteTs = UiPrefsStore.readUpdatedAtMs(prefs)
                    val shouldRefresh = synchronized(configLock) {
                        when {
                            remoteTs > cachedUpdatedAtMs -> true
                            remoteTs == 0L && !hasLiveOverride && cachedUpdatedAtMs == 0L -> true
                            else -> false
                        }
                    }
                    if (shouldRefresh) {
                        val fresh = UiPrefsStore.readFromPrefs(prefs)
                        synchronized(configLock) {
                            if (remoteTs > cachedUpdatedAtMs || (remoteTs == 0L && !hasLiveOverride && cachedUpdatedAtMs == 0L)) {
                                cachedConfig = fresh
                                if (remoteTs > cachedUpdatedAtMs) {
                                    cachedUpdatedAtMs = remoteTs
                                }
                            }
                        }
                    }
                }
            }
        }
        return cachedConfig
    }

    internal fun resetForTest() {
        synchronized(configLock) {
            remotePrefs?.let { old ->
                runCatching { old.unregisterOnSharedPreferenceChangeListener(prefChangeListener) }
            }
            remotePrefs = null
            cachedConfig = ModuleConfig()
            cachedUpdatedAtMs = 0L
            hasLiveOverride = false
            remoteChangeCallback = null
        }
    }

    private fun applyRemoteSnapshotIfNewer(
        prefs: SharedPreferences,
        allowEqualTimestamp: Boolean
    ): ModuleConfig? {
        if (prefs.all.isEmpty()) return null
        val remoteTs = UiPrefsStore.readUpdatedAtMs(prefs)
        val fresh = UiPrefsStore.readFromPrefs(prefs)
        synchronized(configLock) {
            val accept = when {
                remoteTs > cachedUpdatedAtMs -> true
                remoteTs > 0L && allowEqualTimestamp && remoteTs == cachedUpdatedAtMs -> true
                remoteTs == 0L && !hasLiveOverride && cachedUpdatedAtMs == 0L -> true
                else -> false
            }
            if (!accept) return null
            cachedConfig = fresh
            if (remoteTs > cachedUpdatedAtMs) {
                cachedUpdatedAtMs = remoteTs
            }
            return fresh
        }
    }
}
