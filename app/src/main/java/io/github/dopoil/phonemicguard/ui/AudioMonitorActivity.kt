package io.github.dopoil.phonemicguard.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.dopoil.phonemicguard.R
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.dopoil.phonemicguard.config.UiPrefsStore
import io.github.dopoil.phonemicguard.databinding.ActivityAudioMonitorBinding
import io.github.dopoil.phonemicguard.databinding.ItemAudioDeviceBinding
import io.github.dopoil.phonemicguard.hook.AudioDeviceConstants
import io.github.dopoil.phonemicguard.hook.BluetoothCodecSnapshot
import java.util.Locale

class AudioMonitorActivity : AppCompatActivity(), MicTester.Listener {

    private lateinit var binding: ActivityAudioMonitorBinding
    private lateinit var audioManager: AudioManager
    private val micTester = MicTester()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingMicAction: (() -> Unit)? = null
    private var latestBtSnapshot: BluetoothCodecSnapshot? = null
    private var config = ModuleConfig()

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingMicAction?.invoke()
        } else {
            Toast.makeText(this, R.string.monitor_mic_permission, Toast.LENGTH_LONG).show()
        }
        pendingMicAction = null
    }

    private val statusReplyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != ModuleConfig.ACTION_STATUS_REPLY) return
            val bundle = intent.getBundleExtra(ModuleConfig.EXTRA_STATUS_BUNDLE) ?: return
            latestBtSnapshot = BluetoothCodecSnapshot.fromBundle(bundle.getBundle("bt_codec_bundle"))
            renderBluetoothCodecCard()
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            refreshDevices()
            mainHandler.postDelayed({ ModuleStatus.querySystemServerStatus(this@AudioMonitorActivity) }, 350L)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            refreshDevices()
            mainHandler.postDelayed({ ModuleStatus.querySystemServerStatus(this@AudioMonitorActivity) }, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAudioMonitorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiEdgeToEdge.apply(this, binding.scrollView)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        config = UiPrefsStore.load(this)

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnToggleMicTest.setOnClickListener {
            if (micTester.isMonitoring) {
                micTester.stopMonitor()
            } else {
                ensureMicPermissionThen { micTester.startMonitor(this, this@AudioMonitorActivity) }
            }
        }

        binding.btnRecordPlayback.setOnClickListener {
            ensureMicPermissionThen { micTester.recordAndPlayback3s(this, this@AudioMonitorActivity) }
        }

        binding.btnRefreshDevices.setOnClickListener {
            config = UiPrefsStore.load(this)
            refreshDevices()
            ModuleStatus.querySystemServerStatus(this)
            Toast.makeText(this, R.string.monitor_devices_refreshed, Toast.LENGTH_SHORT).show()
        }

        registerStatusReceiver()
        refreshDevices()
        ModuleStatus.querySystemServerStatus(this)
    }

    override fun onStart() {
        super.onStart()
        config = UiPrefsStore.load(this)
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        refreshDevices()
        ModuleStatus.querySystemServerStatus(this)
    }

    override fun onStop() {
        super.onStop()
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        micTester.stopMonitor()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(statusReplyReceiver) }
        micTester.stopMonitor()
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

    private fun ensureMicPermissionThen(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingMicAction = action
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun refreshDevices() {
        renderBluetoothCodecCard()
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        populateDeviceList(binding.containerInputDevices, inputs, isInput = true)
        populateDeviceList(binding.containerOutputDevices, outputs, isInput = false)
    }

    private fun renderBluetoothCodecCard() {
        val status = BluetoothCodecResolver.resolve(this, latestBtSnapshot)
        if (!status.connected) {
            binding.tvBtCodecDeviceName.text = getString(R.string.monitor_bt_spec_disconnected)
            binding.tvBtCodecSub.text = getString(R.string.monitor_bt_spec_desc)
            binding.tvBtLinkModePill.text = getString(R.string.state_not_connected)
            binding.tvBtLinkModePill.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.md_surface_subtle)
            )
            binding.tvBtLinkModePill.setTextColor(ContextCompat.getColor(this, R.color.md_text_secondary))
            binding.tvBtMetricCodec.text = "--"
            binding.tvBtMetricBitrate.text = getString(R.string.monitor_codec_format)
            binding.tvBtMetricRate.text = "--"
            binding.tvBtMetricBits.text = "--"
            binding.tvBtMetricChannel.text = getString(R.string.monitor_channel_mode)
            return
        }

        binding.tvBtCodecDeviceName.text = status.deviceName
        binding.tvBtCodecSub.text = if (config.enabled && config.blockBluetoothMic) {
            if (config.blockBluetoothScoKeepA2dp) {
                getString(R.string.monitor_bt_blocked_stereo)
            } else {
                getString(R.string.monitor_bt_blocked_phone_mic)
            }
        } else {
            getString(R.string.monitor_bt_unblocked)
        }

        binding.tvBtLinkModePill.text = status.linkModeLabel
        val (pillBg, pillFg) = if (status.isScoActive) {
            R.color.status_warn_bg to R.color.status_warn_fg
        } else {
            R.color.status_bt_bg to R.color.status_bt_fg
        }
        binding.tvBtLinkModePill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, pillBg))
        binding.tvBtLinkModePill.setTextColor(ContextCompat.getColor(this, pillFg))

        binding.tvBtMetricCodec.text = status.codecLabel
        binding.tvBtMetricBitrate.text = if (status.bitrateLabel.isNotEmpty()) {
            getString(R.string.monitor_codec_bitrate, status.bitrateLabel)
        } else {
            getString(R.string.monitor_codec_format)
        }
        binding.tvBtMetricRate.text = status.sampleRateLabel
        binding.tvBtMetricBits.text = status.bitDepthLabel
        binding.tvBtMetricChannel.text = if (status.channelLabel.isNotEmpty()) {
            getString(R.string.monitor_channel_label, status.channelLabel)
        } else {
            getString(R.string.monitor_channel_mode)
        }
    }

    private fun populateDeviceList(
        container: LinearLayout,
        devices: Array<AudioDeviceInfo>,
        isInput: Boolean
    ) {
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)

        if (devices.isEmpty()) {
            val row = ItemAudioDeviceBinding.inflate(inflater, container, false)
            row.tvDeviceName.text = getString(
                if (isInput) R.string.monitor_no_input_device else R.string.monitor_no_output_device
            )
            row.tvDeviceMeta.visibility = View.GONE
            row.tvDeviceTag.visibility = View.GONE
            container.addView(row.root)
            return
        }

        devices.forEachIndexed { index, dev ->
            val row = ItemAudioDeviceBinding.inflate(inflater, container, false)
            val info = classifyDeviceUi(dev, isInput)

            row.ivDeviceIcon.setImageResource(info.iconRes)
            row.deviceIconBg.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, info.bgRes))
            row.ivDeviceIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, info.fgRes))

            row.tvDeviceName.text = info.friendlyName
            if (info.meta.isNotEmpty()) {
                row.tvDeviceMeta.text = info.meta
                row.tvDeviceMeta.visibility = View.VISIBLE
            } else {
                row.tvDeviceMeta.visibility = View.GONE
            }

            row.tvDeviceTag.text = info.tagText
            row.tvDeviceTag.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, info.bgRes))
            row.tvDeviceTag.setTextColor(ContextCompat.getColor(this, info.fgRes))

            container.addView(row.root)

            if (index < devices.lastIndex) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (resources.displayMetrics.density).toInt().coerceAtLeast(1)
                    ).apply {
                        marginStart = (64 * resources.displayMetrics.density).toInt()
                        marginEnd = (16 * resources.displayMetrics.density).toInt()
                    }
                    setBackgroundColor(ContextCompat.getColor(context, R.color.md_outline_subtle))
                }
                container.addView(divider)
            }
        }
    }

    private data class DeviceUiSpec(
        val friendlyName: String,
        val meta: String,
        val tagText: String,
        val iconRes: Int,
        val bgRes: Int,
        val fgRes: Int
    )

    private fun classifyDeviceUi(dev: AudioDeviceInfo, isInput: Boolean): DeviceUiSpec {
        val product = dev.productName?.toString()?.trim().orEmpty()
        val addr = dev.address?.trim().orEmpty()
        val meta = buildList {
            if (product.isNotEmpty() && !product.equals(Build.MODEL, ignoreCase = true)) {
                add(product)
            }
            if (addr.isNotEmpty()) add(addr)
        }.joinToString(" · ")

        return when {
            dev.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_phone_builtin_mic),
                meta = meta.ifEmpty { getString(R.string.monitor_main_secondary_mic) },
                tagText = getString(R.string.monitor_tag_builtin_mic),
                iconRes = R.drawable.ic_mic,
                bgRes = R.color.status_ok_bg,
                fgRes = R.color.status_ok_fg
            )

            AudioDeviceConstants.isBluetoothPublicType(dev.type) -> {
                val btName = when (dev.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> getString(R.string.monitor_bt_call_headset)
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> getString(R.string.monitor_bt_media_headset)
                    26 -> getString(R.string.monitor_bt_le_headset)
                    27 -> getString(R.string.monitor_bt_le_speaker)
                    else -> getString(R.string.monitor_bt_audio_device)
                }
                val btBlockActive = isInput && config.enabled && config.blockBluetoothMic
                DeviceUiSpec(
                    friendlyName = btName,
                    meta = meta,
                    tagText = when {
                        !isInput -> getString(R.string.monitor_bt_playback)
                        btBlockActive -> getString(R.string.monitor_bt_mic_online)
                        else -> getString(R.string.monitor_bt_retained)
                    },
                    iconRes = R.drawable.ic_bluetooth,
                    bgRes = if (btBlockActive) R.color.status_warn_bg else R.color.status_bt_bg,
                    fgRes = if (btBlockActive) R.color.status_warn_fg else R.color.status_bt_fg
                )
            }

            dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> DeviceUiSpec(
                friendlyName = getString(
                    if (isInput) R.string.monitor_wired_headset_mic else R.string.monitor_wired_headphones
                ),
                meta = meta,
                tagText = getString(if (isInput) R.string.monitor_wired_mic_online else R.string.monitor_wired_playback),
                iconRes = R.drawable.ic_headphones,
                bgRes = if (isInput) R.color.status_warn_bg else R.color.status_ok_bg,
                fgRes = if (isInput) R.color.status_warn_fg else R.color.status_ok_fg
            )

            dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_wired_headphones_no_mic),
                meta = meta,
                tagText = getString(R.string.monitor_wired_playback),
                iconRes = R.drawable.ic_headphones,
                bgRes = R.color.status_ok_bg,
                fgRes = R.color.status_ok_fg
            )

            dev.type == AudioDeviceInfo.TYPE_USB_HEADSET -> DeviceUiSpec(
                friendlyName = getString(
                    if (isInput) R.string.monitor_usb_digital_mic else R.string.monitor_usb_digital_headphones
                ),
                meta = meta,
                tagText = getString(if (isInput) R.string.monitor_usb_mic_online else R.string.monitor_typec_playback),
                iconRes = R.drawable.ic_usb,
                bgRes = if (isInput) R.color.status_warn_bg else R.color.status_ok_bg,
                fgRes = if (isInput) R.color.status_warn_fg else R.color.status_ok_fg
            )

            dev.type == AudioDeviceInfo.TYPE_USB_DEVICE || dev.type == AudioDeviceInfo.TYPE_USB_ACCESSORY -> DeviceUiSpec(
                friendlyName = getString(
                    if (isInput) R.string.monitor_usb_external_mic else R.string.monitor_usb_audio_output
                ),
                meta = meta,
                tagText = getString(if (isInput) R.string.monitor_usb_input else R.string.monitor_usb_playback),
                iconRes = R.drawable.ic_usb,
                bgRes = if (isInput) R.color.status_paused_bg else R.color.status_ok_bg,
                fgRes = if (isInput) R.color.status_paused_fg else R.color.status_ok_fg
            )

            dev.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_phone_speaker),
                meta = meta,
                tagText = getString(R.string.monitor_builtin_playback),
                iconRes = R.drawable.ic_graphic_eq,
                bgRes = R.color.status_paused_bg,
                fgRes = R.color.status_paused_fg
            )

            dev.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_phone_earpiece),
                meta = meta,
                tagText = getString(R.string.monitor_builtin_earpiece),
                iconRes = R.drawable.ic_graphic_eq,
                bgRes = R.color.status_paused_bg,
                fgRes = R.color.status_paused_fg
            )

            dev.type == AudioDeviceInfo.TYPE_TELEPHONY -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_telephony_channel),
                meta = meta,
                tagText = getString(R.string.monitor_system_channel),
                iconRes = R.drawable.ic_mic,
                bgRes = R.color.status_paused_bg,
                fgRes = R.color.status_paused_fg
            )

            dev.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_system_loopback),
                meta = meta,
                tagText = getString(R.string.monitor_system_channel),
                iconRes = R.drawable.ic_graphic_eq,
                bgRes = R.color.status_paused_bg,
                fgRes = R.color.status_paused_fg
            )

            else -> DeviceUiSpec(
                friendlyName = getString(R.string.monitor_other_device, dev.type),
                meta = meta,
                tagText = getString(if (isInput) R.string.monitor_input else R.string.monitor_output),
                iconRes = R.drawable.ic_mic,
                bgRes = R.color.status_paused_bg,
                fgRes = R.color.status_paused_fg
            )
        }
    }

    override fun onLevelUpdate(progress: Int, dbFs: Double, routedDevice: AudioDeviceInfo?) {
        binding.progressMicLevel.setProgressCompat(progress, true)
        binding.tvMicDbLarge.text = String.format(Locale.US, "%.1f dBFS", dbFs)

        if (routedDevice != null) {
            val (pillText, bgRes, fgRes) = when {
                routedDevice.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                    Triple(getString(R.string.monitor_route_phone_mic), R.color.status_ok_bg, R.color.status_ok_fg)
                AudioDeviceConstants.isBluetoothPublicType(routedDevice.type) ->
                    Triple(getString(R.string.monitor_route_bt_mic), R.color.status_bt_bg, R.color.status_bt_fg)
                else ->
                    Triple(getString(R.string.monitor_route_external_mic), R.color.status_warn_bg, R.color.status_warn_fg)
            }
            binding.tvRoutedPill.text = pillText
            binding.tvRoutedPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
            binding.tvRoutedPill.setTextColor(ContextCompat.getColor(this, fgRes))
            binding.tvRoutedDetail.text = getString(
                R.string.monitor_routed_hardware,
                AudioDeviceFormatter.describeDevice(this, routedDevice)
            )
        }
    }

    override fun onMonitorStateChanged(running: Boolean) {
        binding.btnToggleMicTest.text = getString(
            if (running) R.string.btn_stop_mic_test else R.string.btn_start_mic_test
        )
        binding.btnRecordPlayback.isEnabled = !running
        if (!running) {
            binding.progressMicLevel.setProgressCompat(0, true)
            binding.tvMicDbLarge.text = "--.- dBFS"
            binding.tvRoutedPill.text = getString(R.string.mic_routed_idle)
            binding.tvRoutedPill.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.md_surface_subtle)
            )
            binding.tvRoutedPill.setTextColor(ContextCompat.getColor(this, R.color.md_text_secondary))
            binding.tvRoutedDetail.text = getString(R.string.monitor_routed_waiting)
        }
    }

    override fun onRecordPlaybackState(statusText: String, busy: Boolean) {
        binding.btnRecordPlayback.text = statusText
        binding.btnRecordPlayback.isEnabled = !busy
        binding.btnToggleMicTest.isEnabled = !busy
    }

    override fun onError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
