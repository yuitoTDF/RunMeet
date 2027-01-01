package dev.runmeet

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import org.webrtc.*
import java.util.concurrent.CountDownLatch

@Composable
internal fun SharedScreen(
    track: VideoTrack,
    egl: EglBase.Context,
    canCrop: Boolean,
    send: (JSONObject) -> Unit,
    controlling: Boolean = false,
    onControlInput: ((JSONObject) -> Unit)? = null
) {
    val context = LocalContext.current
    key(track) {
        val zoom = remember { ShareZoom() }
        val view = remember { VideoTexture(context, egl, zoom) }
        var preview by remember { mutableStateOf<ImageBitmap?>(null) }
        if (canCrop) zoom.Sync(send) {
            // Readback is optional: a lost surface must not cancel the source ROI request.
            preview = runCatching {
                val scale = minOf(1f, 960f / maxOf(view.width, view.height, 1))
                view.getBitmap((view.width * scale).toInt(), (view.height * scale).toInt())?.asImageBitmap()
            }.getOrNull()
        }
        val gestureMod = if (controlling && onControlInput != null) {
            Modifier.pointerInput(zoom, controlling) {
                detectTapGestures(
                    onTap = { pos ->
                        if (size.width > 0 && size.height > 0) {
                            val v = zoom.target
                            val nx = (v.left + (pos.x / size.width) / v.scale).coerceIn(0f, 1f).toDouble()
                            val ny = (v.top + (pos.y / size.height) / v.scale).coerceIn(0f, 1f).toDouble()
                            onControlInput(JSONObject().put("ctrl", "down").put("btn", 1).put("x", nx).put("y", ny))
                            onControlInput(JSONObject().put("ctrl", "up").put("btn", 1).put("x", nx).put("y", ny))
                        }
                    },
                    onLongPress = { pos ->
                        if (size.width > 0 && size.height > 0) {
                            val v = zoom.target
                            val nx = (v.left + (pos.x / size.width) / v.scale).coerceIn(0f, 1f).toDouble()
                            val ny = (v.top + (pos.y / size.height) / v.scale).coerceIn(0f, 1f).toDouble()
                            onControlInput(JSONObject().put("ctrl", "down").put("btn", 2).put("x", nx).put("y", ny))
                            onControlInput(JSONObject().put("ctrl", "up").put("btn", 2).put("x", nx).put("y", ny))
                        }
                    }
                )
            }.pointerInput(zoom, controlling) {
                var lastMoveNs = 0L
                detectDragGestures { change, _ ->
                    change.consume()
                    val now = System.nanoTime()
                    if (now - lastMoveNs >= 32_000_000L && size.width > 0 && size.height > 0) {
                        lastMoveNs = now
                        val v = zoom.target
                        val nx = (v.left + (change.position.x / size.width) / v.scale).coerceIn(0f, 1f).toDouble()
                        val ny = (v.top + (change.position.y / size.height) / v.scale).coerceIn(0f, 1f).toDouble()
                        onControlInput(JSONObject().put("ctrl", "move").put("x", nx).put("y", ny))
                    }
                }
            }
        } else {
            Modifier.shareGestures(zoom)
        }
        Box(Modifier.aspectRatio(zoom.aspect).clipToBounds().then(gestureMod)) {
            if (zoom.received.scale > 1f) preview?.let {
                Image(it, null, Modifier.fillMaxSize().shareLayer(zoom, preview = true), contentScale = ContentScale.FillBounds)
            }
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize().shareLayer(zoom))
            InkOverlay(zoom = zoom)
        }
        BindVideo(track, view)
    }
}

@Composable internal fun CameraPicture(track: VideoTrack, egl: EglBase.Context, mirror: Boolean) {
    val context = LocalContext.current
    key(track) {
        val view = remember { VideoTexture(context, egl, mirror = mirror) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(view.aspect).clipToBounds()) {
                AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                InkOverlay(mirror = mirror)
            }
        }
        BindVideo(track, view)
    }
}

@Composable private fun BindVideo(track: VideoTrack, view: VideoTexture) {
    DisposableEffect(view) {
        track.addSink(view)
        onDispose {
            runCatching { track.removeSink(view) }
            view.release()
        }
    }
}

// Unlike a SurfaceView, the texture participates in Compose's clipping and transforms.
private class VideoTexture(context: Context, egl: EglBase.Context, val zoom: ShareZoom? = null, mirror: Boolean = false) :
    TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val renderer = EglRenderer("RunMeet video")
    var aspect by mutableFloatStateOf(16f / 9f)
    @Volatile private var frameSize = 0L

    init {
        renderer.init(egl, EglBase.CONFIG_PLAIN, GlRectDrawer())
        renderer.setMirror(mirror)
        surfaceTextureListener = this
    }

    override fun onFrame(frame: VideoFrame) {
        frameSize = (frame.rotatedWidth.toLong() shl 32) or frame.rotatedHeight.toLong()
        renderer.onFrame(frame)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        renderer.createEglSurface(surface)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        val released = CountDownLatch(1)
        renderer.releaseEglSurface { released.countDown() }
        released.await()
        return true
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // Don't remove the local magnification before EGL displays the crop.
        val size = frameSize
        if (size == 0L) return
        val width = (size shr 32).toInt()
        if (zoom != null) zoom.frame(width, size.toInt()) else aspect = width.toFloat() / size.toInt()
    }

    fun release() {
        surfaceTextureListener = null
        renderer.release()
    }
}
