package dev.runmeet

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay

internal class Person(
    val id: String,
    val name: String,
    val mic: Boolean,
    val camera: Boolean,
    val sharing: Boolean = false,
    val recording: Boolean = false,
    val speaking: Boolean = false,
    val sharingAudio: Boolean = false,
    val isHost: Boolean = false,
    val handRaised: Boolean = false,
    val canControl: Boolean = false,
    val avatar: ImageBitmap? = null,
    val screen: (@Composable () -> Unit)? = null,
    val picture: @Composable () -> Unit
)

data class ChatMessage(val sender: String?, val text: String)

internal enum class Drawer(val title: String) { People("参会成员"), Chat("会议聊天") }
internal enum class LayoutMode { Focus, Grid, Split }
internal class RoomState {
    val start = System.nanoTime()
    var drawer by mutableStateOf<Drawer?>(null)
    var pinned by mutableStateOf<String?>(null)
    var activeShareId by mutableStateOf<String?>(null)
    var expanded by mutableStateOf(false)
    var layout by mutableStateOf(LayoutMode.Focus)
    var toolbarCollapsed by mutableStateOf(false)
    var confirmLeave by mutableStateOf(false)
    var draft by mutableStateOf("")
    var read by mutableIntStateOf(0)
    fun toggle(panel: Drawer) { drawer = if (drawer == panel) null else panel }
    fun back() {
        when {
            drawer != null -> drawer = null
            expanded -> expanded = false
            pinned != null -> pinned = null
            else -> confirmLeave = true
        }
    }
}

@Composable internal fun SmallAction(icon: Mark, label: String, action: () -> Unit) {
    IconButton(action, Modifier.semantics { contentDescription = label }) { Symbol(icon) }
}

@Composable private fun Duration(start: Long) {
    fun elapsed() = (System.nanoTime() - start) / 1_000_000_000L
    var seconds by remember(start) { mutableLongStateOf(elapsed()) }
    LaunchedEffect(start) {
        while (true) { delay(1000); seconds = elapsed() }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(Modifier.size(7.dp).background(Mint, CircleShape))
        Text("%02d:%02d".format(seconds / 60, seconds % 60), color = Dim, fontSize = 14.sp)
    }
}

