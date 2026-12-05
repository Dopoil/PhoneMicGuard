package io.github.dopoil.phonemicguard.ui

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.dopoil.phonemicguard.BuildConfig
import io.github.dopoil.phonemicguard.ForceMicApp
import io.github.dopoil.phonemicguard.R
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.dopoil.phonemicguard.config.UiPrefsStore
import io.github.dopoil.phonemicguard.databinding.ActivityDiagnosticsBinding
import io.github.dopoil.phonemicguard.hook.BluetoothCodecSnapshot

class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDiagnosticsBinding
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var systemServerActive = false
    private var latestReportText = ""
    private val systemLogTranslations by lazy {
        mapOf(
            "已拦截" to getString(R.string.diagnostics_log_blocked_state),
            "已放行" to getString(R.string.diagnostics_log_allowed_state),
            "模块总开关已关闭" to getString(R.string.diagnostics_log_master_disabled),
            "蓝牙麦拦截未开启（放行）" to getString(R.string.diagnostics_log_bluetooth_allowed),
            "输出设备放行" to getString(R.string.diagnostics_log_output_allowed),
            "非目标输入设备放行" to getString(R.string.diagnostics_log_other_input_allowed),
            "未启用 3.5mm 拦截" to getString(R.string.diagnostics_log_35mm_disabled),
            "未启用 Type-C 拦截" to getString(R.string.diagnostics_log_usb_disabled),
            "纯 USB 外置麦克风（无放音通道）放行" to getString(R.string.diagnostics_log_pure_usb_allowed),
            "拦截 3.5mm/模拟耳机麦" to getString(R.string.diagnostics_log_35mm_blocked),
            "拦截 Type-C 数字耳机麦" to getString(R.string.diagnostics_log_usb_headset_blocked),
            "拦截 Type-C 转接线/复合耳机麦" to getString(R.string.diagnostics_log_usb_combo_blocked),
            "拦截纯 USB 外置麦克风（已开启全拦）" to getString(R.string.diagnostics_log_pure_usb_blocked),
            "拦截经典蓝牙耳机麦 (SCO/A2DP)" to getString(R.string.diagnostics_log_bt_classic_blocked),
            "拦截蓝牙 LE Audio 耳机麦" to getString(R.string.diagnostics_log_bt_le_blocked)
        )
    }

    private val statusReplyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != ModuleConfig.ACTION_STATUS_REPLY) return
            val bundle = intent.getBundleExtra(ModuleConfig.EXTRA_STATUS_BUNDLE) ?: return
            renderActiveReport(bundle)
        }
    }

    private val pingTimeoutRunnable = Runnable {
        if (!systemServerActive) {
            renderInactiveReport()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiEdgeToEdge.apply(this, binding.scrollView)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnPingSystem.setOnClickListener { pingSystemServer() }
        binding.btnCopyDiagnostics.setOnClickListener { copyReport() }

        registerStatusReceiver()
        pingSystemServer()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(pingTimeoutRunnable)
        runCatching { unregisterReceiver(statusReplyReceiver) }
    }

    private fun registerStatusReceiver() {
        val filter = IntentFilter(ModuleConfig.ACTION_STATUS_REPLY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReplyReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(statusReplyReceiver, filter)
        }
    }

    private fun pingSystemServer() {
        systemServerActive = false
        binding.tvDiagStatusTitle.text = getString(R.string.diagnostics_ping_title)
        binding.tvDiagDeviceInfo.text = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        ModuleStatus.querySystemServerStatus(this)
        mainHandler.removeCallbacks(pingTimeoutRunnable)
        mainHandler.postDelayed(pingTimeoutRunnable, 1200L)
    }

    private fun renderActiveReport(bundle: Bundle) {
        mainHandler.removeCallbacks(pingTimeoutRunnable)
        systemServerActive = bundle.getBoolean("active", false)

        val wiredBlocked = bundle.getInt("blocked_count", 0)
        val btBlocked = bundle.getInt("bt_blocked_count", 0)
        val btScoPrevented = bundle.getInt("bt_sco_prevented_count", 0)
        val downgraded = bundle.getInt("downgraded_count", 0)
        val btAllowed = bundle.getInt("bt_allowed_count", 0)
        val hookPoints = bundle.getStringArrayList("hook_points").orEmpty()
        val usbCards = bundle.getStringArrayList("usb_output_cards").orEmpty()
        val trackedInputs = bundle.getStringArrayList("tracked_inputs").orEmpty()
        val logs = bundle.getStringArrayList("logs").orEmpty()
        val deviceInfo = bundle.getString("device_info").orEmpty()
        val fwSummary = bundle.getString("framework_summary").orEmpty()
            .ifBlank { ForceMicApp.frameworkLabel() ?: "libxposed API 101/102" }
        val remotePrefsStatus = getString(
            if (UiPrefsStore.isRemotePrefsReady()) {
                R.string.diagnostics_framework_connected
            } else {
                R.string.diagnostics_broadcast_sync
            }
        )
        val scopeList = runCatching { ForceMicApp.xposedService?.scope?.joinToString(", ") }.getOrNull()
        val btSnapshot = BluetoothCodecSnapshot.fromBundle(bundle.getBundle("bt_codec_bundle"))
        val btUi = BluetoothCodecResolver.resolve(this, btSnapshot)

        val bg = ContextCompat.getColor(this, R.color.status_ok_bg)
        val fg = ContextCompat.getColor(this, R.color.status_ok_fg)
        binding.cardDiagStatus.setCardBackgroundColor(bg)
        binding.tvDiagStatusTitle.setTextColor(fg)
        binding.tvDiagDeviceInfo.setTextColor(fg)
        binding.tvDiagStatusTitle.text = getString(R.string.diagnostics_connected_title, fwSummary)
        binding.tvDiagDeviceInfo.text = deviceInfo

        binding.tvStatBlocked.text = wiredBlocked.toString()
        binding.tvStatBtBlocked.text = btBlocked.toString()
        binding.tvStatDowngraded.text = (downgraded + btScoPrevented).toString()

        val btCodecDesc = if (btUi.connected) {
            "${btUi.deviceName} [${btUi.linkModeLabel}] (${btUi.compactCodecLine.ifEmpty { btUi.codecLabel }})"
        } else {
            getString(R.string.diagnostics_not_connected)
        }

        val mountInfo = buildString {
            appendLine(getString(R.string.diagnostics_running_framework, fwSummary))
            appendLine(getString(R.string.diagnostics_config_sync, remotePrefsStatus))
            if (!scopeList.isNullOrBlank()) {
                appendLine(getString(R.string.diagnostics_authorized_scope, scopeList))
            }
            appendLine(getString(R.string.diagnostics_bt_stats, btBlocked, btScoPrevented, btAllowed))
            appendLine(getString(R.string.diagnostics_bt_specs, btCodecDesc))
            appendLine()
            appendLine(getString(R.string.diagnostics_hook_points, hookPoints.size))
            if (hookPoints.isEmpty()) {
                appendLine("  ${getString(R.string.diagnostics_none)}")
            } else {
                hookPoints.forEach { appendLine("  • $it") }
            }
            appendLine()
            appendLine(
                getString(
                    R.string.diagnostics_active_usb_cards,
                    usbCards.takeIf { it.isNotEmpty() }?.joinToString(", ")
                        ?: getString(R.string.diagnostics_none)
                )
            )
            append(
                getString(
                    R.string.diagnostics_tracked_inputs,
                    trackedInputs.takeIf { it.isNotEmpty() }
                        ?.joinToString("; ") { localizeSystemLogText(it) }
                        ?: getString(R.string.diagnostics_none)
                )
            )
        }
        binding.tvHookPoints.text = mountInfo

        val logText = if (logs.isEmpty()) {
            getString(R.string.diagnostics_no_events)
        } else {
            logs.joinToString("\n") { localizeSystemLogText(it) }
        }
        binding.tvEventLogs.text = logText

        latestReportText = buildFullClipboardReport(
            status = "ACTIVE (system_server)",
            deviceInfo = deviceInfo,
            stats = "wiredBlocked=$wiredBlocked, btBlocked=$btBlocked, btScoPrevented=$btScoPrevented, downgraded=$downgraded, btAllowed=$btAllowed",
            mountInfo = mountInfo,
            logs = logText
        )
    }

    private fun renderInactiveReport() {
        val selfHooked = ModuleStatus.isSelfModuleHooked()
        val bg = ContextCompat.getColor(this, R.color.status_warn_bg)
        val fg = ContextCompat.getColor(this, R.color.status_warn_fg)
        binding.cardDiagStatus.setCardBackgroundColor(bg)
        binding.tvDiagStatusTitle.setTextColor(fg)
        binding.tvDiagDeviceInfo.setTextColor(fg)

        val deviceInfo = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})"
        binding.tvDiagStatusTitle.text = if (selfHooked) {
            getString(R.string.diagnostics_self_only)
        } else {
            getString(R.string.diagnostics_no_hook)
        }
        binding.tvDiagDeviceInfo.text = deviceInfo

        binding.tvStatBlocked.text = "--"
        binding.tvStatBtBlocked.text = "--"
        binding.tvStatDowngraded.text = "--"

        val hintText = buildString {
            appendLine(getString(R.string.diagnostics_no_response))
            appendLine(getString(R.string.diagnostics_full_root_hint))
            appendLine(getString(R.string.diagnostics_temp_root_hint))
            append(getString(R.string.diagnostics_lspatch_hint))
        }
        binding.tvHookPoints.text = hintText
        binding.tvEventLogs.text = getString(R.string.diagnostics_no_framework_logs)

        latestReportText = buildFullClipboardReport(
            status = if (selfHooked) "SELF_ONLY" else "INACTIVE",
            deviceInfo = deviceInfo,
            stats = "N/A",
            mountInfo = hintText,
            logs = "(none)"
        )
    }

    private fun buildFullClipboardReport(
        status: String,
        deviceInfo: String,
        stats: String,
        mountInfo: String,
        logs: String
    ): String {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .joinToString("\n") { "  - ${AudioDeviceFormatter.describeDevice(this, it)}" }
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .joinToString("\n") { "  - ${AudioDeviceFormatter.describeDevice(this, it)}" }
        return buildString {
            appendLine(getString(R.string.diagnostics_report_title, BuildConfig.VERSION_NAME))
            appendLine(getString(R.string.diagnostics_report_status, status))
            appendLine(getString(R.string.diagnostics_report_device, deviceInfo))
            appendLine(getString(R.string.diagnostics_report_stats, stats))
            appendLine(getString(R.string.diagnostics_report_mounts))
            appendLine(mountInfo)
            appendLine(getString(R.string.diagnostics_report_inputs))
            appendLine(inputs.ifEmpty { "  ${getString(R.string.diagnostics_none)}" })
            appendLine(getString(R.string.diagnostics_report_outputs))
            appendLine(outputs.ifEmpty { "  ${getString(R.string.diagnostics_none)}" })
            appendLine(getString(R.string.diagnostics_report_logs))
            appendLine(logs)
        }
    }

    private fun copyReport() {
        if (latestReportText.isBlank()) {
            Toast.makeText(this, R.string.diagnostics_copy_wait, Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("PhoneMicGuard Diagnostics", latestReportText))
        Toast.makeText(this, R.string.diagnostics_copy_done, Toast.LENGTH_SHORT).show()
    }

    private fun localizeSystemLogText(text: String): String {
        if (resources.configuration.locales[0].language != "en") return text

        return systemLogTranslations.entries.fold(text) { localized, (source, translation) ->
            localized.replace(source, translation)
        }
    }
}
