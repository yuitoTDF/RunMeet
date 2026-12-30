package dev.runmeet

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.video.*
import dev.onvoid.webrtc.media.video.desktop.DesktopSource
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ColorAlphaType
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.imageio.ImageIO
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.client.j2se.BufferedImageLuminanceSource
import org.json.*
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
import java.nio.file.Path

private fun registerProtocol() {
    val exe = System.getProperty("jpackage.app-path") ?: return
    val key = "Software\\Classes\\runmeet"
    val command = "$key\\shell\\open\\command"
    Advapi32Util.registryCreateKey(HKEY_CURRENT_USER, command)
    Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, command, "", "\"$exe\" -- \"%1\"")
    Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, key, "", "URL:RunMeet")
    Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, key, "URL Protocol", "")
}

private class VideoPixels {
    private var pixels = ByteArray(0)

    fun render(buf: VideoFrameBuffer): ImageBitmap {
        val stride = buf.width * 4
        if (pixels.size != stride * buf.height) pixels = ByteArray(stride * buf.height)
        VideoBufferConverter.convertFromI420(buf, pixels, FourCC.ARGB)
        val info = ImageInfo(buf.width, buf.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val bitmap = Bitmap()
        check(bitmap.installPixels(info, pixels, stride))
        return bitmap.setImmutable().asComposeImageBitmap()
    }
}

@Composable private fun Picture(track: VideoTrack, peer: Meeting.Peer? = null) {
    var image by remember(track) { mutableStateOf<ImageBitmap?>(null) }
    DisposableEffect(track) {
        val busy = AtomicBoolean()
        val renderer = VideoPixels()
        val sink = VideoTrackSink { frame ->
            try {
                if (!busy.compareAndSet(false,true)) return@VideoTrackSink
                val result = renderer.render(frame.buffer)
                ui { image = result; busy.set(false) }
            } catch (e: Exception) { busy.set(false) }
            finally { frame.release() }
        }
        track.addSink(sink)
        onDispose { runCatching { track.removeSink(sink) } }
    }
    val img = image ?: return
    var picking by remember(track) { mutableStateOf(false) }
    if (peer != null && peer.canCrop) {
        Row {
            TextButton(onClick = { picking = !picking }) { Text(if (picking) "拖动框选" else "框选高清") }
            TextButton(onClick = { picking = false; peer.send(JSONObject().put("roi", JSONObject.NULL)) }) { Text("恢复全景") }
        }
    }
    var start by remember { mutableStateOf(Offset.Zero) }
    var end by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxWidth().aspectRatio(img.width.toFloat()/img.height)) {
        Image(img, "视频", Modifier.fillMaxSize())
        if (picking && peer != null) Canvas(Modifier.fillMaxSize().pointerInput(track) {
            detectDragGestures(onDragStart = { start = it; end = it }, onDragEnd = {
                val a = minOf(start.x,end.x)/size.width
                val b = minOf(start.y,end.y)/size.height
                val w = kotlin.math.abs(start.x-end.x)/size.width
                val h = kotlin.math.abs(start.y-end.y)/size.height
                if (w >= .05f && h >= .05f) peer.send(JSONObject().put("roi", JSONArray(listOf(a,b,w,h))))
                picking = false
            }) { change, _ ->
                change.consume()
                end = Offset(change.position.x.coerceIn(0f,size.width.toFloat()),change.position.y.coerceIn(0f,size.height.toFloat()))
            }
        }) { drawRect(Color(0x665566FF), Offset(minOf(start.x,end.x),minOf(start.y,end.y)), androidx.compose.ui.geometry.Size(kotlin.math.abs(end.x-start.x),kotlin.math.abs(end.y-start.y))) }
    }
}