@Composable internal fun Room(
    state: RoomState,
    title: String,
    people: List<Person>,
    messages: List<ChatMessage>,
    status: String,
    dismiss: () -> Unit,
    toggleMic: () -> Unit,
    toggleCam: () -> Unit,
    send: (String) -> Unit,
    leave: () -> Unit,
    share: (() -> Unit)? = null,
    invite: (() -> Unit)? = null,
    sharing: Boolean = false,
    switchCam: (() -> Unit)? = null,
    quality: @Composable () -> Unit = {},
    headerExtra: @Composable () -> Unit = {},
    shareBannerText: String = "你正在共享屏幕",
    onKeyEvent: ((KeyEvent) -> Boolean)? = null,
    policy: RoomPolicy = RoomPolicy(),
    isHost: Boolean = false,
    handRaised: Boolean = false,
    onToggleHand: (() -> Unit)? = null,
    onHostAction: ((action: String, targetId: String, value: Boolean) -> Unit)? = null,
    controlRole: RemoteControlRole = RemoteControlRole.NONE,
    controllingPeerId: String? = null,
    incomingControlRequest: Pair<String, String>? = null,
    activeControllerName: String? = null,
    onRequestControl: ((String) -> Unit)? = null,
    onStopControl: ((String) -> Unit)? = null,
    onRespondControl: ((peerId: String, allow: Boolean) -> Unit)? = null,
    onRevokeControl: (() -> Unit)? = null,
    ink: MeetingInk
) {
    val me = people.first()
    val media = people.filter { it.sharing || it.camera }
    val sharers = people.filter { it.sharing }.sortedBy { it.id == "self" }
    val spotlight = media.find { it.id == policy.spotlightId && policy.spotlightId.isNotEmpty() }
    val activeShare = sharers.find { it.id == state.activeShareId } ?: sharers.firstOrNull()
    val focus = if (state.layout == LayoutMode.Grid) null else spotlight ?: media.find { it.id == state.pinned } ?: activeShare

    LaunchedEffect(sharers.map { it.id }) {
        if (sharers.isEmpty()) {
            state.activeShareId = null
        } else if (state.activeShareId == null || sharers.none { it.id == state.activeShareId }) {
            state.activeShareId = sharers.first().id
            state.pinned = null
            state.expanded = false
        }
    }
    LaunchedEffect(media.map { it.id }) {
        if (state.pinned != null && media.none { it.id == state.pinned }) {
            state.pinned = null; state.expanded = false
        }
    }
    val canDraw = media.isNotEmpty() && controlRole == RemoteControlRole.NONE && activeControllerName == null
    LaunchedEffect(canDraw) { if (!canDraw) ink.drawing = false }
    val raised = people.filter { it.handRaised }
    val drawer = state.drawer
    LaunchedEffect(messages.size, drawer) { if (drawer == Drawer.Chat) state.read = messages.size }
    BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (it.key == Key.Escape && it.type == KeyEventType.KeyDown) {
            if (activeControllerName != null && onRevokeControl != null) { onRevokeControl(); true }
            else if (ink.drawing) { ink.drawing = false; true }
            else { state.back(); true }
        } else onKeyEvent?.invoke(it) == true
    }) {
        val wide = maxWidth >= 860.dp
        val short = maxHeight < 480.dp
        val pad = if (wide) 22.dp else 10.dp
        val immersive = state.expanded && focus != null
        Column(Modifier.fillMaxSize().padding(horizontal = if (immersive) 0.dp else pad)) {
            if (!immersive) {
                Row(Modifier.fillMaxWidth().height(if (short) 48.dp else if (wide) 76.dp else 60.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (wide) {
                        Brand(true)
                        VerticalDivider(Modifier.height(22.dp), color = Color.White.copy(.16f))
                    }
                    Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = if (wide) 19.sp else 17.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (policy.locked) {
                        Row(Modifier.background(Color(0xFF3A2D54), CircleShape).padding(horizontal = 9.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Symbol(Mark.Lock, Lilac, 13.dp)
                            Text("已锁定", color = Lilac, fontSize = 12.sp)
                        }
                    }
                    if (people.any { it.recording }) Text("录制中", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    headerExtra()
                    Duration(state.start)
                    if (invite != null) TextButton(invite) { Text("分享邀请", color = Mint) }
                    TextButton({ state.layout = when (state.layout) { LayoutMode.Focus -> LayoutMode.Grid; LayoutMode.Grid -> LayoutMode.Split; LayoutMode.Split -> LayoutMode.Focus } }) {
                        Text(when (state.layout) { LayoutMode.Focus -> "布局：重点"; LayoutMode.Grid -> "布局：网格"; LayoutMode.Split -> "布局：分屏" }, color = Mint)
                    }
                    if (focus != null) SmallAction(Mark.Expand, "专注查看") { state.expanded = true; state.drawer = null }
                }
                if (status.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(Color(0xFF512935),
                        RoundedCornerShape(12.dp)).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(status, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        SmallAction(Mark.Close, "关闭提示", dismiss)
                    }
                }
                if (incomingControlRequest != null && onRespondControl != null) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(Color(0xFF2F2859),
                        RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Symbol(Mark.Cursor, Lilac, 18.dp)
                        Text("${incomingControlRequest.second} 请求远程控制你的共享画面", Modifier.weight(1f), fontSize = 13.sp)
                        Button(
                            onClick = { onRespondControl(incomingControlRequest.first, true) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) { Text("允许控制", fontSize = 12.sp) }
                        TextButton(onClick = { onRespondControl(incomingControlRequest.first, false) }) {
                            Text("拒绝", color = Dim, fontSize = 12.sp)
                        }
                    }
                }
                if (activeControllerName != null && onRevokeControl != null) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(Color(0xFF4C331A),
                        RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Symbol(Mark.Cursor, Color(0xFFFFC861), 18.dp)
                        Text("$activeControllerName 正在远程控制你的共享画面（按 Esc 可随时收回）", Modifier.weight(1f), fontSize = 13.sp)
                        Button(
                            onClick = onRevokeControl,
                            colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) { Text("收回控制", fontSize = 12.sp) }
                    }
                }
                if (sharing) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(Color(0xFF163B39),
                        RoundedCornerShape(12.dp)).padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Symbol(Mark.Monitor, Mint); Spacer(Modifier.width(10.dp))
                        Text(shareBannerText, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        quality()
                    }
                }
            }
            if (raised.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().background(Color(0xFF4B3D16), RoundedCornerShape(12.dp))
                    .clickable { state.toggle(Drawer.People) }.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Symbol(Mark.Hand, Color(0xFFFFD166), 18.dp)
                    Text("${raised.size} 人举手", color = Color(0xFFFFD166), fontSize = 13.sp)
                    Text(raised.joinToString("、") { it.name }, Modifier.weight(1f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                    Symbol(Mark.People, Dim, 16.dp)
                }
            }
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (focus == null) Gallery(people, ink) { state.pinned = it }
                    else FocusStage(
                        people = people,
                        sharers = sharers,
                        focus = focus,
                        ink = ink,
                        isSpotlight = spotlight?.id == focus.id,
                        state = state,
                        short = short,
                        immersive = immersive,
                        controlRole = controlRole,
                        controllingPeerId = controllingPeerId,
                        onRequestControl = onRequestControl,
                        onStopControl = onStopControl
                    )
                    if (canDraw) Row(Modifier.align(Alignment.CenterEnd).padding(6.dp)
                        .background(if (ink.drawing) Violet else Night.copy(.78f), CircleShape)) {
                        if (ink.hasInk) SmallAction(Mark.Trash, "清除所有批注", ink::clearAll)
                        SmallAction(if (ink.drawing) Mark.Check else Mark.Pen, if (ink.drawing) "完成批注" else "批注") {
                            ink.drawing = !ink.drawing
                        }
                    }
                    if (immersive) Box(Modifier.align(Alignment.TopEnd).padding(10.dp).background(Night.copy(.72f), CircleShape)) {
                        SmallAction(Mark.Collapse, "退出专注查看") { state.expanded = false }
                    }
                }
                if (drawer != null && wide) SidePanel(
                    Modifier.width(326.dp).fillMaxHeight(),
                    drawer, state, people, messages, send, policy, isHost, onHostAction
                )
            }
            if (!immersive && !state.toolbarCollapsed) Dock(
                me, people.size, state, toggleMic, toggleCam, share, invite, sharing,
                messages.size > state.read, wide, short, switchCam, handRaised, onToggleHand,
                shareBlocked = policy.hostOnlyShare && !isHost && !sharing
            )
            if (!immersive && state.toolbarCollapsed) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton({ state.toolbarCollapsed = false }) { Text("展开工具栏", color = Mint) }
                }
            }
        }
        if (drawer != null && !wide) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(.48f)).clickable { state.drawer = null })
            SidePanel(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(if (short) 1f else .78f),
                drawer, state, people, messages, send, policy, isHost, onHostAction
            )
        }
    }
    if (state.confirmLeave) AlertDialog(
        onDismissRequest = { state.confirmLeave = false },
        title = { Text("离开会议？") },
        text = { Text(if (sharing) "离开后将停止共享屏幕。" else "其他成员可以继续开会。") },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isHost && onHostAction != null) {
                    OutlinedButton(onClick = {
                        state.confirmLeave = false
                        onHostAction("end_meeting", "", true)
                    }) { Text("全员结束", color = Danger) }
                }
                Button(leave, colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White)) { Text("离开会议") }
            }
        },
        dismissButton = { TextButton({ state.confirmLeave = false }) { Text("返回会议") } }
    )
}

