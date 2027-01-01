package dev.runmeet

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

// The wire format is the browser's original 1280 × 720 canvas, independent of video aspect.
internal data class InkLine(val start: Offset, val end: Offset)

internal class MeetingInk(private val selfId: () -> String, private val send: (JSONObject) -> Unit) {
    private val strokes = mutableStateMapOf<String, MutableList<InkLine>>()
    var drawing by mutableStateOf(false)
    val hasInk get() = strokes.isNotEmpty()
    fun lines(id: String): List<InkLine> = strokes[id].orEmpty()
    fun reset(id: String) { strokes.remove(id) }
    fun clearLocal() { strokes.clear(); drawing = false }
    fun clearAll() {
        strokes.clear()
        send(JSONObject().put("clear", true))
    }

    private fun append(id: String, line: InkLine) {
        if (id !in strokes && strokes.size >= 64) return
        val lines = strokes.getOrPut(id) { mutableStateListOf() }
        if (lines.size >= 4096) lines.subList(0, 256).clear()
        lines.add(line)
    }

    fun draw(id: String, start: Offset, end: Offset) {
        val owner = if (id == "self") selfId() else id
        if (owner.isBlank()) return
        append(id, InkLine(start, end))
        val coords = JSONArray(listOf(start.x * 1280, start.y * 720, end.x * 1280, end.y * 720))
        send(JSONObject().put("id", owner).put("line", coords))
    }

    fun receive(msg: JSONObject) {
        if (msg.optBoolean("clear")) { strokes.clear(); return }
        val coords = msg.optJSONArray("line") ?: return
        val owner = msg.optString("id")
        if (coords.length() != 4 || owner.length !in 1..128 || owner == "self") return
        fun point(i: Int) = Offset(coords.optDouble(i).toFloat() / 1280, coords.optDouble(i + 1).toFloat() / 720)
        val start = point(0); val end = point(2)
        if (listOf(start, end).any { it.x !in 0f..1f || it.y !in 0f..1f }) return
        append(if (owner == selfId()) "self" else owner, InkLine(start, end))
    }
}

internal val LocalInk = staticCompositionLocalOf<MeetingInk?> { null }
internal val LocalInkTarget = staticCompositionLocalOf<String?> { null }

// Draw in the actual fitted video rectangle, not in the surrounding letterbox.
@Composable internal fun InkOverlay(zoom: ShareZoom? = null, mirror: Boolean = false) {
    val ink = LocalInk.current ?: return
    val id = LocalInkTarget.current ?: return
    val input = if (!ink.drawing) Modifier else Modifier.pointerInput(ink, id, zoom, mirror) {
        fun original(position: Offset): Offset {
            val view = zoom?.target ?: Viewport()
            val x = position.x / size.width.coerceAtLeast(1)
            val y = position.y / size.height.coerceAtLeast(1)
            return Offset((view.left + (if (mirror) 1f - x else x) / view.scale).coerceIn(0f, 1f),
                (view.top + y / view.scale).coerceIn(0f, 1f))
        }
        detectDragGestures { change, delta ->
            change.consume()
            ink.draw(id, original(change.position - delta), original(change.position))
        }
    }
    Canvas(Modifier.fillMaxSize().clipToBounds().then(input)) {
        val view = zoom?.target ?: Viewport()
        fun screen(p: Offset): Offset {
            val x = (p.x - view.left) * view.scale
            return Offset((if (mirror) 1f - x else x) * size.width, (p.y - view.top) * view.scale * size.height)
        }
        val width = maxOf(2.dp.toPx(), size.width * 5f / 1280) * view.scale
        ink.lines(id).forEach { drawLine(Color(0xFFFFCD48), screen(it.start), screen(it.end), width, StrokeCap.Round) }
    }
}
