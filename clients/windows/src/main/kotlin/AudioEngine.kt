package dev.runmeet

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.*

internal fun pcmRmsLevel(pcm16: ByteArray, length: Int = pcm16.size): Float {
    val samples = length / 2
    if (samples <= 0) return 0f
    var sumSq = 0.0
    var i = 0
    while (i + 1 < length) {
        val s = ((pcm16[i + 1].toInt() shl 8) or (pcm16[i].toInt() and 0xFF)).toShort().toDouble()
        sumSq += s * s
        i += 2
    }
    val rms = sqrt(sumSq / samples) / 32768.0
    // Perceptual boost so normal speech / playback fills the meter naturally
    return (rms.pow(0.55) * 1.45).toFloat().coerceIn(0f, 1f)
}

internal fun softClip16(sample: Int): Short {
    val limit = 28000
    val out = when {
        sample > limit -> limit + ((sample - limit) * 4767) / (4767 + (sample - limit))
        sample < -limit -> -limit - ((-sample - limit) * 4767) / (4767 + (-sample - limit))
        else -> sample
    }
    return out.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
}

/**
 * Real-time 48 kHz stereo PCM audio mixer combining Windows WASAPI loopback audio
 * with processed microphone audio (AEC + NS + HPF + AGC) into a single WebRTC CustomAudioSource.
 */