@Composable private fun AudioAvatar(person: Person, index: Int) {
    Column(Modifier.width(84.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(52.dp).then(if (person.speaking) Modifier.border(2.dp, Mint, CircleShape) else Modifier),
            contentAlignment = Alignment.Center) {
            Avatar(person.name, 44.dp, index, person.avatar)
            Box(Modifier.align(Alignment.BottomEnd).background(Night, CircleShape).padding(3.dp)) {
                Symbol(if (person.mic) Mark.Mic else Mark.MutedMic, if (person.mic) Mint else Dim, 13.dp)
            }
            if (person.handRaised) Box(Modifier.align(Alignment.TopStart).background(Night, CircleShape).padding(2.dp)) {
                Symbol(Mark.Hand, Color(0xFFFFD166), 16.dp)
            }
        }
        Text(person.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable private fun Gallery(people: List<Person>, ink: MeetingInk, pin: (String) -> Unit) {
    val (videos, audioOnly) = people.partition { it.camera }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (videos.isEmpty()) {
            val perRow = (maxWidth / 92.dp).toInt().coerceAtLeast(1)
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                audioOnly.chunked(perRow).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        line.forEach { AudioAvatar(it, people.indexOf(it)) }
                    }
                }
                if (people.size == 1) Text("等待其他成员加入", color = Dim)
            }
            return@BoxWithConstraints
        }
        val columns = when {
            videos.size == 1 || (videos.size == 2 && maxHeight > maxWidth) -> 1
            videos.size > 4 && maxWidth > maxHeight -> 3
            else -> 2
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            videos.chunked(columns).forEach { line ->
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    line.forEach { person -> key(person.id) {
                        Tile(Modifier.weight(1f).fillMaxHeight(), person, people.indexOf(person), ink,
                            select = if (videos.size == 1 || ink.drawing) null else ({ pin(person.id) }))
                    } }
                }
            }
            if (audioOnly.isNotEmpty()) Row(Modifier.align(Alignment.CenterHorizontally).horizontalScroll(rememberScrollState())) {
                audioOnly.forEach { AudioAvatar(it, people.indexOf(it)) }
            }
        }
    }
}

