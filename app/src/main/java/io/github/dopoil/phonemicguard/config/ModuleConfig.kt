package io.github.dopoil.phonemicguard.config

import android.os.Bundle

/**
 * Module runtime configuration shared between UI app, system_server hooks,
 * and optional App-side fallback hook.
 */
data class ModuleConfig(
    val enabled: Boolean = true,
    val block35mmMic: Boolean = true,
    val downgrade35mmHeadsetToHeadphone: Boolean = true,
    val blockUsbHeadsetMic: Boolean = true,
    val blockPureUsbMic: Boolean = false,
    val blockBluetoothMic: Boolean = false,
    val blockBluetoothScoKeepA2dp: Boolean = false,
    val allowBluetoothMicInCellularCall: Boolean = false,
    val hotToggleEnabled: Boolean = true,
    val appFallbackEnabled: Boolean = true,
    val appFallbackFilterDeviceList: Boolean = true,
    val verboseLog: Boolean = false
) {
    fun toBundle(): Bundle = Bundle().apply {
        putBoolean(KEY_ENABLED, enabled)
        putBoolean(KEY_BLOCK_35MM_MIC, block35mmMic)
        putBoolean(KEY_DOWNGRADE_35MM, downgrade35mmHeadsetToHeadphone)
        putBoolean(KEY_BLOCK_USB_HEADSET_MIC, blockUsbHeadsetMic)
        putBoolean(KEY_BLOCK_PURE_USB_MIC, blockPureUsbMic)
        putBoolean(KEY_BLOCK_BT_MIC, blockBluetoothMic)
        putBoolean(KEY_BLOCK_BT_SCO_KEEP_A2DP, blockBluetoothScoKeepA2dp)
        putBoolean(KEY_ALLOW_BT_MIC_IN_CALL, allowBluetoothMicInCellularCall)
        putBoolean(KEY_HOT_TOGGLE, hotToggleEnabled)
        putBoolean(KEY_APP_FALLBACK, appFallbackEnabled)
        putBoolean(KEY_APP_FALLBACK_FILTER_LIST, appFallbackFilterDeviceList)
        putBoolean(KEY_VERBOSE_LOG, verboseLog)
    }

    companion object {
        const val PACKAGE_NAME = "io.github.dopoil.phonemicguard"
        const val PREFS_NAME = "module_prefs"

        const val KEY_ENABLED = "enabled"
        const val KEY_BLOCK_35MM_MIC = "block_35mm_mic"
        const val KEY_DOWNGRADE_35MM = "downgrade_35mm_headset"
        const val KEY_BLOCK_USB_HEADSET_MIC = "block_usb_headset_mic"
        const val KEY_BLOCK_PURE_USB_MIC = "block_pure_usb_mic"
        const val KEY_BLOCK_BT_MIC = "block_bt_mic"
        const val KEY_BLOCK_BT_SCO_KEEP_A2DP = "block_bt_sco_keep_a2dp"
        const val KEY_ALLOW_BT_MIC_IN_CALL = "allow_bt_mic_in_cellular_call"
        const val KEY_HOT_TOGGLE = "hot_toggle_enabled"
        const val KEY_APP_FALLBACK = "app_fallback_enabled"
        const val KEY_APP_FALLBACK_FILTER_LIST = "app_fallback_filter_list"
        const val KEY_VERBOSE_LOG = "verbose_log"
        const val KEY_UPDATED_AT_MS = "updated_at_ms"
        const val KEY_LOCAL_DIRTY = "local_dirty_sync"

        // IPC actions between UI app and system_server hook
        const val ACTION_SYNC_CONFIG = "io.github.dopoil.phonemicguard.ACTION_SYNC_CONFIG"
        const val ACTION_QUERY_STATUS = "io.github.dopoil.phonemicguard.ACTION_QUERY_STATUS"
        const val ACTION_STATUS_REPLY = "io.github.dopoil.phonemicguard.ACTION_STATUS_REPLY"
        const val EXTRA_AUTH_TOKEN = "auth_token"
        const val EXTRA_CONFIG_BUNDLE = "config_bundle"
        const val EXTRA_UPDATED_AT_MS = "updated_at_ms"
        const val EXTRA_STATUS_BUNDLE = "status_bundle"

        fun fromBundle(bundle: Bundle?): ModuleConfig {
            if (bundle == null) return ModuleConfig()
            return ModuleConfig(
                enabled = bundle.getBoolean(KEY_ENABLED, true),
                block35mmMic = bundle.getBoolean(KEY_BLOCK_35MM_MIC, true),
                downgrade35mmHeadsetToHeadphone = bundle.getBoolean(KEY_DOWNGRADE_35MM, true),
                blockUsbHeadsetMic = bundle.getBoolean(KEY_BLOCK_USB_HEADSET_MIC, true),
                blockPureUsbMic = bundle.getBoolean(KEY_BLOCK_PURE_USB_MIC, false),
                blockBluetoothMic = bundle.getBoolean(KEY_BLOCK_BT_MIC, false),
                blockBluetoothScoKeepA2dp = bundle.getBoolean(KEY_BLOCK_BT_SCO_KEEP_A2DP, false),
                allowBluetoothMicInCellularCall = bundle.getBoolean(KEY_ALLOW_BT_MIC_IN_CALL, false),
                hotToggleEnabled = bundle.getBoolean(KEY_HOT_TOGGLE, true),
                appFallbackEnabled = bundle.getBoolean(KEY_APP_FALLBACK, true),
                appFallbackFilterDeviceList = bundle.getBoolean(KEY_APP_FALLBACK_FILTER_LIST, true),
                verboseLog = bundle.getBoolean(KEY_VERBOSE_LOG, false)
            )
        }
    }
}
