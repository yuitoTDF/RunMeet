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

internal class Person(val id: String, val name: String, val mic: Boolean, val camera: Boolean,
    val sharing: Boolean = false, val recording: Boolean = false, val picture: @Composable () -> Unit)

data class ChatMessage(val sender: String?, val text: String)

internal enum class Drawer(val title: String) { People("参会成员"), Chat("会议聊天") }
internal enum class LayoutMode { Focus, Grid, Split }
internal class RoomState {
    val start = System.nanoTime()
    var drawer by mutableStateOf<Drawer?>(null)
    var pinned by mutableStateOf<String?>(null)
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

@Composable internal fun Room(state: RoomState, title: String, people: List<Person>, messages: List<ChatMessage>,
    status: String, dismiss: () -> Unit, toggleMic: () -> Unit, toggleCam: () -> Unit,
    send: (String) -> Unit, leave: () -> Unit, share: (() -> Unit)? = null,
    invite: (() -> Unit)? = null, sharing: Boolean = false, switchCam: (() -> Unit)? = null, quality: @Composable () -> Unit = {}) {
    val me = people.first()
    val presented = people.firstOrNull { it.sharing }
    val focus = if (state.layout == LayoutMode.Grid) null else people.find { it.id == state.pinned } ?: presented
    LaunchedEffect(presented?.id) { state.pinned = null; state.expanded = false }
    LaunchedEffect(people.map { it.id }) {
        if (state.pinned != null && people.none { it.id == state.pinned }) {
            state.pinned = null; state.expanded = false
        }
    }
    val drawer = state.drawer
    LaunchedEffect(messages.size, drawer) { if (drawer == Drawer.Chat) state.read = messages.size }
    BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (it.key == Key.Escape && it.type == KeyEventType.KeyDown) { state.back(); true } else false
    }) {
        val wide = maxWidth >= 860.dp
        val short = maxHeight < 480.dp
        val pad = if (wide) 22.dp else 10.dp
        val immersive = state.expanded && focus != null
        Column(Modifier.fillMaxSize().padding(horizontal = if (immersive) 0.dp else pad)) {
            if (!immersive) {
                Row(Modifier.fillMaxWidth().height(if (short) 48.dp else if (wide) 76.dp else 60.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (wide) {
                        Brand(true)
                        VerticalDivider(Modifier.height(22.dp), color = Color.White.copy(.16f))
                    }
                    Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = if (wide) 19.sp else 17.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (people.any { it.recording }) Text("录制中", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    Duration(state.start)
                    if (invite != null) TextButton(invite) { Text("分享邀请", color = Mint) }
                    TextButton({ state.layout = when (state.layout) { LayoutMode.Focus -> LayoutMode.Grid; LayoutMode.Grid -> LayoutMode.Split; LayoutMode.Split -> LayoutMode.Focus } }) {
                        Text(when (state.layout) { LayoutMode.Focus -> "布局：重点"; LayoutMode.Grid -> "布局：网格"; LayoutMode.Split -> "布局：分屏" }, color = Mint)
                    }
                    if (focus != null) SmallAction(Mark.Expand, "专注查看") { state.expanded = true; state.drawer = null }
                }
                if (sharing || status.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(if (status.isEmpty()) Color(0xFF163B39) else Color(0xFF512935),
                        RoundedCornerShape(12.dp)).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (status.isEmpty()) { Symbol(Mark.Monitor, Mint); Spacer(Modifier.width(10.dp)) }
                        Text(status.ifEmpty { "你正在共享屏幕" }, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (status.isNotEmpty()) SmallAction(Mark.Close, "关闭提示", dismiss) else quality()
                    }
                }
            }
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (focus == null) Gallery(people) { state.pinned = it }
                    else FocusStage(people, focus, state, short, immersive)
                    if (immersive) Box(Modifier.align(Alignment.TopEnd).padding(10.dp).background(Night.copy(.72f), CircleShape)) {
                        SmallAction(Mark.Collapse, "退出专注查看") { state.expanded = false }
                    }
                }
                if (drawer != null && wide) SidePanel(Modifier.width(314.dp).fillMaxHeight(), drawer, state, people, messages, send)
            }
            if (!immersive && !state.toolbarCollapsed) Dock(me, people.size, state, toggleMic, toggleCam, share, invite, sharing, messages.size > state.read, wide, short, switchCam)
            if (!immersive && state.toolbarCollapsed) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton({ state.toolbarCollapsed = false }) { Text("展开工具栏", color = Mint) }
                }
            }
        }
        if (drawer != null && !wide) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(.48f)).clickable { state.drawer = null })
            SidePanel(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(if (short) 1f else .78f),
                drawer, state, people, messages, send)
        }
    }
    if (state.confirmLeave) AlertDialog(onDismissRequest = { state.confirmLeave = false },
        title = { Text("离开会议？") }, text = { Text(if (sharing) "离开后将停止共享屏幕。" else "其他成员可以继续开会。") },
        confirmButton = { Button(leave, colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White)) { Text("离开会议") } },
        dismissButton = { TextButton({ state.confirmLeave = false }) { Text("返回会议") } })
}

