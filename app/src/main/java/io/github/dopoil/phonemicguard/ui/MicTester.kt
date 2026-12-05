package io.github.dopoil.phonemicguard.ui

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import io.github.dopoil.phonemicguard.R
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Interactive microphone verifier:
 * - Deliberately uses standard MediaRecorder.AudioSource.MIC WITHOUT setPreferredDevice()
 *   so users observe the TRUE system-level routing decided by AudioPolicyManager.
 * - Reports exact routed AudioDeviceInfo + live dBFS level + 3-second record & playback.
 */
class MicTester {

    interface Listener {
        fun onLevelUpdate(progress: Int, dbFs: Double, routedDevice: AudioDeviceInfo?)
        fun onMonitorStateChanged(running: Boolean)
        fun onRecordPlaybackState(statusText: String, busy: Boolean)
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val monitoring = AtomicBoolean(false)
    private val recordingClip = AtomicBoolean(false)

    val isMonitoring: Boolean get() = monitoring.get()
    val isRecordingClip: Boolean get() = recordingClip.get()

    @SuppressLint("MissingPermission")
    fun startMonitor(context: Context, listener: Listener) {
        if (recordingClip.get()) return
        if (!monitoring.compareAndSet(false, true)) return

        mainHandler.post { listener.onMonitorStateChanged(true) }

        thread(name = "MicTester-Monitor", isDaemon = true) {
            var recorder: AudioRecord? = null
            try {
                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException(context.getString(R.string.audio_recorder_init_failed))
                }

                val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
                    val routed = routing.routedDevice
                    mainHandler.post {
                        if (monitoring.get()) {
                            listener.onLevelUpdate(0, -60.0, routed)
                        }
                    }
                }
                recorder.addOnRoutingChangedListener(routingListener, mainHandler)
                recorder.startRecording()

                val buffer = ShortArray(minBuf / 2)
                var lastUpdateMs = 0L

                while (monitoring.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = buffer[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read)
                    val db = if (rms > 1.0) 20.0 * log10(rms / 32768.0) else -60.0
                    val clampedDb = db.coerceIn(-60.0, 0.0)
                    val progress = (((clampedDb + 60.0) / 60.0) * 100.0).toInt().coerceIn(0, 100)

                    val now = System.currentTimeMillis()
                    if (now - lastUpdateMs >= 70L) {
                        lastUpdateMs = now
                        val routed = runCatching { recorder.routedDevice }.getOrNull()
                        mainHandler.post {
                            if (monitoring.get()) {
                                listener.onLevelUpdate(progress, clampedDb, routed)
                            }
                        }
                    }
                }

                runCatching { recorder.removeOnRoutingChangedListener(routingListener) }
            } catch (t: Throwable) {
                val message = context.getString(
                    R.string.monitor_mic_error,
                    t.message ?: t.javaClass.simpleName
                )
                mainHandler.post { listener.onError(message) }
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                monitoring.set(false)
                mainHandler.post { listener.onMonitorStateChanged(false) }
            }
        }
    }

    fun stopMonitor() {
        monitoring.set(false)
    }

    @SuppressLint("MissingPermission")
    fun recordAndPlayback3s(context: Context, listener: Listener) {
        if (monitoring.get()) {
            stopMonitor()
        }
        if (!recordingClip.compareAndSet(false, true)) return

        mainHandler.post {
            listener.onRecordPlaybackState(context.getString(R.string.monitor_recording), true)
        }

        thread(name = "MicTester-Clip", isDaemon = true) {
            var recorder: AudioRecord? = null
            var track: AudioTrack? = null
            try {
                val sampleRate = 16000
                val minInBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minInBuf * 2
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException(context.getString(R.string.audio_recorder_init_failed))
                }

                val targetBytes = sampleRate * 2 * 3 // 3 seconds, 16-bit mono
                val pcmOut = ByteArrayOutputStream(targetBytes)
                val chunk = ByteArray(minInBuf)
                var capturedRouted: AudioDeviceInfo? = null

                recorder.startRecording()
                val startMs = System.currentTimeMillis()
                while (pcmOut.size() < targetBytes && (System.currentTimeMillis() - startMs) < 3500L) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        pcmOut.write(chunk, 0, read)
                        if (capturedRouted == null) {
                            capturedRouted = runCatching { recorder.routedDevice }.getOrNull()
                        }
                        val db = computeDb(chunk, read)
                        val prog = (((db + 60.0) / 60.0) * 100.0).toInt().coerceIn(0, 100)
                        val routedSnapshot = capturedRouted
                        mainHandler.post { listener.onLevelUpdate(prog, db, routedSnapshot) }
                    }
                }
                recorder.stop()
                recorder.release()
                recorder = null

                val audioBytes = pcmOut.toByteArray()
                val routedLabel = AudioDeviceFormatter.describeDevice(context, capturedRouted)
                mainHandler.post {
                    listener.onRecordPlaybackState(
                        context.getString(R.string.monitor_playing_recording, routedLabel),
                        true
                    )
                }

                val minOutBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minOutBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track.play()
                var offset = 0
                while (offset < audioBytes.size) {
                    val toWrite = (audioBytes.size - offset).coerceAtMost(minOutBuf)
                    val written = track.write(audioBytes, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }
                track.stop()
                track.release()
                track = null

                mainHandler.post {
                    listener.onRecordPlaybackState(context.getString(R.string.monitor_record_playback), false)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    listener.onError(
                        context.getString(R.string.monitor_record_error, t.message ?: t.javaClass.simpleName)
                    )
                    listener.onRecordPlaybackState(context.getString(R.string.monitor_record_playback), false)
                }
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                runCatching { track?.stop() }
                runCatching { track?.release() }
                recordingClip.set(false)
            }
        }
    }

    private fun computeDb(pcm16Le: ByteArray, len: Int): Double {
        val samples = len / 2
        if (samples <= 0) return -60.0
        var sumSq = 0.0
        var i = 0
        while (i + 1 < len) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / samples)
        return (if (rms > 1.0) 20.0 * log10(rms / 32768.0) else -60.0).coerceIn(-60.0, 0.0)
    }
}

