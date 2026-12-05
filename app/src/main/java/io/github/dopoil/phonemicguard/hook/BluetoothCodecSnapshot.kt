package io.github.dopoil.phonemicguard.hook

import android.bluetooth.BluetoothCodecConfig
import android.os.Build
import android.os.Bundle
import java.util.Locale

/**
 * Snapshot of active Bluetooth audio codec parameters (codec, sample rate, bit depth,
 * channel mode, LDAC/vendor bitrate hint, profile mode) captured directly from system_server
 * with zero Bluetooth runtime permissions required by the UI app.
 */
data class BluetoothCodecSnapshot(
    val connected: Boolean = false,
    val deviceName: String = "",
    val codecName: String = "",
    val sampleRateHz: Int = 0,
    val bitsPerSample: Int = 0,
    val channelMode: String = "",
    val bitrateHint: String = "",
    val transportLabel: String = ""
) {
    fun hasDetailedMetrics(): Boolean =
        codecName.isNotEmpty() || sampleRateHz > 0 || bitsPerSample > 0

    fun formatSampleRate(): String = when {
        sampleRateHz <= 0 -> "--"
        sampleRateHz % 1000 == 0 -> "${sampleRateHz / 1000} kHz"
        else -> String.format(Locale.US, "%.1f kHz", sampleRateHz / 1000.0)
    }

    fun formatBitDepth(): String = if (bitsPerSample > 0) "${bitsPerSample}-bit" else "--"

    fun compactSummary(): String {
        val parts = buildList {
            if (codecName.isNotEmpty()) {
                add(if (bitrateHint.isNotEmpty()) "$codecName ($bitrateHint)" else codecName)
            }
            if (sampleRateHz > 0) add(formatSampleRate())
            if (bitsPerSample > 0) add(formatBitDepth())
        }
        return parts.joinToString(" · ")
    }

    fun toBundle(): Bundle = Bundle().apply {
        putBoolean("connected", connected)
        putString("device_name", deviceName)
        putString("codec_name", codecName)
        putInt("sample_rate_hz", sampleRateHz)
        putInt("bits_per_sample", bitsPerSample)
        putString("channel_mode", channelMode)
        putString("bitrate_hint", bitrateHint)
        putString("transport_label", transportLabel)
    }

    companion object {
        fun fromBundle(bundle: Bundle?): BluetoothCodecSnapshot? {
            if (bundle == null) return null
            return BluetoothCodecSnapshot(
                connected = bundle.getBoolean("connected", false),
                deviceName = bundle.getString("device_name").orEmpty(),
                codecName = bundle.getString("codec_name").orEmpty(),
                sampleRateHz = bundle.getInt("sample_rate_hz", 0),
                bitsPerSample = bundle.getInt("bits_per_sample", 0),
                channelMode = bundle.getString("channel_mode").orEmpty(),
                bitrateHint = bundle.getString("bitrate_hint").orEmpty(),
                transportLabel = bundle.getString("transport_label").orEmpty()
            )
        }

        fun fromCodecStatus(
            status: Any?,
            deviceName: String = "",
            transportLabel: String = "A2DP"
        ): BluetoothCodecSnapshot? {
            if (status == null) return null
            val configObj = ReflectUtil.callNoArg(status, "getCodecConfig") ?: return null

            val codecType = (ReflectUtil.callNoArg(configObj, "getCodecType") as? Int) ?: -1
            val sampleMask = (ReflectUtil.callNoArg(configObj, "getSampleRate") as? Int) ?: 0
            val bitsMask = (ReflectUtil.callNoArg(configObj, "getBitsPerSample") as? Int) ?: 0
            val channelMask = (ReflectUtil.callNoArg(configObj, "getChannelMode") as? Int) ?: 0
            val spec1 = (ReflectUtil.callNoArg(configObj, "getCodecSpecific1") as? Long) ?: 0L

            val codecName = resolveCodecName(configObj, codecType)
            val sampleHz = decodeSampleRate(sampleMask)
            val bits = decodeBitsPerSample(bitsMask)
            val ch = decodeChannelMode(channelMask)
            val bitrate = decodeBitrateHint(codecName, codecType, spec1)

            return BluetoothCodecSnapshot(
                connected = true,
                deviceName = deviceName,
                codecName = codecName,
                sampleRateHz = sampleHz,
                bitsPerSample = bits,
                channelMode = ch,
                bitrateHint = bitrate,
                transportLabel = transportLabel
            )
        }

        private fun resolveCodecName(configObj: Any, codecType: Int): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val extType = ReflectUtil.callNoArg(configObj, "getExtendedCodecType")
                if (extType != null) {
                    val extName = (ReflectUtil.callNoArg(extType, "getCodecName") as? String)?.trim()
                    if (!extName.isNullOrEmpty() && !extName.equals("UNKNOWN", ignoreCase = true)) {
                        return extName
                    }
                }
            }
            val directName = (ReflectUtil.callNoArg(configObj, "getCodecName") as? String)?.trim()
            if (!directName.isNullOrEmpty() && !directName.equals("UNKNOWN", ignoreCase = true)) {
                return directName
            }
            return when (codecType) {
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC -> "SBC"
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC -> "AAC"
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX -> "aptX"
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD -> "aptX HD"
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC -> "LDAC"
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_LC3 -> "LC3"
                BluetoothCodecConfig.SOURCE_CODEC_TYPE_OPUS -> "Opus"
                else -> {
                    val raw = configObj.toString()
                    val m = Regex("""mCodecType\s*:\s*([A-Za-z0-9_+\- ]+)""").find(raw)
                    m?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: "Codec #$codecType"
                }
            }
        }

        fun decodeSampleRate(mask: Int): Int = when {
            (mask and BluetoothCodecConfig.SAMPLE_RATE_192000) != 0 -> 192000
            (mask and BluetoothCodecConfig.SAMPLE_RATE_176400) != 0 -> 176400
            (mask and BluetoothCodecConfig.SAMPLE_RATE_96000) != 0 -> 96000
            (mask and BluetoothCodecConfig.SAMPLE_RATE_88200) != 0 -> 88200
            (mask and BluetoothCodecConfig.SAMPLE_RATE_48000) != 0 -> 48000
            (mask and BluetoothCodecConfig.SAMPLE_RATE_44100) != 0 -> 44100
            else -> 0
        }

        fun decodeBitsPerSample(mask: Int): Int = when {
            (mask and BluetoothCodecConfig.BITS_PER_SAMPLE_32) != 0 -> 32
            (mask and BluetoothCodecConfig.BITS_PER_SAMPLE_24) != 0 -> 24
            (mask and BluetoothCodecConfig.BITS_PER_SAMPLE_16) != 0 -> 16
            else -> 0
        }

        fun decodeChannelMode(mask: Int): String = when {
            (mask and BluetoothCodecConfig.CHANNEL_MODE_STEREO) != 0 -> "立体声"
            (mask and BluetoothCodecConfig.CHANNEL_MODE_MONO) != 0 -> "单声道"
            else -> ""
        }

        fun decodeBitrateHint(codecName: String, codecType: Int, codecSpecific1: Long): String {
            if (codecType == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC ||
                codecName.equals("LDAC", ignoreCase = true)
            ) {
                return when (codecSpecific1) {
                    1000L -> "990 kbps"
                    1001L -> "660 kbps"
                    1002L -> "330 kbps"
                    1003L -> "自适应"
                    else -> ""
                }
            }
            return ""
        }
    }
}
