package dev.runmeet

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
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

@Composable private fun Picture(track: VideoTrack, peer: Meeting.Peer? = null, rotation: Int = 0, mirrored: Boolean = false) {
    val transform = Modifier.graphicsLayer {
        rotationZ = rotation.toFloat()
        scaleX = if (mirrored) -1f else 1f
    }
    val zoom = remember(track, peer?.sharing) { if (peer?.sharing == true) ShareZoom() else null }
    var image by remember(track) { mutableStateOf<ImageBitmap?>(null) }
    DisposableEffect(track, zoom) {
        val busy = AtomicBoolean()
        val renderer = VideoPixels()
        val sink = VideoTrackSink { frame ->
            try {
                if (!busy.compareAndSet(false,true)) return@VideoTrackSink
                val result = renderer.render(frame.buffer)
                ui {
                    zoom?.frame(result.width, result.height)
                    image = result
                    busy.set(false)
                }
            } catch (e: Exception) { busy.set(false) }
            finally { frame.release() }
        }
        track.addSink(sink)
        onDispose { runCatching { track.removeSink(sink) } }
    }
    val img = image ?: return
    if (zoom == null) {
        Image(img, "视频", transform.fillMaxSize(), contentScale = if (peer == null) ContentScale.Crop else ContentScale.Fit)
        return
    }
    var preview by remember(zoom) { mutableStateOf<ImageBitmap?>(null) }
    if (peer != null && peer.canCrop) zoom.Sync(peer::requestZoom) { preview = image }
    Box(Modifier.aspectRatio(zoom.aspect).shareGestures(zoom)) {
        if (zoom.received.scale > 1f) preview?.let {
            Image(it, null, transform.fillMaxSize().shareLayer(zoom, preview = true), contentScale = ContentScale.FillBounds)
        }
        Image(img, "共享屏幕", transform.fillMaxSize().shareLayer(zoom), contentScale = ContentScale.FillBounds)
    }
}

fun main(args: Array<String>) = application {
    val meeting = remember { Meeting() }
    Window(onCloseRequest = { meeting.leave(); exitApplication() }, title = meeting.title.ifBlank { "RunMeet" },
        state = rememberWindowState(width = 1180.dp, height = 780.dp)) {
        LaunchedEffect(window) { window.minimumSize = java.awt.Dimension(640, 440) }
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
        var invite by remember { mutableStateOf(args.firstOrNull { it.startsWith("runmeet://") } ?: prefs.get("invite", "")) }
        var nick by remember { mutableStateOf(prefs.get("name", "")) }
        RunMeetTheme(meeting.title.isNotEmpty()) {
            if (meeting.title.isEmpty()) {
                Lobby(nick, { nick = it }, invite, { invite = it; meeting.status = "" }, "导入二维码图片", {
                    val dialog = JFileChooser()
                    if (dialog.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) runCatching {
                        val src = BufferedImageLuminanceSource(ImageIO.read(dialog.selectedFile))
                        val value = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(src))).text.trim()
                        require(invitationAddress(value) != null)
                        invite = value; meeting.status = ""
                    }.onFailure { meeting.status = "无法识别会议二维码，请重新选择图片" }
                }, meeting.mic, meeting.cam, meeting::toggleMic, meeting::toggleVideo,
                    meeting.status, meeting.connecting, { meeting.leave() }, {
                        meeting.attempt { meeting.join(invite, nick.trim()) }
                    }) { Picture(meeting.video) }
            } else DesktopRoom(meeting, nick.trim())
        }
    }
}

@Composable private fun DesktopRoom(meeting: Meeting, nick: String) {
    val state = remember { RoomState() }
    var picking by remember { mutableStateOf(false) }
    val share = meeting.share
    val people = listOf(Person("self", "$nick（我）", meeting.mic, meeting.cam) {
        Picture(meeting.video, rotation = meeting.rotation, mirrored = meeting.mirrored)
    }) + meeting.peers.values.map { p ->
        Person(p.id, p.name, p.microphone, p.cameraOn, p.sharing, p.recording) {
            p.visible?.let { Picture(it, p, meeting.rotation, meeting.mirrored) }
        }
    }
    Room(state, meeting.title, people, meeting.messages, meeting.status, { meeting.status = "" },
        meeting::toggleMic, meeting::toggleVideo, { meeting.attempt { meeting.chat(it) } }, { meeting.leave() },
        share = {
            if (share.active) meeting.attempt { share.stop(); meeting.update() } else picking = true
        }, sharing = share.active) {
        var qualityOpen by remember { mutableStateOf(false) }
        var cameraOpen by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ meeting.rotate() }) { Text("旋转 ${meeting.rotation}°", color = Mint) }
            TextButton({ meeting.toggleMirror() }) { Text(if (meeting.mirrored) "取消镜像" else "镜像", color = Mint) }
            Box {
                TextButton({ qualityOpen = true }) { Text("${share.profile.label} · ${share.profile.fps} fps  ▾", color = Mint) }
                DropdownMenu(qualityOpen, { qualityOpen = false }) {
                    Quality.entries.forEach { q ->
                        DropdownMenuItem(text = { Text("${q.label} · ${q.fps} fps") }, onClick = {
                            qualityOpen = false; meeting.attempt { share.quality(q); meeting.update() }
                        })
                    }
                }
            }
            Box {
                TextButton({ cameraOpen = true }) { Text("摄像头 ▾", color = Mint) }
                DropdownMenu(cameraOpen, { cameraOpen = false }) {
                    meeting.videoDevices().forEach { device ->
                        DropdownMenuItem(text = { Text(device.name.orEmpty().ifBlank { "摄像头" }) }, onClick = {
                            cameraOpen = false; meeting.selectCamera(device)
                        })
                    }
                }
            }
        }
    }
    if (picking) SourcePicker(meeting) { picking = false }
}

@Composable private fun SourcePicker(meeting: Meeting, close: () -> Unit) {
    val share = meeting.share
    var windowMode by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(listOf<DesktopSource>()) }
    var selected by remember { mutableStateOf<DesktopSource?>(null) }
    var quality by remember { mutableStateOf(share.profile) }
    LaunchedEffect(windowMode) {
        selected = null
        sources = runCatching { share.sources(windowMode) }.getOrDefault(emptyList())
        selected = sources.singleOrNull()
    }
    AlertDialog(onDismissRequest = close, title = { Text("选择共享内容") }, text = {
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(false, true).forEach { mode ->
                    FilterChip(windowMode == mode, { windowMode = mode },
                        label = { Text(if (mode) "单个窗口" else "整个屏幕") },
                        leadingIcon = { Symbol(if (mode) Mark.Window else Mark.Monitor, size = 18.dp) })
                }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 248.dp)) {
                if (sources.isEmpty()) item { Text("没有可共享的来源", Modifier.padding(vertical = 16.dp)) }
                itemsIndexed(sources) { i, source ->
                    Row(Modifier.fillMaxWidth().clickable { selected = source }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == source, { selected = source })
                        Text(source.title.orEmpty().ifBlank { (if (windowMode) "窗口" else "显示器") + " ${i + 1}" },
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("画质 · ${quality.fps} fps")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Quality.entries.forEach { q -> FilterChip(quality == q, { quality = q }, label = { Text(q.label) }) }
            }
        }
    }, confirmButton = {
        Button({ selected?.let { source ->
            close()
            meeting.attempt { share.quality(quality); share.start(source.id, windowMode); meeting.update() }
        } }, enabled = selected != null) { Text("开始共享") }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}
