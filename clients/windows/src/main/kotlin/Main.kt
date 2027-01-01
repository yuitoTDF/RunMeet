package dev.runmeet

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.client.j2se.BufferedImageLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.video.*
import dev.onvoid.webrtc.media.video.desktop.DesktopSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.json.JSONObject
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import kotlin.math.roundToInt

private fun registerProtocol() {
    val exe = System.getProperty("jpackage.app-path") ?: return
    val key = "Software\\Classes\\runmeet"
    val command = "$key\\shell\\open\\command"
    Advapi32Util.registryCreateKey(HKEY_CURRENT_USER, command)
    Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, command, "", "\"$exe\" -- \"%1\"")
    Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, key, "", "URL:RunMeet")
    Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, key, "URL Protocol", "")
}

private fun copyToClipboard(text: String) {
    runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }
}

private fun openUrl(url: String) {
    runCatching {
        if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url))
    }
}

private fun renderAppIcon(px: Int): java.awt.image.BufferedImage {
    val img = java.awt.image.BufferedImage(px, px, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    val g = img.createGraphics()
    try {
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        val arc = px * 0.30f
        g.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color(0x88, 0x76, 0xFF), px.toFloat(), px.toFloat(), java.awt.Color(0x57, 0x49, 0xDA))
        g.fill(java.awt.geom.RoundRectangle2D.Float(0f, 0f, px.toFloat(), px.toFloat(), arc, arc))
        val scale = px / 40f
        g.stroke = java.awt.BasicStroke(3.3f * scale, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND)
        listOf(8, 18, 12, 20, 8).forEachIndexed { i, h ->
            val x = (9f + i * 5.5f) * scale
            g.color = if (i == 4) java.awt.Color(0x64, 0xE3, 0xB3) else java.awt.Color.WHITE
            g.draw(java.awt.geom.Line2D.Float(x, (20f - h / 2f) * scale, x, (20f + h / 2f) * scale))
        }
    } finally {
        g.dispose()
    }
    return img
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

@Composable private fun Picture(
    track: VideoTrack,
    peer: Meeting.Peer? = null,
    rotation: Int = 0,
    mirrored: Boolean = false,
    controlling: Boolean = false,
    onControlInput: ((JSONObject) -> Unit)? = null
) {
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
                if (!busy.compareAndSet(false, true)) return@VideoTrackSink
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
        Box(Modifier.aspectRatio(img.width.toFloat() / img.height).then(transform)) {
            Image(img, "视频", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            InkOverlay()
        }
        return
    }
    var preview by remember(zoom) { mutableStateOf<ImageBitmap?>(null) }
    if (peer != null && peer.canCrop) zoom.Sync(peer::requestZoom) { preview = image }
    val pointerModifier = if (controlling && onControlInput != null) {
        Modifier.pointerInput(zoom, controlling) {
            var lastMoveNs = 0L
            var prevButtons = 0
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val pos = event.changes.firstOrNull()?.position ?: continue
                    if (size.width <= 0 || size.height <= 0) continue
                    val view = zoom.target
                    val nx = (view.left + (pos.x / size.width) / view.scale).coerceIn(0f, 1f).toDouble()
                    val ny = (view.top + (pos.y / size.height) / view.scale).coerceIn(0f, 1f).toDouble()
                    when (event.type) {
                        PointerEventType.Move -> {
                            val now = System.nanoTime()
                            if (now - lastMoveNs >= 28_000_000L) {
                                lastMoveNs = now
                                onControlInput(JSONObject().put("ctrl", "move").put("x", nx).put("y", ny))
                            }
                        }
                        PointerEventType.Press -> {
                            val b = when {
                                event.buttons.isSecondaryPressed && (prevButtons and 2) == 0 -> 2
                                event.buttons.isTertiaryPressed && (prevButtons and 4) == 0 -> 3
                                else -> 1
                            }
                            prevButtons = (if (event.buttons.isPrimaryPressed) 1 else 0) or
                                (if (event.buttons.isSecondaryPressed) 2 else 0) or
                                (if (event.buttons.isTertiaryPressed) 4 else 0)
                            onControlInput(JSONObject().put("ctrl", "down").put("btn", b).put("x", nx).put("y", ny))
                            event.changes.forEach { it.consume() }
                        }
                        PointerEventType.Release -> {
                            val nowBtns = (if (event.buttons.isPrimaryPressed) 1 else 0) or
                                (if (event.buttons.isSecondaryPressed) 2 else 0) or
                                (if (event.buttons.isTertiaryPressed) 4 else 0)
                            val diff = prevButtons xor nowBtns
                            val b = when {
                                (diff and 2) != 0 -> 2
                                (diff and 4) != 0 -> 3
                                else -> 1
                            }
                            prevButtons = nowBtns
                            onControlInput(JSONObject().put("ctrl", "up").put("btn", b).put("x", nx).put("y", ny))
                            event.changes.forEach { it.consume() }
                        }
                        PointerEventType.Scroll -> {
                            val dy = (-event.changes.first().scrollDelta.y * 120f).roundToInt()
                            if (dy != 0) onControlInput(JSONObject().put("ctrl", "wheel").put("dy", dy).put("x", nx).put("y", ny))
                            event.changes.forEach { it.consume() }
                        }
                        else -> {}
                    }
                }
            }
        }
    } else {
        Modifier.shareGestures(zoom)
    }
    Box(Modifier.aspectRatio(zoom.aspect).then(pointerModifier)) {
        if (zoom.received.scale > 1f) preview?.let {
            Image(it, null, Modifier.fillMaxSize().shareLayer(zoom, preview = true), contentScale = ContentScale.FillBounds)
        }
        Image(img, "共享屏幕", Modifier.fillMaxSize().shareLayer(zoom), contentScale = ContentScale.FillBounds)
        InkOverlay(zoom)
    }
}

