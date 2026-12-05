package io.github.dopoil.phonemicguard.ui

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import io.github.dopoil.phonemicguard.R
import io.github.dopoil.phonemicguard.hook.AudioDeviceConstants
import io.github.dopoil.phonemicguard.hook.BluetoothCodecSnapshot

data class BluetoothUiStatus(
    val connected: Boolean,
    val deviceName: String,
    val codecLabel: String,
    val sampleRateLabel: String,
    val bitDepthLabel: String,
    val channelLabel: String,
    val bitrateLabel: String,
    val linkModeLabel: String,
    val isScoActive: Boolean,
    val compactCodecLine: String
)

/**
 * Combines exact system_server BluetoothCodecSnapshot telemetry with zero-permission
 * AudioManager fallback so Bluetooth codec, sample rate, and bit depth always display cleanly.
 */
object BluetoothCodecResolver {

    @Suppress("DEPRECATION")
    fun resolve(
        context: Context,
        snapshot: BluetoothCodecSnapshot?
    ): BluetoothUiStatus {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)

        val a2dpOut = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val bleOut = outputs.firstOrNull {
            it.type == AudioDeviceConstants.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceConstants.TYPE_BLE_SPEAKER
        }
        val scoOut = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val btIn = inputs.firstOrNull { AudioDeviceConstants.isBluetoothPublicType(it.type) }

        val activeOut = a2dpOut ?: bleOut ?: scoOut
        val isConnected = (snapshot?.connected == true) || activeOut != null || btIn != null
        if (!isConnected) {
            return BluetoothUiStatus(
                connected = false,
                deviceName = context.getString(R.string.monitor_bt_no_device),
                codecLabel = "--",
                sampleRateLabel = "--",
                bitDepthLabel = "--",
                channelLabel = "",
                bitrateLabel = "",
                linkModeLabel = context.getString(R.string.state_not_connected),
                isScoActive = false,
                compactCodecLine = ""
            )
        }

        val scoOn = isScoLinkActive(am)
        val linkMode = when {
            scoOn -> context.getString(R.string.monitor_sco_low_quality)
            bleOut != null || snapshot?.transportLabel == "LE Audio" -> "LE Audio"
            a2dpOut != null || snapshot?.transportLabel == "A2DP" -> context.getString(R.string.monitor_a2dp_media)
            else -> context.getString(R.string.monitor_bt_audio)
        }

        val devName = snapshot?.deviceName?.takeIf { it.isNotBlank() }
            ?: activeOut?.productName?.toString()?.trim()?.takeIf { it.isNotBlank() }
            ?: btIn?.productName?.toString()?.trim()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.monitor_bt_headset)

        val codecLabel = when {
            scoOn -> "CVSD / mSBC"
            !snapshot?.codecName.isNullOrBlank() -> snapshot!!.codecName
            bleOut != null -> "LC3"
            a2dpOut != null -> "A2DP"
            else -> "SCO"
        }

        val sampleHz = when {
            scoOn -> 16000
            snapshot != null && snapshot.sampleRateHz > 0 -> snapshot.sampleRateHz
            else -> inferMaxSampleRate(activeOut)
        }
        val sampleLabel = when {
            sampleHz <= 0 -> "--"
            sampleHz % 1000 == 0 -> "${sampleHz / 1000} kHz"
            else -> String.format(java.util.Locale.US, "%.1f kHz", sampleHz / 1000.0)
        }

        val bits = when {
            scoOn -> 16
            snapshot != null && snapshot.bitsPerSample > 0 -> snapshot.bitsPerSample
            else -> inferMaxBitDepth(activeOut)
        }
        val bitLabel = if (bits > 0) "${bits}-bit" else "--"

        val chLabel = when {
            scoOn -> context.getString(R.string.monitor_mono)
            snapshot?.channelMode == "立体声" -> context.getString(R.string.monitor_stereo)
            snapshot?.channelMode == "单声道" -> context.getString(R.string.monitor_mono)
            !snapshot?.channelMode.isNullOrBlank() -> snapshot!!.channelMode
            activeOut != null && activeOut.channelCounts.any { it >= 2 } -> context.getString(R.string.monitor_stereo)
            else -> ""
        }

        val bitrateLabel = if (scoOn) "" else when (snapshot?.bitrateHint) {
            "自适应" -> context.getString(R.string.monitor_adaptive)
            else -> snapshot?.bitrateHint.orEmpty()
        }

        val compactParts = buildList {
            if (codecLabel != "--") {
                add(if (bitrateLabel.isNotEmpty()) "$codecLabel $bitrateLabel" else codecLabel)
            }
            if (sampleLabel != "--") add(sampleLabel)
            if (bitLabel != "--") add(bitLabel)
        }

        return BluetoothUiStatus(
            connected = true,
            deviceName = devName,
            codecLabel = codecLabel,
            sampleRateLabel = sampleLabel,
            bitDepthLabel = bitLabel,
            channelLabel = chLabel,
            bitrateLabel = bitrateLabel,
            linkModeLabel = linkMode,
            isScoActive = scoOn,
            compactCodecLine = compactParts.joinToString(" · ")
        )
    }

    @Suppress("DEPRECATION")
    private fun isScoLinkActive(am: AudioManager): Boolean {
        if (runCatching { am.isBluetoothScoOn }.getOrDefault(false)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = runCatching { am.communicationDevice }.getOrNull()
            if (comm != null && comm.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                return true
            }
        }
        return false
    }

    private fun inferMaxSampleRate(dev: AudioDeviceInfo?): Int {
        if (dev == null) return 0
        val rates = dev.sampleRates
        if (rates.isEmpty()) return 0
        return rates.maxOrNull() ?: 0
    }

    private fun inferMaxBitDepth(dev: AudioDeviceInfo?): Int {
        if (dev == null) return 0
        val encs = dev.encodings
        if (encs.isEmpty()) return 0
        return when {
            encs.any {
                it == AudioFormat.ENCODING_PCM_32BIT ||
                    it == AudioFormat.ENCODING_PCM_FLOAT
            } -> 32
            encs.any { it == AudioFormat.ENCODING_PCM_24BIT_PACKED } -> 24
            encs.any { it == AudioFormat.ENCODING_PCM_16BIT } -> 16
            else -> 0
        }
    }
}