fun main(args: Array<String>) = application {
    val meeting = remember { Meeting() }
    Window(onCloseRequest = { meeting.leave(); exitApplication() }, title = "RunMeet", state = rememberWindowState(width=1080.dp,height=780.dp)) {
        LaunchedEffect(Unit) {
            if (args.singleOrNull() == "--smoke-test") {
                withFrameNanos { }
                check(window.isDisplayable)
                Class.forName("dev.onvoid.webrtc.PeerConnectionFactory")
                val frame = NativeI420Buffer.allocate(64, 48)
                try {
                    frame.dataY.put(12 * frame.strideY + 16, 91.toByte())
                    val crop = checkNotNull(cropFrame(frame, listOf(.25, .25, .5, .5)))
                    try {
                        check(crop.dataY.get(0).toInt() == 91)
                        val bitmap = VideoPixels().render(crop)
                        check(bitmap.width == 32 && bitmap.height == 24)
                    } finally { crop.release() }
                } finally { frame.release() }
                Path.of(System.getenv("RUNMEET_SMOKE_RESULT")).toFile().writeText("Compose and WebRTC ready")
                exitApplication()
            } else {
                runCatching { registerProtocol() }.onFailure { meeting.status = "无法注册邀请链接，请粘贴邀请入会" }
            }
        }
        MaterialTheme { Surface(Modifier.fillMaxSize()) {
            var invite by remember { mutableStateOf(args.firstOrNull { it.startsWith("runmeet://") } ?: prefs.get("invite", "")) }
            var nick by remember { mutableStateOf(prefs.get("name", "")) }
            Column(Modifier.padding(28.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(meeting.title.ifBlank { "RunMeet" }, style = MaterialTheme.typography.headlineLarge)
                if (meeting.status.isNotBlank()) Text(meeting.status)
                if (meeting.title.isEmpty()) {
                    OutlinedTextField(nick, { nick = it.take(24) }, label = { Text("名字") })
                    OutlinedTextField(invite, { invite = it.trim() }, Modifier.fillMaxWidth(), label = { Text("入会邀请") })
                    FilledTonalButton(onClick = {
                        val dialog = JFileChooser()
                        if (dialog.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) runCatching {
                            val src = BufferedImageLuminanceSource(ImageIO.read(dialog.selectedFile))
                            invite = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(src))).text
                        }.onFailure { meeting.status = "无法识别二维码" }
                    }) { Text("导入二维码") }
                    Button(enabled = nick.isNotBlank() && invite.isNotBlank(), onClick = {
                        runCatching { meeting.join(invite,nick.trim()) }.onFailure { meeting.status = "请核对邀请格式" }
                    }) { Text("加入会议") }
                } else {
                    var text by remember { mutableStateOf("") }
                    var sources by remember { mutableStateOf(listOf<DesktopSource>()) }
                    var windowMode by remember { mutableStateOf(false) }
                    val share = meeting.share
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { meeting.toggleMic() }) { Text(if (meeting.mic) "静音" else "开麦") }
                        Button(onClick = { meeting.toggleVideo() }) { Text(if (meeting.cam) "关闭相机" else "打开相机") }
                        if (share.active) Button(onClick = { share.stop(); meeting.update() }) { Text("停止共享") }
                        else listOf(false,true).forEach { mode ->
                            FilledTonalButton(onClick = { meeting.attempt {
                                sources = emptyList(); windowMode = mode; sources = share.sources(mode)
                                if (sources.isEmpty()) meeting.status = "没有可共享的来源"
                            } }) { Text(if (mode) "单窗口" else "整个屏幕") }
                        }
                        TextButton(onClick = { meeting.leave() }) { Text("离开") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Quality.entries.forEach { q -> FilterChip(selected = share.profile == q, onClick = { share.quality(q); meeting.update() }, label = { Text("${q.label} · ${q.fps} fps") }) }
                    }
                    sources.forEachIndexed { i, s -> TextButton(onClick = { meeting.attempt {
                        share.start(s.id,windowMode); sources = emptyList(); meeting.update()
                    } }) { Text(s.title.ifBlank { "显示器 ${i+1}" }) } }
                    if (meeting.cam) Picture(meeting.video)
                    meeting.peers.values.forEach { p -> key(p.id) {
                        Text(p.name + if (p.recording) " · 录制中" else "")
                        p.visible?.let { Picture(it,p) }
                    } }
                    OutlinedTextField(text, { text = it.take(1000) }, label = { Text("消息") })
                    Button(enabled = text.isNotBlank(), onClick = { meeting.attempt { meeting.chat(text); text = "" } }) { Text("发送") }
                    meeting.messages.reversed().forEach { Text(it) }
                }
            }
        } }
    }
}
