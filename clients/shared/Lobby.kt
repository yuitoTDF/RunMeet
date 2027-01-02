package dev.runmeet

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.*

// A landscape drawn in relative coordinates so the horizon survives aspect changes.
@Composable private fun Dusk() {
    Canvas(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
        Color(0xFF252556), Color(0xFF695DB5), Color(0xFFEAA7C2), Color(0xFFFFCFAD))))) {
        val w = size.width
        val h = size.height
        repeat(46) { i ->
            val point = Offset(w * ((i * 43 + 7) % 101) / 101f, h * ((i * i * 7 + 5) % 53) / 105f)
            drawCircle(Color.White.copy(alpha = .25f + .1f * (i % 5)), (.55f + i % 3 * .3f).dp.toPx(), point)
        }
        val sun = Offset(w * .79f, h * .57f)
        drawCircle(Brush.radialGradient(listOf(Color(0xAAFFDDAC), Color.Transparent), sun, w * .32f), w * .32f, sun)
        drawCircle(Color(0xFFFFE7C9), h * .09f, sun)
        fun ridge(level: Float, rise: Float, phase: Float, color: Long) {
            val path = Path().apply {
                moveTo(0f, h)
                for (step in 0..140) {
                    val x = step / 140f
                    val y = level + rise * (x - .5f) + .055f * sin(x * 8 + phase) +
                        .022f * sin(x * 18 - phase) + .008f * sin(x * 47 + phase) + .003f * sin(x * 174)
                    lineTo(w * x, h * y)
                }
                lineTo(w, h); close()
            }
            drawPath(path, Color(color))
        }
        ridge(.63f, .18f, 4f, 0xFF9380C7)
        ridge(.71f, -.22f, 2f, 0xFF685FA9)
        ridge(.78f, .25f, 5f, 0xFF48457F)
        ridge(.9f, -.28f, 1f, 0xFF29294D)
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color(0xAA101125)), h * .54f))
    }
}

