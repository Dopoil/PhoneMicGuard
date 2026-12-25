package io.github.dopoil.phonemicguard.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.dopoil.phonemicguard.config.UiPrefsStore

/**
 * Activation helper & authenticated IPC client to communicate with SystemServerBridge.
 */
object ModuleStatus {
    /**
     * Replaced to return true by MainHook when this package itself is hooked.
     * Note: Primary activation check is the live IPC ping to system_server.
     */
    @JvmStatic
    fun isSelfModuleHooked(): Boolean = false

    private fun createAuthToken(context: Context): PendingIntent {
        val intent = Intent("io.github.dopoil.phonemicguard.AUTH_TOKEN").apply {
            setPackage(context.packageName)
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun pushConfigToSystemServer(context: Context, config: ModuleConfig) {
        val updatedAtMs = UiPrefsStore.lastUpdatedAtMs(context)
        val intent = Intent(ModuleConfig.ACTION_SYNC_CONFIG).apply {
            putExtra(ModuleConfig.EXTRA_AUTH_TOKEN, createAuthToken(context))
            putExtra(ModuleConfig.EXTRA_CONFIG_BUNDLE, config.toBundle())
            putExtra(ModuleConfig.EXTRA_UPDATED_AT_MS, updatedAtMs)
        }
        context.sendBroadcast(intent)
    }

    fun querySystemServerStatus(context: Context) {
        val intent = Intent(ModuleConfig.ACTION_QUERY_STATUS).apply {
            putExtra(ModuleConfig.EXTRA_AUTH_TOKEN, createAuthToken(context))
        }
        context.sendBroadcast(intent)
    }
}
