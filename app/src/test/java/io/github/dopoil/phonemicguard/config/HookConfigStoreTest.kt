package io.github.dopoil.phonemicguard.config

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArraySet

class HookConfigStoreTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearRequested = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearRequested) data.clear()
                val changedKeys = mutableListOf<String>()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                    changedKeys.add(k)
                }
                for (k in changedKeys) {
                    for (l in listeners) {
                        l.onSharedPreferenceChanged(this@InMemorySharedPreferences, k)
                    }
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners.remove(listener)
        }
    }

    @Before
    fun setUp() {
        HookConfigStore.resetForTest()
    }

    @After
    fun tearDown() {
        HookConfigStore.resetForTest()
    }

    @Test
    fun legacyRemotePrefsWithoutTimestampLoadsCleanlyBeforeAnyLivePush() {
        val remote = InMemorySharedPreferences()
        remote.edit()
            .putBoolean(ModuleConfig.KEY_ENABLED, true)
            .putBoolean(ModuleConfig.KEY_BLOCK_35MM_MIC, false)
            .putBoolean(ModuleConfig.KEY_BLOCK_BT_MIC, true)
            .apply()

        HookConfigStore.attachRemotePrefs(remote)
        val current = HookConfigStore.current()
        assertTrue(current.enabled)
        assertFalse(current.block35mmMic)
        assertTrue(current.blockBluetoothMic)
    }

    @Test
    fun staleRemotePrefsNeverOverwritesNewerLiveSyncConfig() {
        val remote = InMemorySharedPreferences()
        // Simulate stale modules_config.db snapshot (3.5mm=true, usb=true, verbose=false, no timestamp)
        remote.edit()
            .putBoolean(ModuleConfig.KEY_ENABLED, true)
            .putBoolean(ModuleConfig.KEY_BLOCK_35MM_MIC, true)
            .putBoolean(ModuleConfig.KEY_BLOCK_USB_HEADSET_MIC, true)
            .putBoolean(ModuleConfig.KEY_BLOCK_BT_MIC, true)
            .putBoolean(ModuleConfig.KEY_VERBOSE_LOG, false)
            .apply()

        HookConfigStore.attachRemotePrefs(remote)
        assertFalse(HookConfigStore.current().verboseLog)

        // User toggles 3.5mm=false, usb=false, verboseLog=true via SystemServerBridge live IPC
        val liveConfig = ModuleConfig(
            enabled = true,
            block35mmMic = false,
            blockUsbHeadsetMic = false,
            blockBluetoothMic = true,
            verboseLog = true
        )
        HookConfigStore.updateLiveConfig(liveConfig, updatedAtMs = 5_000L)

        // Subsequent HookConfigStore.current() MUST preserve liveConfig instead of reverting to stale remotePrefs
        val readBack = HookConfigStore.current()
        assertFalse(readBack.block35mmMic)
        assertFalse(readBack.blockUsbHeadsetMic)
        assertTrue(readBack.verboseLog)

        // Even an older timestamped RemotePreferences write (4000 < 5000) must be ignored
        var callbackCount = 0
        HookConfigStore.setOnRemoteConfigChanged { callbackCount++ }
        remote.edit()
            .putBoolean(ModuleConfig.KEY_VERBOSE_LOG, false)
            .putLong(ModuleConfig.KEY_UPDATED_AT_MS, 4_000L)
            .apply()
        assertEquals(0, callbackCount)
        assertTrue(HookConfigStore.current().verboseLog)
    }

    @Test
    fun newerRemotePrefsUpdateWinsAndNotifiesCallback() {
        val remote = InMemorySharedPreferences()
        HookConfigStore.attachRemotePrefs(remote)
        HookConfigStore.updateLiveConfig(
            ModuleConfig(enabled = true, blockBluetoothMic = true, verboseLog = false),
            updatedAtMs = 5_000L
        )

        var latestFromCallback: ModuleConfig? = null
        HookConfigStore.setOnRemoteConfigChanged { latestFromCallback = it }

        remote.edit()
            .putBoolean(ModuleConfig.KEY_ENABLED, true)
            .putBoolean(ModuleConfig.KEY_BLOCK_BT_MIC, true)
            .putBoolean(ModuleConfig.KEY_ALLOW_BT_MIC_IN_CALL, true)
            .putBoolean(ModuleConfig.KEY_VERBOSE_LOG, true)
            .putLong(ModuleConfig.KEY_UPDATED_AT_MS, 6_000L)
            .apply()

        assertTrue(HookConfigStore.current().verboseLog)
        assertTrue(HookConfigStore.current().allowBluetoothMicInCellularCall)
        assertEquals(true, latestFromCallback?.verboseLog)
    }
}
