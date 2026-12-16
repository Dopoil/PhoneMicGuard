package io.github.dopoil.phonemicguard.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.dopoil.phonemicguard.BuildConfig
import io.github.dopoil.phonemicguard.ForceMicApp
import io.github.dopoil.phonemicguard.R
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.dopoil.phonemicguard.config.UiPrefsStore
import io.github.dopoil.phonemicguard.databinding.ActivityMainBinding
import io.github.dopoil.phonemicguard.databinding.DialogActivationGuideBinding
import io.github.dopoil.phonemicguard.hook.AudioDeviceConstants
import io.github.dopoil.phonemicguard.hook.BluetoothCodecSnapshot
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.github.libxposed.service.XposedService

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var config = ModuleConfig()
    private var suppressSwitchCallbacks = false
    private var systemServerActive = false
    private var statusCheckedOnce = false
    private var hookPointsCount = 0
    private var totalBlockedCount = 0
    private var frameworkSummary = ""
    private var latestBtSnapshot: BluetoothCodecSnapshot? = null

    private val xposedServiceListener: (XposedService?) -> Unit = { service ->
        if (service != null) {
            config = UiPrefsStore.load(this)
            bindConfigToViews()
        }
        renderHeroState()
        refreshDualConnectionTiles()
    }

    private val statusReplyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != ModuleConfig.ACTION_STATUS_REPLY) return
            val bundle = intent.getBundleExtra(ModuleConfig.EXTRA_STATUS_BUNDLE) ?: return
            onSystemServerStatusReceived(bundle)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            refreshDualConnectionTiles()
            if (systemServerActive) {
                mainHandler.postDelayed({ ModuleStatus.querySystemServerStatus(this@MainActivity) }, 350L)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            refreshDualConnectionTiles()
            if (systemServerActive) {
                mainHandler.postDelayed({ ModuleStatus.querySystemServerStatus(this@MainActivity) }, 250L)
            }
        }
    }

    private val pingTimeoutRunnable = Runnable {
        if (!systemServerActive) {
            statusCheckedOnce = true
            renderHeroState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiEdgeToEdge.apply(this, binding.scrollView)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        binding.tvFooter.text = "PhoneMicGuard v${BuildConfig.VERSION_NAME} · Modern Xposed API 101/102"

        config = UiPrefsStore.load(this)
        bindConfigToViews()
        setupListeners()
        registerStatusReceiver()
        ForceMicApp.addServiceListener(xposedServiceListener)
        refreshDualConnectionTiles()
        pingSystemServer()
    }

    override fun onResume() {
        super.onResume()
        config = UiPrefsStore.load(this)
        bindConfigToViews()
        renderHeroState()
        refreshDualConnectionTiles()
        pingSystemServer()
    }

    override fun onStart() {
        super.onStart()
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
    }

    override fun onStop() {
        super.onStop()
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(pingTimeoutRunnable)
        ForceMicApp.removeServiceListener(xposedServiceListener)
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

    private fun bindConfigToViews() {
        suppressSwitchCallbacks = true
        binding.switchMaster.isChecked = config.enabled
        binding.switch35mm.isChecked = config.block35mmMic
        binding.switch35mmDowngrade.isChecked = config.downgrade35mmHeadsetToHeadphone
        binding.switchUsbHeadset.isChecked = config.blockUsbHeadsetMic
        binding.switchPureUsbMic.isChecked = config.blockPureUsbMic
        binding.switchBtMic.isChecked = config.blockBluetoothMic
        binding.switchBtAllowInCall.isChecked = config.allowBluetoothMicInCellularCall
        binding.switchBtKeepA2dp.isChecked = config.blockBluetoothScoKeepA2dp
        binding.switchHotToggle.isChecked = config.hotToggleEnabled
        updateSwitchEnablement()
        suppressSwitchCallbacks = false
    }

    private fun updateSwitchEnablement() {
        val master = config.enabled
        binding.switch35mm.isEnabled = master
        binding.row35mm.alpha = if (master) 1f else 0.48f

        val downgradeEnabled = master && config.block35mmMic
        binding.switch35mmDowngrade.isEnabled = downgradeEnabled
        binding.row35mmDowngrade.alpha = if (downgradeEnabled) 1f else 0.45f

        binding.switchUsbHeadset.isEnabled = master
        binding.rowUsbHeadset.alpha = if (master) 1f else 0.48f

        binding.switchPureUsbMic.isEnabled = master
        binding.rowPureUsbMic.alpha = if (master) 1f else 0.48f

        binding.switchBtMic.isEnabled = master
        binding.rowBtMic.alpha = if (master) 1f else 0.48f

        val btSubEnabled = master && config.blockBluetoothMic
        binding.switchBtAllowInCall.isEnabled = btSubEnabled
        binding.rowBtAllowInCall.alpha = if (btSubEnabled) 1f else 0.45f

        binding.switchBtKeepA2dp.isEnabled = btSubEnabled
        binding.rowBtKeepA2dp.alpha = if (btSubEnabled) 1f else 0.45f

        binding.switchHotToggle.isEnabled = master
        binding.rowHotToggle.alpha = if (master) 1f else 0.48f
    }

    private fun setupListeners() {
        val persistAndSync = {
            if (!suppressSwitchCallbacks) {
                config = config.copy(
                    enabled = binding.switchMaster.isChecked,
                    block35mmMic = binding.switch35mm.isChecked,
                    downgrade35mmHeadsetToHeadphone = binding.switch35mmDowngrade.isChecked,
                    blockUsbHeadsetMic = binding.switchUsbHeadset.isChecked,
                    blockPureUsbMic = binding.switchPureUsbMic.isChecked,
                    blockBluetoothMic = binding.switchBtMic.isChecked,
                    blockBluetoothScoKeepA2dp = binding.switchBtKeepA2dp.isChecked,
                    allowBluetoothMicInCellularCall = binding.switchBtAllowInCall.isChecked,
                    hotToggleEnabled = binding.switchHotToggle.isChecked
                )
                updateSwitchEnablement()
                renderHeroState()
                refreshDualConnectionTiles()
                UiPrefsStore.save(this, config)
                ModuleStatus.pushConfigToSystemServer(this, config)
                if (systemServerActive) {
                    val msg = if (config.hotToggleEnabled) {
                        "已实时同步至系统框架"
                    } else {
                        "已保存，重新插拔或重连生效"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                mainHandler.postDelayed({ refreshDualConnectionTiles() }, 250L)
            }
        }

        binding.switchMaster.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switch35mm.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switch35mmDowngrade.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switchUsbHeadset.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switchPureUsbMic.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switchBtMic.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switchBtAllowInCall.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switchBtKeepA2dp.setOnCheckedChangeListener { _, _ -> persistAndSync() }
        binding.switchHotToggle.setOnCheckedChangeListener { _, _ -> persistAndSync() }

        binding.row35mm.setOnClickListener {
            if (binding.switch35mm.isEnabled) binding.switch35mm.toggle()
        }
        binding.row35mmDowngrade.setOnClickListener {
            if (binding.switch35mmDowngrade.isEnabled) binding.switch35mmDowngrade.toggle()
        }
        binding.rowUsbHeadset.setOnClickListener {
            if (binding.switchUsbHeadset.isEnabled) binding.switchUsbHeadset.toggle()
        }
        binding.rowPureUsbMic.setOnClickListener {
            if (binding.switchPureUsbMic.isEnabled) binding.switchPureUsbMic.toggle()
        }
        binding.rowBtMic.setOnClickListener {
            if (binding.switchBtMic.isEnabled) binding.switchBtMic.toggle()
        }
        binding.rowBtAllowInCall.setOnClickListener {
            if (binding.switchBtAllowInCall.isEnabled) binding.switchBtAllowInCall.toggle()
        }
        binding.rowBtKeepA2dp.setOnClickListener {
            if (binding.switchBtKeepA2dp.isEnabled) binding.switchBtKeepA2dp.toggle()
        }
        binding.rowHotToggle.setOnClickListener {
            if (binding.switchHotToggle.isEnabled) binding.switchHotToggle.toggle()
        }

        binding.cardHero.setOnClickListener {
            if (!systemServerActive) {
                showActivationGuideSheet()
            } else {
                startActivity(Intent(this, DiagnosticsActivity::class.java))
            }
        }

        binding.tileWiredStatus.setOnClickListener {
            startActivity(Intent(this, AudioMonitorActivity::class.java))
        }
        binding.tileBtStatus.setOnClickListener {
            startActivity(Intent(this, AudioMonitorActivity::class.java))
        }
        binding.layoutBtCodecStrip.setOnClickListener {
            startActivity(Intent(this, AudioMonitorActivity::class.java))
        }
        binding.itemAudioMonitor.setOnClickListener {
            startActivity(Intent(this, AudioMonitorActivity::class.java))
        }
        binding.itemDiagnostics.setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
        binding.itemAdvanced.setOnClickListener {
            startActivity(Intent(this, AdvancedSettingsActivity::class.java))
        }
    }

    private fun pingSystemServer() {
        ModuleStatus.querySystemServerStatus(this)
        mainHandler.removeCallbacks(pingTimeoutRunnable)
        mainHandler.postDelayed(pingTimeoutRunnable, 1100L)
    }

    private fun onSystemServerStatusReceived(bundle: Bundle) {
        mainHandler.removeCallbacks(pingTimeoutRunnable)
        systemServerActive = bundle.getBoolean("active", false)
        statusCheckedOnce = true
        hookPointsCount = bundle.getStringArrayList("hook_points")?.size ?: 0
        val wiredBlocked = bundle.getInt("blocked_count", 0)
        val btBlocked = bundle.getInt("bt_blocked_count", 0)
        totalBlockedCount = wiredBlocked + btBlocked
        frameworkSummary = bundle.getString("framework_summary").orEmpty()
        latestBtSnapshot = BluetoothCodecSnapshot.fromBundle(bundle.getBundle("bt_codec_bundle"))
        renderHeroState()
        refreshDualConnectionTiles()
    }

    private fun renderHeroState() {
        val svcLabel = ForceMicApp.frameworkLabel()
        val apiTag = frameworkSummary.ifBlank { svcLabel ?: "API 102" }

        when {
            !statusCheckedOnce && !systemServerActive -> {
                styleHeroCard(
                    bgRes = R.color.status_paused_bg,
                    fgRes = R.color.status_paused_fg,
                    iconRes = R.drawable.ic_mic,
                    title = getString(R.string.hero_checking_title),
                    badge = getString(R.string.hero_checking_sub),
                    subtitle = getString(R.string.hero_active_sub),
                    actionHint = "正在连接系统框架…"
                )
            }

            systemServerActive && config.enabled -> {
                val activeScopeLabel = when {
                    config.blockBluetoothMic && config.blockBluetoothScoKeepA2dp ->
                        "有线 + 蓝牙麦已拦截 · 强保立体声"
                    config.blockBluetoothMic ->
                        "有线 + 蓝牙麦均由手机麦接管"
                    else ->
                        getString(R.string.hero_active_sub)
                }
                styleHeroCard(
                    bgRes = R.color.status_ok_bg,
                    fgRes = R.color.status_ok_fg,
                    iconRes = R.drawable.ic_shield_check,
                    title = getString(R.string.hero_active_title),
                    badge = "$apiTag · 已拦截 $totalBlockedCount 次",
                    subtitle = activeScopeLabel,
                    actionHint = "点此查看系统诊断 · 点下方状态卡可实测"
                )
                binding.tvNavDiagnosticsSub.text = "$apiTag · $hookPointsCount 个挂载点 · 已拦截 $totalBlockedCount 次"
            }

            systemServerActive && !config.enabled -> {
                styleHeroCard(
                    bgRes = R.color.status_paused_bg,
                    fgRes = R.color.status_paused_fg,
                    iconRes = R.drawable.ic_mic,
                    title = getString(R.string.hero_paused_title),
                    badge = "$apiTag · 保护已关闭",
                    subtitle = getString(R.string.hero_paused_sub),
                    actionHint = "打开右上角开关立即恢复"
                )
                binding.tvNavDiagnosticsSub.text = "$apiTag · 当前已暂停拦截"
            }

            else -> {
                val selfHooked = ModuleStatus.isSelfModuleHooked()
                val svcBound = svcLabel != null
                styleHeroCard(
                    bgRes = R.color.status_warn_bg,
                    fgRes = R.color.status_warn_fg,
                    iconRes = R.drawable.ic_info,
                    title = when {
                        svcBound -> "请重启或软重启以激活系统框架"
                        selfHooked -> getString(R.string.hero_self_only_title)
                        else -> getString(R.string.hero_inactive_title)
                    },
                    badge = svcLabel ?: if (selfHooked) "请检查系统框架作用域" else "未检测到系统框架 Hook",
                    subtitle = if (svcBound) {
                        "已连接 $svcLabel，请确认勾选「系统框架」后重启（临时 Root 请软重启）"
                    } else {
                        getString(if (selfHooked) R.string.hero_self_only_sub else R.string.hero_inactive_sub)
                    },
                    actionHint = "点此查看激活指引"
                )
                binding.tvNavDiagnosticsSub.text = getString(R.string.nav_diagnostics_desc)
            }
        }
    }

    private fun styleHeroCard(
        bgRes: Int,
        fgRes: Int,
        iconRes: Int,
        title: String,
        badge: String,
        subtitle: String,
        actionHint: String
    ) {
        val bg = ContextCompat.getColor(this, bgRes)
        val fg = ContextCompat.getColor(this, fgRes)
        binding.cardHero.setCardBackgroundColor(bg)
        binding.heroIconContainer.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.md_surface_card)
        )
        binding.ivHeroIcon.setImageResource(iconRes)
        binding.ivHeroIcon.imageTintList = ColorStateList.valueOf(fg)
        binding.tvHeroTitle.setTextColor(fg)
        binding.tvHeroTitle.text = title
        binding.tvHeroBadge.setTextColor(fg)
        binding.tvHeroBadge.text = badge
        binding.tvHeroSubtitle.setTextColor(fg)
        binding.tvHeroSubtitle.text = subtitle
        binding.tvHeroActionHint.setTextColor(fg)
        binding.tvHeroActionHint.text = actionHint
    }

    private fun refreshDualConnectionTiles() {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        // 1. Wired tile (3.5mm + Type-C)
        val hasUsbOut = outputs.any { AudioDeviceConstants.isUsbOutputPublicType(it.type) }
        val has35mmOut = outputs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        }
        val hasWiredMicOnline = inputs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

        if (hasUsbOut || has35mmOut) {
            val typeLabel = when {
                hasUsbOut && has35mmOut -> "3.5mm + Type-C"
                hasUsbOut -> "Type-C 已连接"
                else -> "3.5mm 已连接"
            }
            binding.tvTileWiredState.text = if (hasWiredMicOnline) "$typeLabel · 麦在线" else "$typeLabel · 手机麦"
            binding.tvTileWiredDetail.text = if (hasWiredMicOnline) "耳机麦未被屏蔽" else "已接管为内置麦克风"
            val tintRes = if (hasWiredMicOnline) R.color.status_warn_fg else R.color.status_ok_fg
            binding.ivTileWiredIcon.setImageResource(if (hasUsbOut) R.drawable.ic_usb else R.drawable.ic_headphones)
            binding.ivTileWiredIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, tintRes))
            binding.tvTileWiredState.setTextColor(ContextCompat.getColor(this, tintRes))
        } else {
            binding.ivTileWiredIcon.setImageResource(R.drawable.ic_headphones)
            binding.ivTileWiredIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.md_text_secondary)
            )
            binding.tvTileWiredState.setTextColor(ContextCompat.getColor(this, R.color.md_text_primary))
            binding.tvTileWiredState.text = "未连接"
            binding.tvTileWiredDetail.text = "3.5mm / Type-C 待接入"
        }

        // 2. Bluetooth wireless tile + Bluetooth section live codec strip
        val btStatus = BluetoothCodecResolver.resolve(this, latestBtSnapshot)
        val hasBtMicOnline = inputs.any { AudioDeviceConstants.isBluetoothPublicType(it.type) }

        if (btStatus.connected) {
            binding.ivTileBtIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_bt_fg)
            )
            val stateLabel = when {
                config.enabled && config.blockBluetoothMic && config.blockBluetoothScoKeepA2dp ->
                    "已连接 · 强保立体声"
                config.enabled && config.blockBluetoothMic && !hasBtMicOnline ->
                    "已连接 · 麦已屏蔽"
                config.enabled && config.blockBluetoothMic && hasBtMicOnline ->
                    "已连接 · 蓝牙麦在线"
                else -> "已连接 · 零影响"
            }
            binding.tvTileBtState.setTextColor(ContextCompat.getColor(this, R.color.status_bt_fg))
            binding.tvTileBtState.text = stateLabel
            binding.tvTileBtDetail.text = btStatus.compactCodecLine.ifEmpty { btStatus.deviceName }

            // Show live Bluetooth codec strip inside the Bluetooth rules card
            binding.layoutBtCodecStrip.visibility = View.VISIBLE
            binding.tvHomeBtName.text = btStatus.deviceName
            binding.tvHomeBtModePill.text = btStatus.linkModeLabel
            binding.pillHomeBtCodec.text = if (btStatus.bitrateLabel.isNotEmpty()) {
                "${btStatus.codecLabel} · ${btStatus.bitrateLabel}"
            } else {
                "编码 ${btStatus.codecLabel}"
            }
            binding.pillHomeBtRate.text = btStatus.sampleRateLabel
            binding.pillHomeBtBits.text = btStatus.bitDepthLabel
        } else {
            binding.ivTileBtIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.md_text_secondary)
            )
            binding.tvTileBtState.setTextColor(ContextCompat.getColor(this, R.color.md_text_primary))
            binding.tvTileBtState.text = "未连接"
            binding.tvTileBtDetail.text = if (config.enabled && config.blockBluetoothMic) {
                "已开启蓝牙麦屏蔽"
            } else {
                "当前默认不屏蔽蓝牙麦"
            }
            binding.layoutBtCodecStrip.visibility = View.GONE
        }
    }

    private fun showActivationGuideSheet() {
        val sheet = BottomSheetDialog(this)
        val sheetBinding = DialogActivationGuideBinding.inflate(layoutInflater)
        sheetBinding.btnGuideClose.setOnClickListener { sheet.dismiss() }
        sheet.setContentView(sheetBinding.root)
        sheet.show()
    }
}