fun main(args: Array<String>) = application {
    val meeting = remember { Meeting() }
    val appIcons = remember { listOf(16, 24, 32, 48, 64, 128, 256).map(::renderAppIcon) }
    val windowIcon = remember(appIcons) { BitmapPainter(appIcons.last().toComposeImageBitmap()) }
    Window(
        onCloseRequest = { meeting.dispose(); exitApplication() },
        title = meeting.title.ifBlank { "RunMeet" },
        icon = windowIcon,
        state = rememberWindowState(width = 1180.dp, height = 780.dp)
    ) {
        LaunchedEffect(window) {
            window.minimumSize = java.awt.Dimension(640, 440)
            window.iconImages = appIcons
        }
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
                // Verify audio mixer DSP & CustomAudioSource native binding
                check(softClip16(45000) <= Short.MAX_VALUE && softClip16(-45000) >= Short.MIN_VALUE)
                check(pcmRmsLevel(ByteArray(1920)) == 0f)
                val probeAudio = CustomAudioSource()
                try {
                    probeAudio.pushAudio(ByteArray(WasapiLoopback.CHUNK_BYTES), 16, 48000, 2, 480)
                } finally { probeAudio.dispose() }
                Path.of(System.getenv("RUNMEET_SMOKE_RESULT")).toFile().writeText("Compose and WebRTC ready")
                exitApplication()
            } else {
                runCatching { registerProtocol() }.onFailure { meeting.status = "无法注册邀请链接，请粘贴邀请入会" }
            }
        }
        val launchInvite = args.firstOrNull { it.startsWith("runmeet://") }
        var invite by remember { mutableStateOf(launchInvite ?: prefs.get("invite", "")) }
        var nick by remember { mutableStateOf(prefs.get("name", "")) }
        var showJoinLobby by remember { mutableStateOf(launchInvite != null) }
        var lobbySettings by remember { mutableStateOf(false) }
        var servers by remember { mutableStateOf(SuiteCodec.decodeServers(prefs.get("saved_servers", ""))) }
        var history by remember { mutableStateOf(SuiteCodec.decodeHistory(prefs.get("meeting_history", ""))) }
        var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
        var updateProgress by remember { mutableStateOf<Float?>(null) }
        var updateStage by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()

        fun saveServers(next: List<SavedServer>) {
            servers = next
            prefs.put("saved_servers", SuiteCodec.encodeServers(next))
        }
        fun saveHistory(next: List<MeetingRecord>) {
            history = next.take(30)
            prefs.put("meeting_history", SuiteCodec.encodeHistory(history))
        }

        DisposableEffect(meeting) {
            meeting.onMeetingEnded = { record ->
                ui { saveHistory(listOf(record) + history.filterNot { it.id == record.id }) }
            }
            onDispose { meeting.onMeetingEnded = null }
        }

        LaunchedEffect(Unit) {
            if (args.singleOrNull() != "--smoke-test") {
                val found = withContext(Dispatchers.IO) { UpdateChecker.checkLatest(APP_VERSION) }
                if (found != null) updateInfo = found
            }
        }

        RunMeetTheme(meeting.title.isNotEmpty()) {
            if (meeting.title.isEmpty()) {
                DisposableEffect(meeting.mic, lobbySettings, showJoinLobby) {
                    meeting.setMicPreviewActive((showJoinLobby && meeting.mic) || lobbySettings)
                    onDispose { meeting.setMicPreviewActive(false) }
                }
                if (!showJoinLobby) {
                    HomeDashboard(
                        nick = nick,
                        avatar = meeting.avatar,
                        onClearAvatar = { meeting.changeAvatar("") },
                        onPickAvatar = {
                            val dialog = JFileChooser().apply { dialogTitle = "选择头像" }
                            if (dialog.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) {
                                val file = dialog.selectedFile
                                scope.launch {
                                    runCatching {
                                        meeting.changeAvatar(withContext(Dispatchers.IO) { avatarThumbnail(file) })
                                    }.onFailure { meeting.status = "无法读取头像，请选择 JPG 或 PNG 图片" }
                                }
                            }
                        },
                        setNick = { nick = it; prefs.put("name", it.trim()) },
                        servers = servers,
                        onSaveServer = { saved ->
                            val next = servers.filterNot { it.id == saved.id } + saved
                            saveServers(next)
                        },
                        onDeleteServer = { id -> saveServers(servers.filterNot { it.id == id }) },
                        history = history,
                        onDeleteHistory = { id -> saveHistory(history.filterNot { it.id == id }) },
                        onClearHistory = { saveHistory(emptyList()) },
                        update = updateInfo,
                        onDismissUpdate = { updateInfo = null },
                        onOpenUrl = ::openUrl,
                        onCopyText = ::copyToClipboard,
                        onOpenJoin = { prefill ->
                            if (prefill.isNotBlank()) invite = prefill
                            meeting.status = ""
                            showJoinLobby = true
                        },
                        onJoinDirectly = { targetInvite, key ->
                            invite = targetInvite
                            val name = nick.trim().ifBlank { "主持人" }
                            meeting.attempt { meeting.join(targetInvite, name, key) }
                        },
                        status = meeting.status,
                        onClearStatus = { meeting.status = "" },
                        onDirectUpdate = { info ->
                            if (!WindowsUpdater.isInstalledApp()) {
                                openUrl(info.releaseUrl)
                                return@HomeDashboard
                            }
                            if (updateStage.isNotBlank()) return@HomeDashboard
                            meeting.status = ""
                            updateStage = "准备下载更新…"
                            updateProgress = 0f
                            scope.launch {
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        WindowsUpdater.downloadAndApply(info) { prog, stage ->
                                            ui {
                                                updateProgress = prog
                                                updateStage = stage
                                            }
                                        }
                                    }
                                }.onSuccess {
                                    meeting.dispose()
                                    exitApplication()
                                }.onFailure { err ->
                                    updateStage = ""
                                    updateProgress = null
                                    meeting.status = err.message ?: "自动更新失败，请点击「详情」手动下载"
                                }
                            }
                        },
                        updateProgress = updateProgress,
                        updateStage = updateStage,
                        onCheckUpdate = {
                            if (updateStage.isNotBlank()) return@HomeDashboard
                            meeting.status = ""
                            scope.launch {
                                val found = withContext(Dispatchers.IO) { UpdateChecker.checkLatest(APP_VERSION) }
                                if (found != null) {
                                    updateInfo = found
                                } else {
                                    meeting.status = "当前已是最新版本 v$APP_VERSION"
                                }
                            }
                        },
                        headerExtra = {
                            TextButton({ meeting.refreshDevices(); lobbySettings = true }) {
                                Symbol(Mark.Tune, Muted, 18.dp); Spacer(Modifier.width(6.dp)); Text("音视频设置", color = Muted)
                            }
                        }
                    )
                } else {
                    Lobby(
                        nick, { nick = it }, invite, { invite = it; meeting.status = "" }, "导入二维码图片", {
                            val dialog = JFileChooser()
                            if (dialog.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) runCatching {
                                val src = BufferedImageLuminanceSource(ImageIO.read(dialog.selectedFile))
                                val value = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(src))).text.trim()
                                require(invitationAddress(value) != null)
                                invite = value; meeting.status = ""
                            }.onFailure { meeting.status = "无法识别会议二维码，请重新选择图片" }
                        },
                        meeting.mic, meeting.cam, meeting::toggleMic, meeting::toggleVideo,
                        meeting.status, meeting.connecting, { meeting.leave() }, {
                            val key = findAdminKeyForInvite(invite, servers)
                            meeting.attempt { meeting.join(invite, nick.trim(), key) }
                        },
                        avatar = meeting.avatar,
                        headerExtra = {
                            TextButton({ showJoinLobby = false; meeting.status = "" }) {
                                Text("← 返回主页", color = Muted)
                            }
                            TextButton({ meeting.refreshDevices(); lobbySettings = true }) {
                                Symbol(Mark.Tune, Muted, 18.dp); Spacer(Modifier.width(6.dp)); Text("音视频设置", color = Muted)
                            }
                        }
                    ) { Picture(meeting.video, rotation = meeting.rotation, mirrored = meeting.mirrored) }
                }
                if (lobbySettings) DeviceSettingsDialog(meeting) { lobbySettings = false }
            } else {
                DesktopRoom(meeting, nick.trim())
            }
        }
    }
}