object AudioDeviceFormatter {
    fun describeDevice(context: Context, dev: AudioDeviceInfo?): String {
        if (dev == null) return context.getString(R.string.device_unknown)
        val typeName = when (dev.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> context.getString(R.string.device_builtin_mic)
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> context.getString(R.string.device_earpiece)
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> context.getString(R.string.device_speaker)
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> context.getString(R.string.device_wired_headset)
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> context.getString(R.string.device_wired_headphones)
            AudioDeviceInfo.TYPE_USB_HEADSET -> context.getString(R.string.device_usb_headset)
            AudioDeviceInfo.TYPE_USB_DEVICE -> context.getString(R.string.device_usb_audio)
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> context.getString(R.string.device_usb_accessory)
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> context.getString(R.string.device_bt_sco)
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> context.getString(R.string.device_bt_a2dp)
            AudioDeviceInfo.TYPE_HEARING_AID -> context.getString(R.string.device_hearing_aid)
            26 -> context.getString(R.string.device_ble_headset)
            27 -> context.getString(R.string.device_ble_speaker)
            30 -> context.getString(R.string.device_ble_broadcast)
            AudioDeviceInfo.TYPE_TELEPHONY -> context.getString(R.string.device_telephony)
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> context.getString(R.string.device_remote_submix)
            else -> context.getString(R.string.device_other_type, dev.type)
        }
        val product = dev.productName?.toString()?.trim().orEmpty()
        val addr = dev.address?.trim().orEmpty()
        val extra = buildList {
            if (product.isNotEmpty() && !product.equals(android.os.Build.MODEL, ignoreCase = true)) {
                add(product)
            }
            if (addr.isNotEmpty()) {
                add(addr)
            }
        }.joinToString(", ")
        return if (extra.isNotEmpty()) "$typeName [$extra]" else typeName
    }
}
