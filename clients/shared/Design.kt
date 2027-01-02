package dev.runmeet

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlin.math.min

internal val Violet = Color(0xFF5749DA)
internal val Ink = Color(0xFF1C2035)
internal val Muted = Color(0xFF63697F)
internal val Paper = Color(0xFFF8F9FD)
internal val Night = Color(0xFF10121C)
internal val Panel = Color(0xFF1D202F)
internal val Dim = Color(0xFFB7BCD0)
internal val Mint = Color(0xFF64E3B3)
internal val Lilac = Color(0xFFC2B9FF)
internal val Danger = Color(0xFFCA334A)

@Composable internal fun RunMeetTheme(inCall: Boolean, content: @Composable () -> Unit) {
    val dark = inCall || androidx.compose.foundation.isSystemInDarkTheme()
    val colors = if (dark) darkColorScheme(primary = Lilac, onPrimary = Ink, surface = Panel, outline = Color(0xFF4A4E66),
        background = Night, onSurface = Color.White, onSurfaceVariant = Dim, error = Color(0xFFFFA4AF))
    else lightColorScheme(primary = Violet, onPrimary = Color.White, surface = Paper, onSurface = Ink,
        background = Paper, onSurfaceVariant = Muted, outline = Color(0xFFBFC3D5), error = Danger)
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = colors.background, contentColor = colors.onSurface, content = content)
    }
}

// All icons use the same 24-unit stroke grid on desktop and mobile.
internal enum class Mark(data: String) {
    Mic("M9 11V5a3 3 0 0 1 6 0v6a3 3 0 0 1 -6 0 M5 10v1a7 7 0 0 0 14 0v-1 M12 18v4"),
    MutedMic("M9 5a3 3 0 0 1 6 0v6 M9 9v2a3 3 0 0 0 4 3 M5 10v1a7 7 0 0 0 11 5 M19 13v-3 M12 18v4 M3 3l18 18"),
    Camera("M4 6h10q2 0 2 2v8q0 2 -2 2H4q-2 0 -2 -2V8q0 -2 2 -2 M16 10l6 -3v10l-6 -3"),
    NoCamera("M10 6h4q2 0 2 2v3l6 -4v10l-2 -1 M5 6H4q-2 0 -2 2v8q0 2 2 2h11l1 -1 M3 3l18 18"),
    People("M13 8a4 4 0 1 1 -8 0a4 4 0 1 1 8 0 M2 20v-1q0 -4 7 -4t7 4v1 M17 5a3.5 3.5 0 0 1 0 7 M19 15q3 1 3 4v1"),
    User("M16 8a4 4 0 1 1 -8 0a4 4 0 1 1 8 0 M4 21v-1q0 -5 8 -5t8 5v1"),
    Chat("M21 11.5a9 9 0 0 1 -13 8L3 21l1.3 -5A9 9 0 1 1 21 11.5 M8 10h8 M8 14h5"),
    Share("M12 16V4 M8 8l4 -4 4 4 M6 6H4q-2 0 -2 2v10q0 2 2 2h16q2 0 2 -2V8q0 -2 -2 -2h-2"),
    Monitor("M4 4h16q2 0 2 2v10q0 1 -2 1H4q-2 0 -2 -1V6q0 -2 2 -2 M12 17v4 M8 21h8"),
    Window("M4 4h16q2 0 2 2v12q0 2 -2 2H4q-2 0 -2 -2V6q0 -2 2 -2 M2 9h20 M6 6.5h.1 M9 6.5h.1"),
    Stop("M6 5h12q1 0 1 1v12q0 1 -1 1H6q-1 0 -1 -1V6q0 -1 1 -1Z"),
    Leave("M2 14q8 -9 20 0l-2 4 -5 -2v-3q-3 -1 -6 0v3l-5 2Z"),
    Link("M10 14l4 -4 M8 10l-3 3a4.25 4.25 0 1 0 6 6l3 -3 M10 8l3 -3a4.25 4.25 0 1 1 6 6l-3 3"),
    QR("M3 3h7v7H3Z M14 3h7v7h-7Z M3 14h7v7H3Z M14 14h3v3h-3v4 M21 14v3 M18 21h3v-1"),
    Shield("M12 2l8 3v6q0 7 -8 11Q4 18 4 11V5Z M8.5 11.5l2.5 2.5 5 -5"),
    Help("M22 12a10 10 0 1 1 -20 0a10 10 0 1 1 20 0 M9 9a3 3 0 1 1 4 3q-1 .5 -1 2 M12 17v.2"),
    Arrow("M4 12h16 M13 5l7 7 -7 7"), Send("M12 20V4 M5 11l7 -7 7 7"),
    Close("M6 6l12 12 M6 18L18 6"), Check("M4 12l5 5L20 6"),
    Expand("M3 9V4h5 M16 4h5v5 M3 15v5h5 M16 20h5v-5"),
    Collapse("M8 4v5H3 M16 4v5h5 M8 20v-5H3 M16 20v-5h5"),
    Grid("M3 3h7v7H3Z M14 3h7v7h-7Z M3 14h7v7H3Z M14 14h7v7h-7Z"),
    Flip("M20 7h-9a6 6 0 0 0 -6 6 M20 7l-3 -3 M20 7l-3 3 M4 17h9a6 6 0 0 0 6 -6 M4 17l3 -3 M4 17l3 3"),
    Volume("M11 5L6 9H2v6h4l5 4V5Z M15.5 8.5a5 5 0 0 1 0 7 M18.5 5.5a9 9 0 0 1 0 13"),
    MutedVolume("M11 5L6 9H2v6h4l5 4V5Z M22 9l-6 6 M16 9l6 6"),
    Tune("M4 6h16 M4 12h16 M4 18h16 M9 3v6 M15 9v6 M11 15v6"),
    Copy("M9 9h11v11H9Z M5 15H4V4h11v1"),
    Refresh("M20 11a8 8 0 1 0 2 5.3 M20 4v7h-7"),
    Plus("M12 5v14 M5 12h14"),
    Server("M4 5h16v5H4Z M4 14h16v5H4Z M8 7.5h.1 M8 16.5h.1"),
    History("M12 8v5l3 2 M4 12a8 8 0 1 0 2.3 -5.6 L4 9 M4 4v5h5"),
    Hand("M8 13V5a1.5 1.5 0 0 1 3 0v5 M11 10V4a1.5 1.5 0 0 1 3 0v6 M14 10V5.5a1.5 1.5 0 0 1 3 0V14a6 6 0 0 1 -6 6h-1a6 6 0 0 1 -5.2 -3L3 13.5a1.5 1.5 0 0 1 2.4 -1.8L8 14"),
    Lock("M6 11h12v9H6Z M8 11V7a4 4 0 0 1 8 0v4"),
    Cursor("M5 3l14 9 -6 1.5L10 20Z"),
    Pen("M4 16L16 4l4 4L8 20l-5 1z M13 7l4 4"),
    Trash("M4 7h16 M9 7V4h6v3 M7 7l1 13h8l1 -13");

