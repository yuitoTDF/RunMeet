package dev.runmeet

import androidx.compose.runtime.*
import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.video.*
import dev.onvoid.webrtc.media.video.desktop.*
import org.json.JSONArray
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

enum class Quality(val label: String, val fps: Int, val bps: Int) {
    DOCUMENT("文字清晰", 12, 4000000), MOTION("动态流畅", 30, 6000000), LOW("节省流量", 8, 1000000)
}

class Screen(private val factory: PeerConnectionFactory) {
    private val source = VideoDesktopSource()
    private val raw = factory.createVideoTrack("desktop", source)
    internal val previewTrack get() = raw
    private val viewers = ConcurrentHashMap<String, Output>()
    var active by mutableStateOf(false)
        private set
    var profile by mutableStateOf(
        runCatching { Quality.valueOf(prefs.get("share_quality", Quality.DOCUMENT.name)) }.getOrDefault(Quality.DOCUMENT)
    )
        private set
    var sourceId by mutableLongStateOf(0L)
        private set
    var sourceIsWindow by mutableStateOf(false)
        private set
    var sourceIndex by mutableIntStateOf(0)
        private set
    var sourceLabel by mutableStateOf("")
        private set
    private var previous = emptyList<ByteBuffer>()
    private var size = 0L

    fun sources(window: Boolean): List<DesktopSource> {
        val picker: DesktopCapturer = if (window) WindowCapturer() else ScreenCapturer()
        return try { picker.desktopSources } finally { picker.dispose() }
    }

    @Synchronized
    fun quality(q: Quality) {
        profile = q
        prefs.put("share_quality", q.name)
        source.setFrameRate(q.fps)
    }

    @Synchronized
    fun start(id: Long, window: Boolean, label: String = "", index: Int = 0) {
        // Never reconfigure the native capturer while the previous source is running.
        if (active) stop()
        source.setSourceId(id, window)
        source.setMaxFrameSize(3840, 2160)
        source.setFrameRate(profile.fps)
        raw.addSink(sink)
        try {
            source.start()
            sourceId = id
            sourceIsWindow = window
            sourceIndex = index
            sourceLabel = label
            active = true
        } catch (e: Throwable) {
            // JNI can throw Error, not just Exception, after registering the sink.
            runCatching { detach() }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    @Synchronized
    fun stop() {
        if (!active) return
        detach()
    }

    private fun detach() {
        // Remove the sink even if stopping fails. Removal drains callbacks before
        // we reset the frame cache; the capture thread must not take Screen's lock.
        try { source.stop() } finally {
            raw.removeSink(sink)
            resetCapture()
        }
    }

    private fun resetCapture() {
        previous = emptyList()
        size = 0L
        sourceId = 0L
        sourceIsWindow = false
        sourceIndex = 0
        sourceLabel = ""
        active = false
        viewers.values.forEach { it.select(null) }
    }

    // Only remove() may dispose a viewer, after its sender has detached the track.
    fun add(id: String) = viewers.computeIfAbsent(id) { Output(factory, it) }
    fun remove(id: String) { viewers.remove(id)?.close() }

    // Compare all three planes once per capture, regardless of the viewer count.
    private fun changed(buf: I420Buffer): Boolean {
        val planes = listOf(buf.dataY, buf.dataU, buf.dataV).map { it.duplicate() }
        val geometry = (buf.width.toLong() shl 32) + buf.height
        if (size == geometry && planes == previous) return false
        if (previous.size != 3 || planes.indices.any { planes[it].remaining() != previous[it].remaining() }) {
            previous = planes.map { ByteBuffer.allocateDirect(it.remaining()) }
        }
        planes.forEachIndexed { i, src -> previous[i].clear().put(src).flip() }
        size = geometry
        return true
    }

    private val sink = VideoTrackSink { frame ->
        try {
            if (viewers.isEmpty()) return@VideoTrackSink
            val buf = frame.buffer.toI420()
            val dirty = changed(buf)
            val now = System.nanoTime()
            viewers.values.forEach { it.push(buf, dirty, now) }
        } finally { frame.release() }
    }
}

internal fun cropFrame(buf: I420Buffer, region: List<Double>): NativeI420Buffer? {
    val (x, y, w, h) = region
    fun even(n: Double) = n.toInt() and -2
    val width = even(w * buf.width)
    val height = even(h * buf.height)
    if (width == 0 || height == 0) return null
    // WebRTC Java 0.14 returns a handle-less ByteBuffer view for an unscaled crop.
    val view = buf.cropAndScale(even(x * buf.width), even(y * buf.height), width, height, width, height)
    return (view as NativeI420Buffer).copy()
}

// Independent source per receiver keeps zoom private and avoids scaling an already encoded image.
class Output(factory: PeerConnectionFactory, id: String) {
    private val source = CustomVideoSource()
    val track = factory.createVideoTrack("screen-$id", source)
    private var crop: List<Double>? = null
    private var closed = false
    private var last: Long? = null

    @Synchronized fun select(rect: JSONArray?) {
        if (rect != null && rect.length() != 4) return
        val region = rect?.let { List(4) { i -> it.optDouble(i) } }
        if (region != null) {
            val (x, y, w, h) = region
            if (region.any { it !in 0.0..1.0 } || w < .05 || h < .05 || x+w > 1.000001 || y+h > 1.000001) return
        }
        crop = region; last = null
    }
    @Synchronized fun push(buf: I420Buffer, dirty: Boolean, now: Long) {
        if (closed || (!dirty && last?.let { now-it < 2_000_000_000L } == true)) return
        val view = crop?.let { cropFrame(buf, it) ?: return }
        try { source.pushFrame(VideoFrame(view ?: buf, now)); last = now } finally { view?.release() }
    }
    @Synchronized fun close() {
        if (closed) return
        closed = true
        try { track.dispose() } finally { source.dispose() }
    }
}