@Composable private fun Gallery(people: List<Person>, pin: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = when {
            people.size == 1 || (people.size == 2 && maxHeight > maxWidth) -> 1
            people.size > 4 && maxWidth > maxHeight -> 3
            else -> 2
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            people.chunked(columns).forEach { line ->
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    line.forEach { person -> key(person.id) {
                        Tile(Modifier.weight(1f).fillMaxHeight(), person, people.indexOf(person),
                            solo = people.size == 1, select = if (people.size == 1) null else ({ pin(person.id) }))
                    } }
                }
            }
        }
    }
}

@Composable private fun FocusStage(people: List<Person>, focus: Person, state: RoomState, short: Boolean, immersive: Boolean) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!immersive && !short) Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(if (focus.sharing) Mark.Monitor else Mark.User, Lilac, 19.dp)
            Text(focus.name + if (focus.sharing) " 的共享屏幕" else " · 已置顶", Modifier.padding(start = 8.dp).weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
            if (state.pinned != null) TextButton({ state.pinned = null }) { Text(if (people.any { it.sharing }) "返回共享" else "返回画廊") }
        }
        key(focus.id) {
            if (focus.sharing) Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black), contentAlignment = Alignment.Center) { focus.picture() }
            else Tile(Modifier.fillMaxWidth().weight(1f), focus, people.indexOf(focus), select = { state.pinned = null })
        }
        if (!immersive && !short) {
            Row(Modifier.fillMaxWidth().height(84.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                people.filter { it != focus }.forEach { p -> key(p.id) {
                    Tile(Modifier.width(138.dp).fillMaxHeight(), p, people.indexOf(p), small = true, select = { state.pinned = p.id })
                } }
            }
        }
    }
}

