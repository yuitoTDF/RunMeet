package dev.runmeet

import androidx.compose.foundation.gestures.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.pow

// Coordinates always refer to the original desktop, never to a previous crop.
data class Viewport(val left: Float = 0f, val top: Float = 0f, val scale: Float = 1f) {
    fun move(x: Float, y: Float, dx: Float, dy: Float, factor: Float): Viewport {
        val next = (scale * factor).coerceIn(1f, 8f)
        if (next == 1f) return Viewport()
        val limit = 1f - 1f / next
        fun origin(start: Float, focus: Float, pan: Float) =
            (start + focus / scale - (focus + pan) / next).coerceIn(0f, limit)
        return Viewport(origin(left, x, dx), origin(top, y, dy), next)
    }

    fun request(): JSONObject {
        val side = 1.0 / scale
        return JSONObject().put("roi", if (scale == 1f) JSONObject.NULL else
            JSONArray(listOf(left.toDouble(), top.toDouble(), side, side)))
    }
}

class ShareZoom {
    var target by mutableStateOf(Viewport())
    var received by mutableStateOf(Viewport())
        private set
    private var pending by mutableStateOf<Viewport?>(null)
    private var previousSize by mutableLongStateOf(0L)
    private var requestedAt = 0L
    var aspect by mutableFloatStateOf(16f / 9f)
        private set

    // The data channel and video decoder run independently. Keep the old transform
    // until the first frame of the new size, including on the way back to 1x.
    fun frame(width: Int, height: Int) {
        val size = (width.toLong() shl 32) or height.toLong()
        val changed = size != previousSize
        previousSize = size
        // An adaptive encoder can produce the same dimensions for both views.
        // Even then, never switch transforms on a timer while video is stalled.
        if (changed || System.nanoTime() - requestedAt >= 700_000_000L) {
            pending?.let { received = it; pending = null }
        }
        if (changed) {
            val ratio = width.toFloat() / height
            // Ignore chroma-alignment rounding, but follow a resized shared window.
            if (received.scale == 1f || abs(ratio / aspect - 1f) > .03f) aspect = ratio
        }
    }

    @Composable fun Sync(send: (JSONObject) -> Unit, snapshot: () -> Unit) {
        val desired = target
        val waiting = pending
        val started = previousSize != 0L
        LaunchedEffect(desired, waiting, received, started) {
            if (waiting != null || desired == received || !started) return@LaunchedEffect
            // Always pass through the full frame between crops, including same-size pans.
            val next = if (received.scale > 1f) Viewport() else desired
            if (next.scale > 1f) {
                delay(160)
                snapshot()
            }
            requestedAt = System.nanoTime()
            pending = next
            send(next.request())
        }
        DisposableEffect(this) {
            onDispose { if (pending != null || received.scale > 1f) send(Viewport().request()) }
        }
    }
}

internal fun Modifier.shareGestures(zoom: ShareZoom) = clipToBounds().pointerInput(zoom) {
    fun change(focus: Offset, pan: Offset, factor: Float) {
        if (size.width == 0 || size.height == 0 || !factor.isFinite()) return
        zoom.target = zoom.target.move(focus.x / size.width, focus.y / size.height,
            pan.x / size.width, pan.y / size.height, factor)
    }
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type == PointerEventType.Scroll) {
                val pointer = event.changes.first()
                val delta = pointer.scrollDelta.y
                if (delta != 0f && (delta < 0 || zoom.target.scale > 1f)) {
                    change(pointer.position, Offset.Zero, 1.18f.pow(-delta))
                    pointer.consume()
                }
            } else if (event.type == PointerEventType.Move && event.changes.none { it.isConsumed }) {
                val fingers = event.changes.count { it.pressed && it.previousPressed }
                if (fingers >= 2 || (fingers == 1 && zoom.target.scale > 1f)) {
                    change(event.calculateCentroid(useCurrent = false), event.calculatePan(), event.calculateZoom())
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }
}.pointerInput(zoom) {
    detectTapGestures(onDoubleTap = { point ->
        zoom.target = if (zoom.target.scale > 1f) Viewport() else
            Viewport().move(point.x / size.width, point.y / size.height, 0f, 0f, 2f)
    })
}

internal fun Modifier.shareLayer(zoom: ShareZoom, preview: Boolean = false) = graphicsLayer {
    val view = zoom.target
    val source = if (preview) Viewport() else zoom.received
    transformOrigin = TransformOrigin(0f, 0f)
    scaleX = view.scale / source.scale
    scaleY = scaleX
    translationX = (source.left - view.left) * view.scale * size.width
    translationY = (source.top - view.top) * view.scale * size.height
}