@Composable private fun DesktopRoom(meeting: Meeting, nick: String) {
    val state = remember { RoomState() }
    var picking by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val share = meeting.share

    LaunchedEffect(meeting.title) {
        while (true) {
            delay(2000)
            meeting.pollStats()
        }
    }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2000)
            copied = false
        }
    }
    DisposableEffect(settingsOpen) {
        if (settingsOpen && !meeting.mic && !meeting.systemAudioActive) {
            meeting.setMicPreviewActive(true)
        }
        onDispose { meeting.setMicPreviewActive(false) }
    }

    val selfLabel = if (meeting.pttActive) "$nick（我 · 按住发言）" else "$nick（我）"
    val people = listOf(
        Person(
            id = "self",
            name = selfLabel,
            mic = meeting.mic,
            camera = meeting.cam,
            sharing = share.active,
            avatar = meeting.avatar,
            speaking = meeting.localSpeaking,
            sharingAudio = meeting.systemAudioActive,
            isHost = meeting.isHost,
            handRaised = meeting.handRaised
        ) {
            if (share.active) Picture(share.previewTrack)
            else Picture(meeting.video, rotation = meeting.rotation, mirrored = meeting.mirrored)
        }
    ) + meeting.peers.values.map { p ->
        val controllingThis = meeting.controlRole == RemoteControlRole.CONTROLLING && meeting.controllingPeerId == p.id
        Person(
            id = p.id,
            name = p.name,
            mic = p.microphone,
            camera = p.cameraOn,
            sharing = p.sharing,
            recording = p.recording,
            speaking = p.speaking,
            sharingAudio = p.sharingAudio,
            isHost = meeting.policy.hostId == p.id,
            handRaised = p.handRaised,
            avatar = p.avatar,
            canControl = p.canControl
        ) {
            p.visible?.let {
                Picture(
                    track = it,
                    peer = p,
                    rotation = meeting.rotation,
                    mirrored = meeting.mirrored,
                    controlling = controllingThis,
                    onControlInput = { payload -> meeting.sendControlInput(p.id, payload) }
                )
            }
        }
    }

    val bannerText = buildString {
        append("正在共享")
        if (share.sourceLabel.isNotBlank()) append("：").append(share.sourceLabel)
        if (meeting.systemAudioActive) {
            append(" · ")
            append(if (meeting.systemAudioMode == SystemAudioMode.WINDOW) "窗口音频" else "设备音频")
            if (meeting.usingProcessLoopback) append("（已防回声）")
        }
    }

    Room(
        state = state,
        title = meeting.title,
        people = people,
        ink = meeting.ink,
        messages = meeting.messages,
        status = meeting.status,
        dismiss = { meeting.status = "" },
        toggleMic = meeting::toggleMic,
        toggleCam = meeting::toggleVideo,
        send = { meeting.attempt { meeting.chat(it) } },
        leave = { meeting.leave() },
        share = {
            if (share.active) meeting.stopShare() else picking = true
        },
        sharing = share.active,
        quality = { ShareBarControls(meeting) },
        headerExtra = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                NetworkBadge(meeting)
                if (meeting.activeInvite.isNotBlank()) {
                    TextButton(
                        onClick = { copyToClipboard(meeting.activeInvite); copied = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Symbol(if (copied) Mark.Check else Mark.Copy, if (copied) Mint else Dim, 16.dp)
                        Spacer(Modifier.width(5.dp))
                        Text(if (copied) "已复制" else "邀请", color = if (copied) Mint else Dim, fontSize = 13.sp)
                    }
                }
                TextButton(
                    onClick = { meeting.refreshDevices(); settingsOpen = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Symbol(Mark.Tune, Dim, 16.dp)
                    Spacer(Modifier.width(5.dp))
                    Text("设置", color = Dim, fontSize = 13.sp)
                }
            }
        },
        shareBannerText = bannerText,
        policy = meeting.policy,
        isHost = meeting.isHost,
        handRaised = meeting.handRaised,
        onToggleHand = meeting::toggleHand,
        onHostAction = meeting::hostAction,
        controlRole = meeting.controlRole,
        controllingPeerId = meeting.controllingPeerId,
        incomingControlRequest = meeting.incomingControlRequest,
        activeControllerName = meeting.activeControllerName,
        onRequestControl = meeting::requestControl,
        onStopControl = meeting::stopControl,
        onRespondControl = meeting::respondControl,
        onRevokeControl = meeting::revokeControl,
        onKeyEvent = { event ->
            val ctrl = event.isCtrlPressed && !event.isAltPressed
            val alt = event.isAltPressed && !event.isCtrlPressed
            val modalOpen = picking || settingsOpen || state.confirmLeave
            val targetPeer = meeting.controllingPeerId
            if (meeting.controlRole == RemoteControlRole.CONTROLLING && targetPeer != null && !modalOpen && state.drawer != Drawer.Chat) {
                val vk = (event.key.keyCode ushr 32).toInt()
                if (vk in 1..254 && event.key != Key.Escape) {
                    val down = event.type == KeyEventType.KeyDown
                    meeting.sendControlInput(targetPeer, JSONObject().put("ctrl", "key").put("vk", vk).put("down", down))
                    return@Room true
                }
            }
            when {
                event.type == KeyEventType.KeyDown && ctrl && event.key == Key.M -> {
                    meeting.toggleMic(); true
                }
                event.type == KeyEventType.KeyDown && ctrl && event.key == Key.E -> {
                    meeting.toggleVideo(); true
                }
                event.type == KeyEventType.KeyDown && alt && event.key == Key.S && !modalOpen -> {
                    if (share.active) meeting.stopShare() else picking = true
                    true
                }
                !modalOpen && state.drawer != Drawer.Chat && event.key == Key.Spacebar && !event.isCtrlPressed && !event.isAltPressed -> {
                    if (event.type == KeyEventType.KeyDown && !meeting.mic) {
                        meeting.setPushToTalk(true); true
                    } else if (event.type == KeyEventType.KeyUp && meeting.pttActive) {
                        meeting.setPushToTalk(false); true
                    } else false
                }
                else -> false
            }
        }
    )
    if (picking) SourcePicker(meeting) { picking = false }
    if (settingsOpen) DeviceSettingsDialog(meeting) { settingsOpen = false }
}