    val path = PathParser().parsePathString(data).toPath()
}

@Composable internal fun Symbol(mark: Mark, color: Color = LocalContentColor.current, size: Dp = 22.dp) {
    Canvas(Modifier.size(size)) {
        scale(this.size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(mark.path, color, style = Stroke(1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable internal fun Brand(small: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Canvas(Modifier.size(if (small) 32.dp else 40.dp).clip(RoundedCornerShape(30))
            .background(Brush.linearGradient(listOf(Color(0xFF8876FF), Violet)))) {
            scale(size.width / 40, pivot = Offset.Zero) {
                listOf(8, 18, 12, 20, 8).forEachIndexed { i, h ->
                    val x = 9f + i * 5.5f
                    drawLine(if (i == 4) Mint else Color.White, Offset(x, 20 - h / 2f),
                        Offset(x, 20 + h / 2f), strokeWidth = 3.3f, cap = StrokeCap.Round)
                }
            }
        }
        Text("RunMeet", fontWeight = FontWeight.Bold, fontSize = if (small) 19.sp else 24.sp, letterSpacing = (-.7).sp)
    }
}

@Composable internal fun Avatar(name: String, size: Dp, index: Int = 0, image: ImageBitmap? = null) {
    if (image != null) {
        androidx.compose.foundation.Image(image, null, Modifier.size(size).clip(CircleShape),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        return
    }
    val colors = listOf(Lilac, Color(0xFF93DCD6), Color(0xFFFFC498), Color(0xFFEDACCD), Color(0xFFA0C7FF), Color(0xFFD1DF8C))
    Box(Modifier.size(size).background(colors[index % colors.size], CircleShape), contentAlignment = Alignment.Center) {
        if (name.isBlank()) Symbol(Mark.User, Ink, size * .52f)
        else Text(name.trim().let { it.substring(0, it.offsetByCodePoints(0, 1)) }.uppercase(), color = Ink,
            fontSize = min(42f, size.value * .43f).sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