@Composable private fun DeviceToggle(enabled: Boolean, label: String, icon: Mark, inline: Boolean, action: () -> Unit) {
    val background = when {
        !enabled -> Color(0xD01C1C34)
        inline -> Color.White
        else -> Violet
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        IconButton(action, Modifier.size(if (inline) 48.dp else 52.dp).background(background, CircleShape)
            .border(1.dp, Color.White.copy(.32f), CircleShape).semantics { contentDescription = label }) {
            Symbol(icon, if (inline && enabled) Ink else Color.White, 24.dp)
        }
        if (!inline) Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable private fun Preview(nick: String, mic: Boolean, cam: Boolean, toggleMic: () -> Unit,
    toggleCam: () -> Unit, compact: Boolean, inline: Boolean, switchCam: (() -> Unit)?, avatar: ImageBitmap?, video: @Composable () -> Unit) {
    val devices: @Composable () -> Unit = {
        DeviceToggle(mic, if (mic) "静音" else "打开麦克风", if (mic) Mark.Mic else Mark.MutedMic, inline, toggleMic)
        DeviceToggle(cam, if (cam) "关闭摄像头" else "打开摄像头", if (cam) Mark.Camera else Mark.NoCamera, inline, toggleCam)
    }
    Box(Modifier.fillMaxWidth().then(if (inline) Modifier.height(158.dp) else Modifier.aspectRatio(if (compact) 1.85f else 1.56f))
        .clip(RoundedCornerShape(24.dp)).background(Night), contentAlignment = Alignment.Center) {
        if (cam) video() else {
            Dusk()
            val diameter = if (inline) 56.dp else if (compact) 72.dp else 100.dp
            Canvas(Modifier.size(diameter + 40.dp)) {
                drawCircle(Color.White.copy(.13f), size.minDimension / 2 - 8.dp.toPx())
                drawCircle(Color.White.copy(.24f), size.minDimension / 2, style = Stroke(1.dp.toPx()))
            }
            Avatar(nick, diameter, 0, avatar)
        }
        Row(Modifier.align(Alignment.TopStart).padding(14.dp).background(Color(0x880F1022), CircleShape)
            .padding(horizontal = 11.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(if (cam) Mint else Lilac, CircleShape))
            Spacer(Modifier.width(7.dp))
            Text(if (cam) "本地预览" else "摄像头已关闭", color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        }
        if (cam && switchCam != null) IconButton(switchCam, Modifier.align(Alignment.TopEnd).padding(10.dp).size(40.dp)
            .background(Color(0x990F1022), CircleShape).semantics { contentDescription = "切换前后摄像头" }) {
            Symbol(Mark.Flip, Color.White, 22.dp)
        }
        if (inline) Column(Modifier.align(Alignment.CenterEnd).padding(end = 10.dp, top = if (cam && switchCam != null) 40.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { devices() }
        Row(Modifier.align(Alignment.BottomStart).padding(end = if (inline) 64.dp else 0.dp).padding(if (inline) 10.dp else 16.dp).background(Color(0x990F1022), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Symbol(if (mic) Mark.Mic else Mark.MutedMic, if (mic) Mint else Color.White, 16.dp)
            Spacer(Modifier.width(6.dp))
            Text(nick.ifBlank { "我" }, color = Color.White, fontSize = 14.sp, lineHeight = 18.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (!inline) Row(Modifier.fillMaxWidth().padding(top = if (compact) 14.dp else 24.dp),
        horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally)) {
        devices()
    }
}

@Composable internal fun Lobby(nick: String, setNick: (String) -> Unit, invite: String, setInvite: (String) -> Unit,
    qrLabel: String, qr: () -> Unit, mic: Boolean, cam: Boolean, toggleMic: () -> Unit, toggleCam: () -> Unit,
    status: String, connecting: Boolean, cancel: () -> Unit, join: () -> Unit,
    switchCam: (() -> Unit)? = null, headerExtra: @Composable () -> Unit = {}, avatar: ImageBitmap? = null, video: @Composable () -> Unit) {
    var help by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 800.dp
        val inline = compact && maxHeight < 730.dp
        val gap = if (compact) 20.dp else 44.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = gap)
            .heightIn(min = maxHeight), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = 1200.dp).fillMaxWidth().height(if (compact) 68.dp else 96.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Brand(compact)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    headerExtra()
                    TextButton({ help = true }) {
                        Symbol(Mark.Help, MaterialTheme.colorScheme.onSurfaceVariant, 18.dp); Spacer(Modifier.width(6.dp)); Text("入会帮助", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            val preview: @Composable () -> Unit = { Preview(nick, mic, cam, toggleMic, toggleCam, compact, inline, switchCam, avatar, video) }
            val form: @Composable () -> Unit = {
                JoinForm(nick, setNick, invite, setInvite, qrLabel, qr, status, connecting, cancel, join, compact)
            }
            if (compact) {
                Column(Modifier.widthIn(max = 460.dp).fillMaxWidth()) {
                    preview()
                    Spacer(Modifier.height(20.dp))
                    form()
                }
            } else {
                Row(Modifier.widthIn(max = 1080.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(56.dp)) {
                    Column(Modifier.weight(1.5f)) { preview() }
                    Column(Modifier.weight(1f)) { form() }
                }
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.padding(vertical = if (compact) 18.dp else 32.dp), verticalAlignment = Alignment.CenterVertically) {
                Symbol(Mark.Shield, MaterialTheme.colorScheme.onSurfaceVariant, 16.dp); Spacer(Modifier.width(6.dp))
                Text("入会前，仅你自己能看到预览", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (help) AlertDialog(onDismissRequest = { help = false }, title = { Text("如何加入会议？") },
        text = { Text("请向组织者索取会议邀请或二维码。粘贴完整邀请或选择「$qrLabel」，确认服务器地址，填写参会姓名。\n\n麦克风和摄像头默认关闭，可在预览区调整。若邀请失效，请联系组织者获取新邀请。") },
        confirmButton = { TextButton({ help = false }) { Text("知道了") } })
}

@Composable private fun JoinForm(nick: String, setNick: (String) -> Unit, invite: String, setInvite: (String) -> Unit,
    qrLabel: String, qr: () -> Unit, status: String, connecting: Boolean, cancel: () -> Unit, join: () -> Unit, compact: Boolean) {
    val address = remember(invite) { invitationAddress(invite) }
    val inviteErr = remember(invite) { invitationError(invite) }
    val invalid = inviteErr != null
    var localHint by remember { mutableStateOf("") }
    val shape = RoundedCornerShape(15.dp)
    Text("准备入会", fontSize = if (compact) 24.sp else 32.sp, lineHeight = if (compact) 32.sp else 44.sp,
        fontWeight = FontWeight.Bold)
    if (!compact) Text("确认你的显示名称和会议邀请", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
    Spacer(Modifier.height(if (compact) 14.dp else 28.dp))
    OutlinedTextField(nick, { setNick(it.take(24)); localHint = "" }, Modifier.fillMaxWidth(), enabled = !connecting, singleLine = true,
        label = { Text("显示名称") }, leadingIcon = { Symbol(Mark.User) }, placeholder = { Text("其他人将看到这个名字") },
        keyboardOptions = KeyboardOptions(imeAction = if (address != null) ImeAction.Done else ImeAction.Next), shape = shape)
    Spacer(Modifier.height(14.dp))
    OutlinedTextField(invite, { setInvite(it); localHint = "" }, Modifier.fillMaxWidth(), enabled = !connecting,
        singleLine = true, isError = invalid,
        label = { Text("会议邀请") },
        placeholder = { Text("粘贴 https://runmeet.stream/#runmeet://… 或 runmeet://…") },
        leadingIcon = { Symbol(Mark.Link) },
        trailingIcon = if (invite.isBlank() || connecting) null else {{
            IconButton({ setInvite(""); localHint = "" }, Modifier.semantics { contentDescription = "清空邀请" }) { Symbol(Mark.Close) }
        }},
        shape = shape, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done))
    if (address != null) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp).background(if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFF2A2B4A) else Color(0xFFECEBFF), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Symbol(Mark.Shield, Violet, 18.dp)
            Text("已识别会议服务器：$address", fontSize = 13.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val errText = inviteErr ?: localHint.ifBlank { if (!connecting) status else "" }
    if (errText.isNotBlank()) Text(errText, color = Danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
    Spacer(Modifier.height(if (compact) 18.dp else 26.dp))
    Button({
        when {
            nick.isBlank() -> localHint = "请先填写你的显示名称"
            invite.isBlank() -> localHint = "请先粘贴完整的会议邀请链接或扫描二维码"
            address == null -> localHint = inviteErr ?: "邀请链接格式无效，请核对后重试"
            else -> { localHint = ""; join() }
        }
    }, Modifier.fillMaxWidth().height(54.dp), enabled = !connecting, shape = shape,
        colors = ButtonDefaults.buttonColors(disabledContainerColor = if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFF2A2B4A) else Color(0xFFE3E2F6), disabledContentColor = if (MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFF8C89B3) else Color(0xFF67618E))) {
        if (connecting) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(if (connecting) "  正在连接…" else "加入会议", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        if (!connecting) { Spacer(Modifier.width(10.dp)); Symbol(Mark.Arrow) }
    }
    Spacer(Modifier.height(10.dp))
    OutlinedButton(if (connecting) cancel else qr, Modifier.fillMaxWidth().height(50.dp), shape = shape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(.6f))) {
        Symbol(if (connecting) Mark.Close else Mark.QR, size = 20.dp); Spacer(Modifier.width(8.dp))
        Text(if (connecting) "取消连接" else qrLabel, fontSize = 15.sp)
    }
}