internal class SystemAudioMixer(
    factory: PeerConnectionFactory,
    private val onLevels: (systemLevel: Float, micLevel: Float) -> Unit,
    private val onError: (String) -> Unit
) {
    private val customSource = CustomAudioSource()
    val track: AudioTrack = factory.createAudioTrack("system-mix", customSource).apply { setEnabled(false) }

    private val sysQueue = ArrayBlockingQueue<ByteArray>(8)
    private val micQueue = ArrayBlockingQueue<ByteArray>(8)
    private val running = AtomicBoolean(false)

    @Volatile private var loopback: WasapiLoopback? = null
    @Volatile private var micRecorder: AudioRecorder? = null
    @Volatile private var mixerThread: Thread? = null
    @Volatile private var micEnabled = false
    @Volatile private var micDevice: AudioDevice? = null
    @Volatile var systemVolume: Float = 0.85f
    @Volatile var usingProcessLoopback: Boolean = false
        private set

    // WebRTC AudioProcessing for mic when mixing with system audio
    private val apmLock = Any()
    private var apm: AudioProcessing? = null
    private var micConverter: AudioConverter? = null
    private var micConvRate = 0
    private var micConvChannels = 0
    private val monoCfg = AudioProcessingStreamConfig(WasapiLoopback.SAMPLE_RATE, 1)
    private val monoIn = ByteArray(WasapiLoopback.FRAMES_PER_10MS * 2)
    private val monoOut = ByteArray(WasapiLoopback.FRAMES_PER_10MS * 2)
    private val revMono = ByteArray(WasapiLoopback.FRAMES_PER_10MS * 2)
    private val revOut = ByteArray(WasapiLoopback.FRAMES_PER_10MS * 2)

    val active: Boolean get() = running.get()

    @Synchronized
    fun start(mode: SystemAudioMode, windowId: Long?, micOn: Boolean, selectedMic: AudioDevice?) {
        stop()
        if (mode == SystemAudioMode.OFF) return

        val selfPid = currentProcessId()
        val (targetPid, includeTree) = if (mode == SystemAudioMode.WINDOW && windowId != null) {
            val winPid = windowProcessId(windowId)
            if (winPid != null && winPid != selfPid) winPid to true else selfPid to false
        } else {
            selfPid to false
        }

        sysQueue.clear()
        micQueue.clear()
        micEnabled = micOn
        micDevice = selectedMic

        val cap = WasapiLoopback(
            targetPid = targetPid,
            includeTargetTree = includeTree,
            onFrame = { frame ->
                if (!sysQueue.offer(frame)) {
                    sysQueue.poll()
                    sysQueue.offer(frame)
                }
            },
            onError = { msg -> onError(msg) }
        )
        cap.start()
        loopback = cap
        usingProcessLoopback = cap.usingProcessLoopback

        running.set(true)
        track.setEnabled(true)

        if (micOn) startMicCapture()

        val worker = Thread({ runMixLoop() }, "runmeet-audio-mixer").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 1
        }
        mixerThread = worker
        worker.start()
    }

    @Synchronized
    fun setMicState(enabled: Boolean, device: AudioDevice?) {
        val deviceChanged = device?.descriptor != micDevice?.descriptor
        micEnabled = enabled
        micDevice = device
        if (!running.get()) return
        if (enabled) {
            if (micRecorder == null || deviceChanged) {
                stopMicCapture()
                startMicCapture()
            }
        } else {
            stopMicCapture()
            micQueue.clear()
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        track.setEnabled(false)
        stopMicCapture()
        loopback?.stop()
        loopback = null
        usingProcessLoopback = false
        val t = mixerThread
        mixerThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1000) }
        }
        sysQueue.clear()
        micQueue.clear()
        onLevels(0f, 0f)
    }

    @Synchronized
    fun dispose() {
        stop()
        runCatching { track.dispose() }
        runCatching { customSource.dispose() }
    }

    private fun startMicCapture() {
        val device = micDevice ?: runCatching { MediaDevices.getDefaultAudioCaptureDevice() }.getOrNull() ?: return
        synchronized(apmLock) {
            apm?.let { runCatching { it.dispose() } }
            apm = AudioProcessing().apply {
                val cfg = AudioProcessingConfig()
                cfg.highPassFilter.enabled = true
                cfg.noiseSuppression.enabled = true
                cfg.noiseSuppression.level = AudioProcessingConfig.NoiseSuppression.Level.HIGH
                cfg.gainControl.enabled = true
                cfg.echoCanceller.enabled = true
                applyConfig(cfg)
            }
        }
        val rec = AudioRecorder().apply {
            setAudioDevice(device)
            setAudioSink { data, nSamples, nBytesPerSample, nChannels, samplesPerSec, _, _ ->
                if (!running.get() || !micEnabled) return@setAudioSink
                processMicFrame(data, nSamples, nBytesPerSample, nChannels, samplesPerSec)
            }
        }
        runCatching {
            rec.start()
            micRecorder = rec
        }.onFailure {
            synchronized(apmLock) {
                apm?.let { a -> runCatching { a.dispose() } }
                apm = null
            }
        }
    }

    private fun stopMicCapture() {
        micRecorder?.let { runCatching { it.stop() } }
        micRecorder = null
        synchronized(apmLock) {
            micConverter?.let { runCatching { it.dispose() } }
            micConverter = null
            micConvRate = 0
            micConvChannels = 0
            apm?.let { runCatching { it.dispose() } }
            apm = null
        }
    }

    private fun processMicFrame(data: ByteArray, nSamples: Int, nBytesPerSample: Int, nChannels: Int, samplesPerSec: Int) {
        if (nSamples <= 0 || nChannels <= 0 || samplesPerSec <= 0) return
        val expectedBytes = nSamples * nBytesPerSample
        if (data.size < expectedBytes) return

        synchronized(apmLock) {
            val proc = apm ?: return
            val monoFrame = if (samplesPerSec == WasapiLoopback.SAMPLE_RATE && nChannels == 1 && expectedBytes >= monoIn.size) {
                System.arraycopy(data, 0, monoIn, 0, monoIn.size)
                monoIn
            } else {
                if (micConverter == null || micConvRate != samplesPerSec || micConvChannels != nChannels) {
                    micConverter?.let { runCatching { it.dispose() } }
                    micConverter = AudioConverter(samplesPerSec, nChannels, WasapiLoopback.SAMPLE_RATE, 1)
                    micConvRate = samplesPerSec
                    micConvChannels = nChannels
                }
                val conv = micConverter ?: return
                runCatching { conv.convert(data, monoIn) }.onFailure { return }
                monoIn
            }

            runCatching { proc.processStream(monoFrame, monoCfg, monoCfg, monoOut) }
                .onFailure { System.arraycopy(monoFrame, 0, monoOut, 0, monoOut.size) }

            // Expand mono 48kHz to stereo 48kHz (1920 bytes)
            val stereo = ByteArray(WasapiLoopback.CHUNK_BYTES)
            var s = 0
            var d = 0
            while (s + 1 < monoOut.size && d + 3 < stereo.size) {
                val lo = monoOut[s]
                val hi = monoOut[s + 1]
                stereo[d] = lo
                stereo[d + 1] = hi
                stereo[d + 2] = lo
                stereo[d + 3] = hi
                s += 2
                d += 4
            }
            if (!micQueue.offer(stereo)) {
                micQueue.poll()
                micQueue.offer(stereo)
            }
        }
    }

    private fun feedReverseAec(stereoPcm: ByteArray) {
        synchronized(apmLock) {
            val proc = apm ?: return
            var s = 0
            var d = 0
            while (s + 3 < stereoPcm.size && d + 1 < revMono.size) {
                val l = ((stereoPcm[s + 1].toInt() shl 8) or (stereoPcm[s].toInt() and 0xFF)).toShort().toInt()
                val r = ((stereoPcm[s + 3].toInt() shl 8) or (stereoPcm[s + 2].toInt() and 0xFF)).toShort().toInt()
                val m = (l + r) shr 1
                revMono[d] = (m and 0xFF).toByte()
                revMono[d + 1] = ((m shr 8) and 0xFF).toByte()
                s += 4
                d += 2
            }
            runCatching { proc.processReverseStream(revMono, monoCfg, monoCfg, revOut) }
        }
    }

    private fun runMixLoop() {
        val mixed = ByteArray(WasapiLoopback.CHUNK_BYTES)
        val periodNs = 10_000_000L // 10 ms
        var nextTick = System.nanoTime()
        var smoothSys = 0f
        var smoothMic = 0f
        var meterTick = 0

        while (running.get()) {
            val sys = sysQueue.poll()
            val mic = if (micEnabled) micQueue.poll() else null
            val vol = systemVolume.coerceIn(0f, 1f)

            if (sys != null && micEnabled) feedReverseAec(sys)

            val sysRaw = if (sys != null) pcmRmsLevel(sys) * vol else 0f
            val micRaw = if (mic != null) pcmRmsLevel(mic) else 0f
            smoothSys = maxOf(sysRaw, smoothSys * 0.82f)
            smoothMic = maxOf(micRaw, smoothMic * 0.82f)

            if (++meterTick >= 4) { // ~25 Hz UI level updates
                meterTick = 0
                onLevels(smoothSys, smoothMic)
            }

            if (sys == null && mic == null) {
                java.util.Arrays.fill(mixed, 0.toByte())
            } else {
                var i = 0
                while (i + 1 < mixed.size) {
                    val sSample = if (sys != null) {
                        ((((sys[i + 1].toInt() shl 8) or (sys[i].toInt() and 0xFF)).toShort().toInt()) * vol).roundToInt()
                    } else 0
                    val mSample = if (mic != null) {
                        ((mic[i + 1].toInt() shl 8) or (mic[i].toInt() and 0xFF)).toShort().toInt()
                    } else 0
                    val out = softClip16(sSample + mSample).toInt()
                    mixed[i] = (out and 0xFF).toByte()
                    mixed[i + 1] = ((out shr 8) and 0xFF).toByte()
                    i += 2
                }
            }

            runCatching {
                customSource.pushAudio(
                    mixed,
                    WasapiLoopback.BITS_PER_SAMPLE,
                    WasapiLoopback.SAMPLE_RATE,
                    WasapiLoopback.CHANNELS,
                    WasapiLoopback.FRAMES_PER_10MS
                )
            }

            nextTick += periodNs
            val now = System.nanoTime()
            val sleepNs = nextTick - now
            when {
                sleepNs > 0 -> LockSupport.parkNanos(sleepNs)
                sleepNs < -40_000_000L -> nextTick = now // Resync after stall
            }
        }
    }
}