@Composable private fun FocusStage(
    people: List<Person>,
    sharers: List<Person>,
    focus: Person,
    ink: MeetingInk,
    isSpotlight: Boolean,
    state: RoomState,
    short: Boolean,
    immersive: Boolean,
    controlRole: RemoteControlRole,
    controllingPeerId: String?,
    onRequestControl: ((String) -> Unit)?,
    onStopControl: ((String) -> Unit)?
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!immersive && !short) {
            Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Symbol(if (focus.sharing) Mark.Monitor else Mark.User, Lilac, 19.dp)
                Text(focus.name + when {
                    isSpotlight -> " · 主持人聚焦"
                    focus.sharing && focus.sharingAudio -> " 的共享屏幕 · 含设备音频"
                    focus.sharing -> " 的共享屏幕"
                    else -> " · 已置顶"
                }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)

                if (focus.sharing && focus.id != "self" && focus.canControl && onRequestControl != null) {
                    val isTarget = controllingPeerId == focus.id
                    when {
                        isTarget && controlRole == RemoteControlRole.CONTROLLING -> {
                            Button(
                                onClick = { onStopControl?.invoke(focus.id) },
                                colors = ButtonDefaults.buttonColors(containerColor = Mint, contentColor = Ink),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Symbol(Mark.Cursor, Ink, 15.dp); Spacer(Modifier.width(5.dp))
                                Text("正在控制 · 退出", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                        isTarget && controlRole == RemoteControlRole.REQUESTING -> {
                            OutlinedButton(
                                onClick = { onStopControl?.invoke(focus.id) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("等待允许…", fontSize = 12.sp) }
                        }
                        else -> {
                            OutlinedButton(
                                onClick = { onRequestControl(focus.id) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Symbol(Mark.Cursor, Lilac, 15.dp); Spacer(Modifier.width(5.dp))
                                Text("请求控制", fontSize = 12.sp)
                            }
                        }
                    }
                }
                if (state.pinned != null && !isSpotlight) {
                    TextButton({ state.pinned = null }) { Text(if (sharers.isNotEmpty()) "返回共享" else "返回画廊") }
                }
            }
            // Multi-share switcher tabs when 2+ participants are sharing simultaneously
            if (sharers.size > 1 && !isSpotlight) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("多人共享：", color = Dim, fontSize = 12.sp)
                    sharers.forEach { s ->
                        FilterChip(
                            selected = focus.id == s.id,
                            onClick = { state.activeShareId = s.id; state.pinned = null },
                            label = { Text("${s.name} 的屏幕", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { Symbol(Mark.Monitor, size = 15.dp) }
                        )
                    }
                }
            }
        }
        key(focus.id) {
            if (focus.sharing) Row(Modifier.fillMaxWidth().weight(1f).background(Color.Black)) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    CompositionLocalProvider(LocalInk provides ink, LocalInkTarget provides focus.id) { focus.screen?.invoke() }
                }
                // In landscape the participant strip is hidden. Keep the camera off the shared pixels.
                if (short && !immersive && focus.camera) {
                    Tile(Modifier.fillMaxWidth(.2f).fillMaxHeight(), focus, people.indexOf(focus), ink, small = true)
                }
            }
            else Tile(Modifier.fillMaxWidth().weight(1f), focus, people.indexOf(focus), ink, select = if (isSpotlight) null else ({ state.pinned = null }))
        }
        if (!immersive && !short && (people.size > 1 || (focus.sharing && focus.camera))) {
            Row(Modifier.fillMaxWidth().height(84.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                people.filter { it != focus || (it.sharing && it.camera) }.sortedByDescending { it == focus }.forEach { p -> key(p.id) {
                    if (!p.camera && !p.sharing) AudioAvatar(p, people.indexOf(p))
                    else Tile(Modifier.width(138.dp).fillMaxHeight(), p, people.indexOf(p), ink, small = true, select = {
                        if (p.sharing) { state.activeShareId = p.id; state.pinned = null }
                        else if (p.camera) state.pinned = p.id
                    })
                } }
            }
        }
    }
}

@Composable private fun Tile(modifier: Modifier, person: Person, index: Int, ink: MeetingInk,
    small: Boolean = false, select: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(if (small) 12.dp else 20.dp)
    val tone = listOf(0xFF37345B, 0xFF25464C, 0xFF553D3A, 0xFF4E3147, 0xFF2B4265, 0xFF40482F)[index % 6]
    BoxWithConstraints(modifier.clip(shape).background(Brush.linearGradient(listOf(Color(tone), Panel)))
        .then(if (person.speaking) Modifier.border(2.dp, Mint, shape) else Modifier)
        .then(if (select != null && !ink.drawing) Modifier.clickable(onClick = select) else Modifier), contentAlignment = Alignment.Center) {
        val tiny = small || maxHeight < 140.dp
        val diameter = if (tiny) 36.dp else minOf(110.dp, maxWidth * .4f, maxHeight * .38f)
        if (person.sharing && person.camera) person.picture() // Ink belongs to the screen while sharing.
        else if (person.sharing) Symbol(Mark.Monitor, Lilac, 32.dp)
        else if (person.camera) CompositionLocalProvider(LocalInk provides ink, LocalInkTarget provides person.id) { person.picture() }
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(person.name, if (tiny) diameter else minOf(diameter, 76.dp), index, person.avatar)
            if (solo && !tiny) Text("等待其他成员加入", Modifier.padding(top = 18.dp), color = Dim)
        }
        Row(Modifier.align(Alignment.BottomStart).padding(if (tiny) 5.dp else 12.dp).background(Night.copy(.74f), RoundedCornerShape(9.dp))
            .padding(horizontal = 9.dp, vertical = if (tiny) 3.dp else 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(if (person.mic) Mark.Mic else Mark.MutedMic, if (person.mic) Mint else Dim, 15.dp)
            if (person.sharingAudio) {
                Spacer(Modifier.width(4.dp))
                Symbol(Mark.Volume, Mint, 14.dp)
            }
            if (person.isHost && !tiny) {
                Spacer(Modifier.width(5.dp))
                Text("主持", Modifier.background(Violet, CircleShape).padding(horizontal = 6.dp, vertical = 1.dp),
                    fontSize = 10.sp, color = Color.White)
            }
            Spacer(Modifier.width(6.dp))
            Text(person.name, fontSize = if (tiny) 12.sp else 14.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (person.handRaised) {
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp).background(Color(0xFF4B3D16), CircleShape)
                .padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Symbol(Mark.Hand, Color(0xFFFFD166), 15.dp)
                if (!tiny) { Spacer(Modifier.width(4.dp)); Text("举手", fontSize = 11.sp, color = Color(0xFFFFD166)) }
            }
        }
        if (person.recording) Text("录制中", Modifier.align(Alignment.TopStart).padding(10.dp).background(Danger, CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp), fontSize = 12.sp)
    }
}

@Composable private fun Dock(
    me: Person,
    count: Int,
    state: RoomState,
    toggleMic: () -> Unit,
    toggleCam: () -> Unit,
    share: (() -> Unit)?,
    invite: (() -> Unit)?,
    sharing: Boolean,
    unread: Boolean,
    wide: Boolean,
    short: Boolean,
    switchCam: (() -> Unit)?,
    handRaised: Boolean,
    onToggleHand: (() -> Unit)?,
    shareBlocked: Boolean
) {
    Row(Modifier.fillMaxWidth().height(if (short) 60.dp else if (wide) 100.dp else 88.dp),
        horizontalArrangement = if (wide) Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally) else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        @Composable fun Tool(icon: Mark, label: String, active: Boolean = false, badge: Boolean = false,
            danger: Boolean = false, action: () -> Unit) {
            val bg = when { danger -> Danger; active -> Lilac; else -> Panel }
            Column(Modifier.width(if (wide) 78.dp else 50.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = action)
                .semantics { contentDescription = label }.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(if (wide) 60.dp else 44.dp, 46.dp).background(bg, RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                    Symbol(icon, if (active) Ink else Color.White, 22.dp)
                    if (badge) Box(Modifier.align(Alignment.TopEnd).padding(3.dp).size(9.dp).background(Mint, CircleShape))
                }
                if (!short) Text(label, Modifier.padding(top = 4.dp), fontSize = if (wide) 13.sp else 11.sp,
                    lineHeight = 16.sp, color = if (active) Lilac else Dim, maxLines = 1)
            }
        }
        Tool(if (me.mic) Mark.Mic else Mark.MutedMic, if (me.mic) "静音" else "开麦", me.mic, action = toggleMic)
        Tool(if (me.camera) Mark.Camera else Mark.NoCamera, if (me.camera) "关视频" else "开视频", me.camera, action = toggleCam)
        if (me.camera && switchCam != null) Tool(Mark.Flip, "翻转", action = switchCam)
        if (share != null && !shareBlocked) Tool(if (sharing) Mark.Stop else Mark.Share, if (sharing) "停止共享" else "共享", sharing, action = share)
        if (onToggleHand != null) Tool(Mark.Hand, if (handRaised) "放下手" else "举手", handRaised, action = onToggleHand)
        if (invite != null) Tool(Mark.Link, "分享邀请", action = invite)
        if (wide) VerticalDivider(Modifier.height(34.dp), color = Color.White.copy(.14f))
        Tool(Mark.People, "成员 $count", state.drawer == Drawer.People) { state.toggle(Drawer.People) }
        Tool(Mark.Chat, "聊天", state.drawer == Drawer.Chat, unread) { state.toggle(Drawer.Chat) }
        Tool(Mark.Leave, "离开", danger = true) { state.confirmLeave = true }
        if (wide) TextButton({ state.toolbarCollapsed = true }) { Text("收起", color = Dim) }
    }
}