@Composable private fun Tile(modifier: Modifier, person: Person, index: Int, solo: Boolean = false,
    small: Boolean = false, select: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(if (small) 12.dp else 20.dp)
    val tone = listOf(0xFF37345B, 0xFF25464C, 0xFF553D3A, 0xFF4E3147, 0xFF2B4265, 0xFF40482F)[index % 6]
    BoxWithConstraints(modifier.clip(shape).background(Brush.linearGradient(listOf(Color(tone), Panel)))
        .then(if (select != null) Modifier.clickable(onClick = select) else Modifier), contentAlignment = Alignment.Center) {
        val tiny = small || maxHeight < 140.dp
        val diameter = if (tiny) 36.dp else minOf(110.dp, maxWidth * .4f, maxHeight * .38f)
        if (person.sharing) Symbol(Mark.Monitor, Lilac, 32.dp)
        else if (person.camera) person.picture()
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(person.name, if (tiny) diameter else minOf(diameter, 76.dp), index)
            if (solo && !tiny) Text("等待其他成员加入", Modifier.padding(top = 18.dp), color = Dim)
        }
        Row(Modifier.align(Alignment.BottomStart).padding(if (tiny) 5.dp else 12.dp).background(Night.copy(.74f), RoundedCornerShape(9.dp))
            .padding(horizontal = 9.dp, vertical = if (tiny) 3.dp else 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(if (person.mic) Mark.Mic else Mark.MutedMic, if (person.mic) Mint else Dim, 15.dp)
            Spacer(Modifier.width(6.dp))
            Text(person.name, fontSize = if (tiny) 12.sp else 14.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (person.recording) Text("录制中", Modifier.align(Alignment.TopStart).padding(10.dp).background(Danger, CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp), fontSize = 12.sp)
    }
}

@Composable private fun Dock(me: Person, count: Int, state: RoomState, toggleMic: () -> Unit, toggleCam: () -> Unit,
    share: (() -> Unit)?, invite: (() -> Unit)?, sharing: Boolean, unread: Boolean, wide: Boolean, short: Boolean, switchCam: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().height(if (short) 60.dp else if (wide) 100.dp else 88.dp),
        horizontalArrangement = if (wide) Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally) else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        @Composable fun Tool(icon: Mark, label: String, active: Boolean = false, badge: Boolean = false,
            danger: Boolean = false, action: () -> Unit) {
            val bg = when { danger -> Danger; active -> Lilac; else -> Panel }
            Column(Modifier.width(if (wide) 84.dp else 54.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = action)
                .semantics { contentDescription = label }.padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(if (wide) 64.dp else 48.dp, 48.dp).background(bg, RoundedCornerShape(17.dp)), contentAlignment = Alignment.Center) {
                    Symbol(icon, if (active) Ink else Color.White, 24.dp)
                    if (badge) Box(Modifier.align(Alignment.TopEnd).padding(3.dp).size(9.dp).background(Mint, CircleShape))
                }
                if (!short) Text(label, Modifier.padding(top = 4.dp), fontSize = if (wide) 13.sp else 12.sp,
                    lineHeight = 17.sp, color = if (active) Lilac else Dim, maxLines = 1)
            }
        }
        Tool(if (me.mic) Mark.Mic else Mark.MutedMic, if (me.mic) "静音" else "开麦", me.mic, action = toggleMic)
        Tool(if (me.camera) Mark.Camera else Mark.NoCamera, if (me.camera) "关视频" else "开视频", me.camera, action = toggleCam)
        if (me.camera && switchCam != null) Tool(Mark.Flip, "翻转", action = switchCam)
        if (share != null) Tool(if (sharing) Mark.Stop else Mark.Share, if (sharing) "停止共享" else "共享", sharing, action = share)
        if (invite != null) Tool(Mark.Link, "分享邀请", action = invite)
        if (wide) VerticalDivider(Modifier.height(34.dp), color = Color.White.copy(.14f))
        Tool(Mark.People, "成员 $count", state.drawer == Drawer.People) { state.toggle(Drawer.People) }
        Tool(Mark.Chat, "聊天", state.drawer == Drawer.Chat, unread) { state.toggle(Drawer.Chat) }
        Tool(Mark.Leave, "离开", danger = true) { state.confirmLeave = true }
        if (wide) TextButton({ state.toolbarCollapsed = true }) { Text("收起", color = Dim) }
    }
}

@Composable private fun SidePanel(modifier: Modifier, drawer: Drawer, state: RoomState, people: List<Person>,
    messages: List<ChatMessage>, send: (String) -> Unit) {
    Surface(modifier, color = Panel, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().height(62.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(drawer.title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                SmallAction(Mark.Close, "关闭${drawer.title}") { state.drawer = null }
            }
            HorizontalDivider(color = Color.White.copy(.1f))
            if (drawer == Drawer.People) LazyColumn {
                items(people, key = { it.id }) { p ->
                    Row(Modifier.fillMaxWidth().clickable { state.pinned = p.id; state.drawer = null }.padding(vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Avatar(p.name, 40.dp, people.indexOf(p))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (p.sharing || p.recording) Text(listOfNotNull(if (p.sharing) "共享中" else null,
                                if (p.recording) "录制中" else null).joinToString(" · "), color = Mint, fontSize = 12.sp)
                        }
                        Symbol(if (p.mic) Mark.Mic else Mark.MutedMic, if (p.mic) Mint else Dim, 18.dp)
                        Symbol(if (p.camera) Mark.Camera else Mark.NoCamera, Dim, 18.dp)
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