/**
 * Lightweight microphone level monitor for the Lobby and Audio Settings dialog when no call is active.
 */
internal class MicLevelPreview(private val onLevel: (Float) -> Unit) {
    private var recorder: AudioRecorder? = null
    private var smooth = 0f
    private var ticks = 0

    @Synchronized
    fun start(device: AudioDevice?) {
        stop()
        val dev = device ?: runCatching { MediaDevices.getDefaultAudioCaptureDevice() }.getOrNull() ?: return
        val rec = AudioRecorder().apply {
            setAudioDevice(dev)
            setAudioSink { data, nSamples, nBytesPerSample, _, _, _, _ ->
                val len = minOf(data.size, nSamples * nBytesPerSample)
                val raw = pcmRmsLevel(data, len)
                smooth = maxOf(raw, smooth * 0.78f)
                if (++ticks >= 4) {
                    ticks = 0
                    onLevel(smooth)
                }
            }
        }
        runCatching {
            rec.start()
            recorder = rec
        }
    }

    @Synchronized
    fun stop() {
        recorder?.let { runCatching { it.stop() } }
        recorder = null
        smooth = 0f
        onLevel(0f)
    }
}

/**
 * Plays a gentle two-note chime through WebRTC's AudioPlayer on the selected output device.
 */
internal object SpeakerTester {
    private val playing = AtomicBoolean(false)

    fun play(device: AudioDevice?, onError: (String) -> Unit = {}) {
        if (!playing.compareAndSet(false, true)) return
        Thread({
            var player: AudioPlayer? = null
            try {
                val target = device ?: MediaDevices.getDefaultAudioRenderDevice() ?: error("未找到扬声器设备")
                val sampleRate = 48000
                val totalSamples = (sampleRate * 0.48).toInt()
                var pos = 0

                player = AudioPlayer().apply {
                    setAudioDevice(target)
                    setAudioSource(object : AudioSource {
                        override fun onPlaybackData(
                            audioSamples: ByteArray,
                            nSamples: Int,
                            nBytesPerSample: Int,
                            nChannels: Int,
                            samplesPerSec: Int
                        ): Int {
                            val freqScale = sampleRate.toDouble() / samplesPerSec.coerceAtLeast(8000)
                            val maxBytes = minOf(audioSamples.size, nSamples * nBytesPerSample)
                            var offset = 0
                            for (i in 0 until nSamples) {
                                val t = (pos * freqScale) / sampleRate
                                val sample = if (pos * freqScale < totalSamples) {
                                    val freq = if (t < 0.20) 523.25 else 659.25 // C5 -> E5
                                    val noteT = if (t < 0.20) t else t - 0.20
                                    val env = minOf(1.0, noteT / 0.015) * exp(-noteT * 7.5)
                                    val wave = 0.72 * sin(2.0 * PI * freq * noteT) + 0.28 * sin(4.0 * PI * freq * noteT)
                                    (wave * env * 12000.0).toInt().coerceIn(-32767, 32767)
                                } else 0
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
                Thread.sleep(560)
            } catch (t: Throwable) {
                onError(t.message ?: "无法播放测试音")
            } finally {
                player?.let { runCatching { it.stop() } }
                playing.set(false)
            }
        }, "runmeet-speaker-test").apply { isDaemon = true }.start()
    }
}