@Composable private fun ShareBarControls(meeting: Meeting) {
    val share = meeting.share
    var qualityOpen by remember { mutableStateOf(false) }
    var audioOpen by remember { mutableStateOf(false) }

    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton(
                onClick = { audioOpen = true },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Symbol(if (meeting.systemAudioActive) Mark.Volume else Mark.MutedVolume, if (meeting.systemAudioActive) Mint else Dim, 17.dp)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (meeting.systemAudioActive) "设备音频 ${(meeting.systemAudioVolume * 100).roundToInt()}%" else "共享音频：关",
                    color = if (meeting.systemAudioActive) Mint else Dim,
                    fontSize = 13.sp
                )
                if (meeting.systemAudioActive) {
                    Spacer(Modifier.width(6.dp))
                    AudioLevelBars(meeting.systemAudioLevel, Modifier.size(18.dp, 14.dp))
                }
                Text(" ▾", color = if (meeting.systemAudioActive) Mint else Dim, fontSize = 12.sp)
            }
            DropdownMenu(audioOpen, { audioOpen = false }) {
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Symbol(if (meeting.systemAudioMode == SystemAudioMode.SYSTEM) Mark.Check else Mark.Volume,
                                if (meeting.systemAudioMode == SystemAudioMode.SYSTEM) Mint else Dim, 16.dp)
                            Column {
                                Text("全部设备音频")
                                Text("自动排除会议人声，避免回声", fontSize = 11.sp, color = Dim)
                            }
                        }
                    },
                    onClick = {
                        audioOpen = false
                        meeting.startSystemAudio(SystemAudioMode.SYSTEM, null)
                    }
                )
                if (share.sourceIsWindow && share.sourceId != 0L) {
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Symbol(if (meeting.systemAudioMode == SystemAudioMode.WINDOW) Mark.Check else Mark.Window,
                                    if (meeting.systemAudioMode == SystemAudioMode.WINDOW) Mint else Dim, 16.dp)
                                Column {
                                    Text("仅共享窗口音频")
                                    Text("只采集当前共享应用的声音", fontSize = 11.sp, color = Dim)
                                }
                            }
                        },
                        onClick = {
                            audioOpen = false
                            meeting.startSystemAudio(SystemAudioMode.WINDOW, share.sourceId)
                        }
                    )
                }
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Symbol(if (!meeting.systemAudioActive) Mark.Check else Mark.MutedVolume,
                                if (!meeting.systemAudioActive) Mint else Dim, 16.dp)
                            Text("关闭设备音频")
                        }
                    },
                    onClick = {
                        audioOpen = false
                        meeting.stopSystemAudio()
                    }
                )
                if (meeting.systemAudioActive) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = Color.White.copy(.1f))
                    Column(Modifier.width(220.dp).padding(horizontal = 14.dp, vertical = 6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("共享音量", fontSize = 12.sp, color = Dim)
                            Text("${(meeting.systemAudioVolume * 100).roundToInt()}%", fontSize = 12.sp, color = Mint)
                        }
                        Slider(
                            value = meeting.systemAudioVolume,
                            onValueChange = { meeting.updateSystemAudioVolume(it) },
                            valueRange = 0f..1f
                        )
                    }
                }
            }
        }
        Box {
            TextButton(
                onClick = { qualityOpen = true },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text("${share.profile.label} · ${share.profile.fps} fps ▾", color = Mint, fontSize = 13.sp)
            }
            DropdownMenu(qualityOpen, { qualityOpen = false }) {
                Quality.entries.forEach { q ->
                    DropdownMenuItem(
                        text = { Text("${q.label} · ${q.fps} fps") },
                        onClick = {
                            qualityOpen = false
                            meeting.attempt { share.quality(q); meeting.update() }
                        }
                    )
                }
            }
        }
    }
}

