package dev.runmeet

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import org.webrtc.*
import java.util.concurrent.CountDownLatch

@Composable
internal fun SharedScreen(track: VideoTrack, egl: EglBase.Context, canCrop: Boolean, send: (JSONObject) -> Unit) {
    val context = LocalContext.current
    key(track) {
        val zoom = remember { ShareZoom() }
        val view = remember { VideoTexture(context, egl, zoom) }
        var preview by remember { mutableStateOf<ImageBitmap?>(null) }
        if (canCrop) zoom.Sync(send) { preview = view.bitmap?.asImageBitmap() }
        Box(Modifier.aspectRatio(zoom.aspect).shareGestures(zoom)) {
            if (zoom.received.scale > 1f) preview?.let {
                Image(it, null, Modifier.fillMaxSize().shareLayer(zoom, preview = true), contentScale = ContentScale.FillBounds)
            }
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize().shareLayer(zoom))
        }
        BindVideo(track, view)
    }
}

@Composable internal fun CameraPicture(track: VideoTrack, egl: EglBase.Context, mirror: Boolean) {
    val context = LocalContext.current
    key(track) {
        val view = remember { VideoTexture(context, egl, mirror = mirror) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AndroidView(factory = { view }, modifier = Modifier.aspectRatio(view.aspect))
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