@Composable private fun SidePanel(
    modifier: Modifier,
    drawer: Drawer,
    state: RoomState,
    people: List<Person>,
    messages: List<ChatMessage>,
    send: (String) -> Unit,
    policy: RoomPolicy,
    isHost: Boolean,
    onHostAction: ((action: String, targetId: String, value: Boolean) -> Unit)?
) {
    Surface(modifier, color = Panel, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().height(62.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(drawer.title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                SmallAction(Mark.Close, "关闭${drawer.title}") { state.drawer = null }
            }
            HorizontalDivider(color = Color.White.copy(.1f))
            if (drawer == Drawer.People) {
                if (isHost && onHostAction != null) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("主持人权限", fontSize = 12.sp, color = Lilac, fontWeight = FontWeight.Medium)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = { onHostAction("mute_all", "", policy.muteLocked) },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text("全员静音", fontSize = 12.sp) }
                            FilterChip(
                                selected = policy.locked,
                                onClick = { onHostAction("lock", "", !policy.locked) },
                                label = { Text(if (policy.locked) "已锁定" else "锁定会议", fontSize = 12.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = policy.muteLocked,
                                onClick = { onHostAction("mute_lock", "", !policy.muteLocked) },
                                label = { Text("禁止开麦", fontSize = 11.sp) },
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = policy.hostOnlyShare,
                                onClick = { onHostAction("share_policy", "", !policy.hostOnlyShare) },
                                label = { Text("仅主持共享", fontSize = 11.sp) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    HorizontalDivider(color = Color.White.copy(.1f))
                }
                LazyColumn(Modifier.weight(1f)) {
                    items(people.sortedByDescending { it.handRaised }, key = { it.id }) { p ->
                        var menuOpen by remember { mutableStateOf(false) }
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (p.sharing) { state.activeShareId = p.id; state.pinned = null }
                                else if (p.camera) state.pinned = p.id
                                state.drawer = null
                            }.padding(vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Avatar(p.name, 38.dp, people.indexOf(p), p.avatar)
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                                    if (p.isHost) Text("主持", Modifier.background(Violet, CircleShape)
                                        .padding(horizontal = 6.dp, vertical = 1.dp), fontSize = 10.sp, color = Color.White)
                                }
                                val tags = listOfNotNull(
                                    if (p.handRaised) "已举手" else null,
                                    if (policy.spotlightId == p.id) "全员焦点" else null,
                                    if (p.sharing) "共享中" else null,
                                    if (p.sharingAudio) "设备音频" else null,
                                    if (p.recording) "录制中" else null
                                )
                                if (tags.isNotEmpty()) Text(tags.joinToString(" · "), color = Mint, fontSize = 11.sp)
                            }
                            Symbol(if (p.mic) Mark.Mic else Mark.MutedMic, if (p.mic) Mint else Dim, 17.dp)
                            Symbol(if (p.camera) Mark.Camera else Mark.NoCamera, Dim, 17.dp)
                            if (isHost && onHostAction != null && p.id != "self") {
                                Box {
                                    TextButton({ menuOpen = true }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                                        Text("⋯", color = Dim, fontSize = 16.sp)
                                    }
                                    DropdownMenu(menuOpen, { menuOpen = false }) {
                                        DropdownMenuItem(text = { Text("静音此人") }, onClick = {
                                            menuOpen = false; onHostAction("mute", p.id, true)
                                        })
                                        val isSpot = policy.spotlightId == p.id
                                        DropdownMenuItem(text = { Text(if (isSpot) "取消全员焦点" else "设为全员焦点") }, onClick = {
                                            menuOpen = false; onHostAction("spotlight", if (isSpot) "" else p.id, !isSpot)
                                        })
                                        if (p.sharing) {
                                            DropdownMenuItem(text = { Text("停止其共享") }, onClick = {
                                                menuOpen = false; onHostAction("stop_share", p.id, true)
                                            })
                                        }
                                        DropdownMenuItem(text = { Text("转让主持人") }, onClick = {
                                            menuOpen = false; onHostAction("transfer_host", p.id, true)
                                        })
                                        DropdownMenuItem(text = { Text("移出会议", color = Danger) }, onClick = {
                                            menuOpen = false; onHostAction("kick", p.id, true)
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
            } else Chat(state, messages, send)
        }
    }
}

@Composable private fun ColumnScope.Chat(state: RoomState, messages: List<ChatMessage>, send: (String) -> Unit) {
    val list = rememberLazyListState()
    LaunchedEffect(messages.size) { if (messages.isNotEmpty()) list.scrollToItem(messages.lastIndex) }
    if (messages.isEmpty()) Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Symbol(Mark.Chat, Lilac, 36.dp)
        Text("还没有消息", Modifier.padding(top = 12.dp), color = Dim)
    } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(messages) { message ->
            val mine = message.sender == null
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                Text(message.sender ?: "我", color = Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(message.text, Modifier.widthIn(max = 254.dp).background(if (mine) Violet else Color(0xFF303446),
                    RoundedCornerShape(14.dp)).padding(horizontal = 13.dp, vertical = 9.dp), fontSize = 15.sp)
            }
        }
    }
    fun submit() { if (state.draft.isNotBlank()) { send(state.draft.trim()); state.draft = "" } }
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(state.draft, { state.draft = it.take(1000) }, Modifier.weight(1f).onPreviewKeyEvent {
            if (it.key == Key.Enter && it.type == KeyEventType.KeyDown) { submit(); true } else false
        }, singleLine = true, placeholder = { Text("发送给所有人", fontSize = 14.sp) }, shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { submit() }))
        FilledIconButton(::submit, Modifier.semantics { contentDescription = "发送" }, enabled = state.draft.isNotBlank()) { Symbol(Mark.Send) }
    }
}