@Composable private fun AudioLevelBars(level: Float, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val bars = 4
        val gap = size.width * 0.12f
        val barW = (size.width - gap * (bars - 1)) / bars
        val thresholds = floatArrayOf(0.06f, 0.22f, 0.45f, 0.72f)
        for (i in 0 until bars) {
            val active = level >= thresholds[i]
            val h = size.height * (0.35f + i * 0.21f)
            drawRoundRect(
                color = if (active) Mint else Color.White.copy(alpha = 0.22f),
                topLeft = Offset(i * (barW + gap), size.height - h),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f)
            )
        }
    }
}

@Composable private fun NetworkBadge(meeting: Meeting) {
    var open by remember { mutableStateOf(false) }
    val quality = meeting.networkQuality()
    val tint = when (quality) {
        NetworkQuality.EXCELLENT, NetworkQuality.GOOD -> Mint
        NetworkQuality.FAIR -> Color(0xFFFFC861)
        NetworkQuality.POOR -> Color(0xFFFF7A8A)
        NetworkQuality.IDLE -> Dim
    }
    Box {
        TextButton(
            onClick = { open = true },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Canvas(Modifier.size(16.dp, 13.dp)) {
                val barW = size.width / 5f
                val heights = floatArrayOf(0.4f, 0.7f, 1.0f)
                for (i in 0..2) {
                    val lit = quality.bars > i
                    val h = size.height * heights[i]
                    drawRoundRect(
                        color = if (lit) tint else Color.White.copy(alpha = 0.2f),
                        topLeft = Offset(i * (barW * 1.8f), size.height - h),
                        size = Size(barW, h),
                        cornerRadius = CornerRadius(2f, 2f)
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            Text(quality.label, color = tint, fontSize = 12.sp)
        }
        DropdownMenu(open, { open = false }) {
            Column(Modifier.widthIn(min = 270.dp, max = 330.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("连接状态与网络质量", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                if (meeting.peers.isEmpty()) {
                    Text("当前仅有你在会议中，等待其他成员加入。", fontSize = 12.sp, color = Dim)
                } else {
                    meeting.peers.values.forEach { p ->
                        val s = p.stats
                        Column(Modifier.fillMaxWidth().background(Night.copy(.55f), RoundedCornerShape(10.dp)).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(p.name, fontWeight = FontWeight.Medium, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${s.state} · ${if (s.relay) "TURN中继" else "P2P直连"}", fontSize = 11.sp, color = if (s.relay) Color(0xFFFFC861) else Mint)
                            }
                            Text(
                                "延迟 ${s.rttMs?.let { "${it} ms" } ?: "--"}  ·  丢包 ${"%.1f".format(s.lossPercent)}%  ·  ↑${s.sendKbps} ↓${s.recvKbps} kbps",
                                fontSize = 11.sp,
                                color = Dim
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DeviceSettingsDialog(meeting: Meeting, close: () -> Unit) {
    val inCall = meeting.title.isNotEmpty()
    val secondaryText = if (inCall) Dim else Muted

    AlertDialog(
        onDismissRequest = close,
        title = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("音视频与设备设置")
                IconButton({ meeting.refreshDevices() }) {
                    Symbol(Mark.Refresh, secondaryText, 18.dp)
                }
            }
        },
        text = {
            Column(Modifier.widthIn(min = 380.dp, max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                // Microphone
                DeviceDropdownSection(
                    title = "麦克风（已开启回声消除与智能降噪）",
                    current = meeting.selectedMic?.name.orEmpty().ifBlank { "默认麦克风" },
                    items = meeting.micDeviceList.map { it.name.orEmpty().ifBlank { "麦克风" } to it },
                    secondaryColor = secondaryText,
                    onSelect = { meeting.selectMic(it) }
                )
                // Live Mic Level Meter
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("输入音量", fontSize = 12.sp, color = secondaryText)
                    Box(Modifier.weight(1f).height(8.dp).clip(CircleShape).background(Color.Gray.copy(alpha = 0.25f))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(meeting.localMicLevel.coerceIn(0f, 1f)).background(Mint, CircleShape))
                    }
                }

                // Speaker
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        DeviceDropdownSection(
                            title = "扬声器 / 输出设备",
                            current = meeting.selectedSpeaker?.name.orEmpty().ifBlank { "默认扬声器" },
                            items = meeting.speakerDeviceList.map { it.name.orEmpty().ifBlank { "扬声器" } to it },
                            secondaryColor = secondaryText,
                            onSelect = { meeting.selectSpeaker(it) }
                        )
                    }
                    OutlinedButton(onClick = { meeting.testSpeaker() }) {
                        Symbol(Mark.Volume, size = 16.dp)
                        Spacer(Modifier.width(4.dp))
                        Text("测试")
                    }
                }

                FilterChip(
                    selected = meeting.chimeEnabled,
                    onClick = { meeting.setChime(!meeting.chimeEnabled) },
                    label = { Text(if (meeting.chimeEnabled) "成员加入/退出提示音：开" else "成员加入/退出提示音：关") }
                )

                HorizontalDivider(color = secondaryText.copy(alpha = 0.2f))

                // Camera + Video Transform
                DeviceDropdownSection(
                    title = "摄像头（支持实体与虚拟摄像头）",
                    current = meeting.selectedCamera?.name.orEmpty().ifBlank { if (meeting.videoDeviceList.isEmpty()) "未检测到摄像头" else "默认摄像头" },
                    items = meeting.videoDeviceList.map { it.name.orEmpty().ifBlank { "摄像头" } to it },
                    secondaryColor = secondaryText,
                    onSelect = { meeting.selectCamera(it) }
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { meeting.rotate() }, modifier = Modifier.weight(1f)) {
                        Text("旋转画面：${meeting.rotation}°")
                    }
                    FilterChip(
                        selected = meeting.mirrored,
                        onClick = { meeting.toggleMirror() },
                        label = { Text(if (meeting.mirrored) "水平镜像：开" else "水平镜像：关") },
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = secondaryText.copy(alpha = 0.2f))

                // Shortcuts quick reference
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("会议快捷键", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "Ctrl+M 开关麦克风  ·  Ctrl+E 开关摄像头  ·  Alt+S 屏幕共享\n静音时长按 空格键 临时发言（松开恢复静音）  ·  Esc 返回",
                        fontSize = 12.sp,
                        color = secondaryText,
                        lineHeight = 18.sp
                    )
                }
            }
        },
        confirmButton = { Button(close) { Text("完成") } }
    )
}

@Composable private fun <T> DeviceDropdownSection(
    title: String,
    current: String,
    items: List<Pair<String, T>>,
    secondaryColor: Color,
    onSelect: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontSize = 12.sp, color = secondaryColor)
        Box {
            OutlinedButton(
                onClick = { if (items.isNotEmpty()) expanded = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(current, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(" ▾", color = secondaryColor)
            }
            DropdownMenu(expanded, { expanded = false }) {
                items.forEach { (label, item) ->
                    DropdownMenuItem(
                        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { expanded = false; onSelect(item) }
                    )
                }
            }
        }
    }
}

@Composable private fun SourcePicker(meeting: Meeting, close: () -> Unit) {
    val share = meeting.share
    var windowMode by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var sources by remember { mutableStateOf(listOf<DesktopSource>()) }
    var selected by remember { mutableStateOf<DesktopSource?>(null) }
    var quality by remember { mutableStateOf(share.profile) }
    var audioMode by remember {
        mutableStateOf(if (meeting.preferredShareAudio) SystemAudioMode.SYSTEM else SystemAudioMode.OFF)
    }

    LaunchedEffect(windowMode, refreshKey) {
        selected = null
        sources = runCatching { share.sources(windowMode) }.getOrDefault(emptyList())
        selected = sources.singleOrNull()
        if (!windowMode && audioMode == SystemAudioMode.WINDOW) {
            audioMode = SystemAudioMode.SYSTEM
        }
    }

    AlertDialog(
        onDismissRequest = close,
        title = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("选择共享内容")
                IconButton({ refreshKey++ }) { Symbol(Mark.Refresh, Dim, 18.dp) }
            }
        },
        text = {
            Column(Modifier.widthIn(min = 380.dp, max = 460.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    listOf(false, true).forEach { mode ->
                        FilterChip(
                            selected = windowMode == mode,
                            onClick = {
                                windowMode = mode
                                if (mode && audioMode == SystemAudioMode.SYSTEM && meeting.preferredShareAudio) {
                                    audioMode = SystemAudioMode.WINDOW
                                }
                            },
                            label = { Text(if (mode) "单个窗口" else "整个屏幕") },
                            leadingIcon = { Symbol(if (mode) Mark.Window else Mark.Monitor, size = 18.dp) }
                        )
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 220.dp)) {
                    if (sources.isEmpty()) item { Text("没有可共享的来源", Modifier.padding(vertical = 16.dp)) }
                    itemsIndexed(sources) { i, source ->
                        val label = source.title.orEmpty().ifBlank { (if (windowMode) "窗口" else "显示器") + " ${i + 1}" }
                        Row(Modifier.fillMaxWidth().clickable { selected = source }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected == source, { selected = source })
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 10.dp))

                // Device Audio Sharing Controls
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Symbol(Mark.Volume, if (audioMode != SystemAudioMode.OFF) Mint else Dim, 17.dp)
                    Text("设备音频", fontWeight = FontWeight.Medium)
                    Text(
                        if (audioMode == SystemAudioMode.OFF) "不发送电脑声音"
                        else if (audioMode == SystemAudioMode.WINDOW) "仅采集所选窗口声音"
                        else "采集系统声音并自动防回声",
                        fontSize = 12.sp,
                        color = Dim
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (windowMode) {
                        FilterChip(
                            selected = audioMode == SystemAudioMode.WINDOW,
                            onClick = { audioMode = SystemAudioMode.WINDOW },
                            label = { Text("仅该窗口音频") }
                        )
                    }
                    FilterChip(
                        selected = audioMode == SystemAudioMode.SYSTEM,
                        onClick = { audioMode = SystemAudioMode.SYSTEM },
                        label = { Text("全部设备音频") }
                    )
                    FilterChip(
                        selected = audioMode == SystemAudioMode.OFF,
                        onClick = { audioMode = SystemAudioMode.OFF },
                        label = { Text("不共享音频") }
                    )
                }

                HorizontalDivider(Modifier.padding(vertical = 10.dp))

                Text("画质 · ${quality.fps} fps")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Quality.entries.forEach { q ->
                        FilterChip(quality == q, { quality = q }, label = { Text(q.label) })
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    selected?.let { source ->
                        val idx = sources.indexOf(source).coerceAtLeast(0)
                        val label = source.title.orEmpty().ifBlank { (if (windowMode) "窗口" else "显示器") + " ${idx + 1}" }
                        close()
                        meeting.attempt {
                            share.quality(quality)
                            meeting.startShare(source.id, windowMode, label, audioMode, idx)
                        }
                    }
                },
                enabled = selected != null
            ) { Text("开始共享") }
        },
        dismissButton = { TextButton(close) { Text("取消") } }
    )
}
