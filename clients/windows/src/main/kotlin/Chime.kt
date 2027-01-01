package dev.runmeet

import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioPlayer
import dev.onvoid.webrtc.media.audio.AudioSource
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Short notification tones for participants joining or leaving, played on the selected speaker. */
internal object MeetingChime {
    private val playing = AtomicBoolean(false)

    // Each note: frequency (Hz) and start offset (seconds); all notes last ~0.16 s with exponential decay.
    private val joinNotes = listOf(659.25 to 0.0, 880.0 to 0.13)   // E5 -> A5 (rising, friendly)
    private val leaveNotes = listOf(659.25 to 0.0, 493.88 to 0.13) // E5 -> B4 (falling, softer)

    fun join(device: AudioDevice?) = play(device, joinNotes, 0.38)
    fun leave(device: AudioDevice?) = play(device, leaveNotes, 0.30)

    private fun play(device: AudioDevice?, notes: List<Pair<Double, Double>>, totalSec: Double) {
        if (!playing.compareAndSet(false, true)) return
        Thread({
            var player: AudioPlayer? = null
            try {
                val target = device ?: MediaDevices.getDefaultAudioRenderDevice() ?: return@Thread
                var pos = 0L
                player = AudioPlayer().apply {
                    setAudioDevice(target)
                    setAudioSource(object : AudioSource {
                        override fun onPlaybackData(
                            audioSamples: ByteArray, nSamples: Int, nBytesPerSample: Int,
                            nChannels: Int, samplesPerSec: Int
                        ): Int {
                            val rate = samplesPerSec.coerceAtLeast(8000)
                            val maxBytes = minOf(audioSamples.size, nSamples * nBytesPerSample)
                            var offset = 0
                            for (i in 0 until nSamples) {
                                val t = pos.toDouble() / rate
                                var v = 0.0
                                if (t < totalSec) {
                                    for ((freq, start) in notes) {
                                        val nt = t - start
                                        if (nt < 0) continue
                                        val env = minOf(1.0, nt / 0.008) * exp(-nt * 13.0)
                                        v += (0.75 * sin(2 * PI * freq * nt) + 0.25 * sin(4 * PI * freq * nt)) * env
                                    }
                                }
                                val sample = (v * 7500.0).toInt().coerceIn(-32767, 32767)
                                pos++
                                for (ch in 0 until nChannels) {
                                    if (offset + 1 < maxBytes) {
                                        audioSamples[offset] = (sample and 0xFF).toByte()
                                        audioSamples[offset + 1] = ((sample shr 8) and 0xFF).toByte()
                                        offset += 2
                                    }
                                }
                            }
                            return nSamples
                        }
                    })
                    start()
                }
                Thread.sleep((totalSec * 1000).toLong() + 180)
            } catch (_: Throwable) {
            } finally {
                player?.let { runCatching { it.stop() } }
                playing.set(false)
            }
        }, "runmeet-chime").apply { isDaemon = true }.start()
    }
}
