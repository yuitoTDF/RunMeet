package dev.runmeet

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Short notification tones for participants joining or leaving. */
internal object MeetingChime {
    private const val RATE = 44100
    private val joinPcm by lazy { render(listOf(659.25 to 0.0, 880.0 to 0.13), 0.38) }
    private val leavePcm by lazy { render(listOf(659.25 to 0.0, 493.88 to 0.13), 0.30) }

    fun join() = play(joinPcm)
    fun leave() = play(leavePcm)

    private fun render(notes: List<Pair<Double, Double>>, totalSec: Double): ShortArray {
        val n = (RATE * totalSec).toInt()
        return ShortArray(n) { i ->
            val t = i.toDouble() / RATE
            var v = 0.0
            for ((freq, start) in notes) {
                val nt = t - start
                if (nt < 0) continue
                val env = minOf(1.0, nt / 0.008) * exp(-nt * 13.0)
                v += (0.75 * sin(2 * PI * freq * nt) + 0.25 * sin(4 * PI * freq * nt)) * env
            }
            (v * 9000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun play(pcm: ShortArray) {
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.setNotificationMarkerPosition(pcm.size)
            track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(t: AudioTrack) { runCatching { t.release() } }
                override fun onPeriodicNotification(t: AudioTrack) {}
            })
            track.play()
        }
    }
}
