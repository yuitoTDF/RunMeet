package dev.runmeet

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HomeDashboard(
    nick: String,
    setNick: (String) -> Unit,
    servers: List<SavedServer>,
    onSaveServer: (SavedServer) -> Unit,
    onDeleteServer: (String) -> Unit,
    history: List<MeetingRecord>,
    onDeleteHistory: (String) -> Unit,
    onClearHistory: () -> Unit,
    update: UpdateInfo?,
    onDismissUpdate: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onOpenJoin: (prefillInvite: String) -> Unit,
    onJoinDirectly: (invite: String, adminKey: String?) -> Unit,
    status: String,
    onClearStatus: () -> Unit,
    onDirectUpdate: ((UpdateInfo) -> Unit)? = null,
    updateProgress: Float? = null,
    updateStage: String = "",
    onCheckUpdate: (() -> Unit)? = null,
    avatar: ImageBitmap? = null,
    onPickAvatar: (() -> Unit)? = null,
    onClearAvatar: (() -> Unit)? = null,
    headerExtra: @Composable () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val statuses = remember { mutableStateMapOf<String, ServerStatus>() }
    val busyServers = remember { mutableStateMapOf<String, Boolean>() }
    val serverErrors = remember { mutableStateMapOf<String, String>() }
    var editingServer by remember { mutableStateOf<SavedServer?>(null) }
    var showAddServer by remember { mutableStateOf(false) }
    var startDialogServer by remember { mutableStateOf<SavedServer?>(null) }
    var addressDialogServer by remember { mutableStateOf<SavedServer?>(null) }
    var toast by remember { mutableStateOf("") }

    fun refreshServer(server: SavedServer) {
        busyServers[server.id] = true
        serverErrors.remove(server.id)
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { ServerAdmin.fetchStatus(server) } }
                .onSuccess { st ->
                    statuses[server.id] = st
                    if (server.certPin.isBlank() && st.certPin.isNotBlank()) {
                        onSaveServer(server.copy(certPin = st.certPin))
                    }
                }
                .onFailure { e -> serverErrors[server.id] = e.message ?: "无法连接服务端" }
            busyServers[server.id] = false
        }
    }

    LaunchedEffect(servers.map { it.id }) {
        servers.forEach { if (statuses[it.id] == null && busyServers[it.id] != true) refreshServer(it) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 860.dp
        val narrow = maxWidth < 430.dp
        val pad = if (compact) 18.dp else 40.dp
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = pad, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(Modifier.widthIn(max = 1140.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                // Header
                Row(Modifier.fillMaxWidth().height(if (compact) 58.dp else 72.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Brand(compact)
                        Text("v$APP_VERSION", Modifier.background(Color(0xFFECEBFF), CircleShape)
                            .padding(horizontal = 9.dp, vertical = 3.dp), fontSize = 12.sp, color = Violet, fontWeight = FontWeight.Medium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (onCheckUpdate != null) {
                            if (narrow) IconButton(onCheckUpdate, enabled = updateStage.isBlank()) {
                                Symbol(Mark.Refresh, Muted, 19.dp)
                            } else TextButton(onCheckUpdate, enabled = updateStage.isBlank()) {
                                Symbol(Mark.Refresh, Muted, 16.dp); Spacer(Modifier.width(5.dp))
                                Text("检查更新", color = Muted)
                            }
                        }
                        headerExtra()
                        if (onPickAvatar != null) {
                            var avatarMenu by remember { mutableStateOf(false) }
                            Box {
                                Box(Modifier.clip(CircleShape).clickable { avatarMenu = true }) {
                                    Avatar(nick.ifBlank { "我" }, 38.dp, 0, avatar)
                                }
                                DropdownMenu(avatarMenu, { avatarMenu = false }) {
                                    DropdownMenuItem(text = { Text("更换头像") }, onClick = { avatarMenu = false; onPickAvatar() })
                                    if (avatar != null && onClearAvatar != null) {
                                        DropdownMenuItem(text = { Text("移除头像") }, onClick = { avatarMenu = false; onClearAvatar() })
                                    }
                                }
                            }
                        }
                    }
                }

                // Update banner
                if (update != null || updateStage.isNotBlank()) {
                    val updating = updateStage.isNotBlank()
                    Column(
                        Modifier.fillMaxWidth().background(Color(0xFFECEBFF), RoundedCornerShape(16.dp))
                            .border(1.dp, Violet.copy(.28f), RoundedCornerShape(16.dp))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (updating) "正在更新 RunMeet" else "发现新版本 v${update?.latestVersion.orEmpty()}",
                                    fontWeight = FontWeight.SemiBold, color = Ink, fontSize = 15.sp
                                )
                                Text(
                                    if (updating) updateStage
                                    else if (onDirectUpdate != null) "当前版本 v$APP_VERSION，支持应用内一键下载校验并重启更新"
                                    else "当前版本 v$APP_VERSION，请前往发布页下载新版本安装包",
                                    color = Muted, fontSize = 13.sp
                                )
                            }
                            if (!updating && update != null) {
                                if (onDirectUpdate != null) {
                                    Button({ onDirectUpdate(update) }, shape = RoundedCornerShape(10.dp)) { Text("立即更新") }
                                    OutlinedButton({ onOpenUrl(update.releaseUrl) }, shape = RoundedCornerShape(10.dp)) { Text("详情") }
                                } else {
                                    Button({ onOpenUrl(update.releaseUrl) }, shape = RoundedCornerShape(10.dp)) { Text("前往下载") }
                                }
                                SmallAction(Mark.Close, "忽略更新", onDismissUpdate)
                            }
                        }
                        if (updating) {
                            if (updateProgress != null) {
                                LinearProgressIndicator(
                                    progress = { updateProgress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape)
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape))
                            }
                        }
                    }
                }

                // Error / Toast banner
                val bannerMsg = status.ifBlank { toast }
                if (bannerMsg.isNotBlank()) {
                    Row(
                        Modifier.fillMaxWidth().background(if (status.isNotBlank()) Color(0xFFFFEDF0) else Color(0xFFE7F8F1), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(bannerMsg, Modifier.weight(1f), color = if (status.isNotBlank()) Danger else Ink, fontSize = 13.sp)
                        SmallAction(Mark.Close, "关闭提示") { onClearStatus(); toast = "" }
                    }
                }

                // Quick action cards
                val quickCards: @Composable () -> Unit = {
                    val cardMod = if (compact) Modifier.fillMaxWidth() else Modifier.weight(1f)
                    if (compact) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ActionCard(cardMod, "发起会议", "通过已保存服务端快速开会并担任主持人", Mark.Plus, primary = true) {
                                val first = servers.firstOrNull()
                                if (first == null) showAddServer = true else startDialogServer = first
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                ActionCard(Modifier.weight(1f), "加入会议", "粘贴邀请或扫码入会", Mark.Link, primary = false) { onOpenJoin("") }
                                ActionCard(Modifier.weight(1f), "添加服务端", "保存地址与管理密钥", Mark.Server, primary = false) { showAddServer = true }
                            }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            ActionCard(Modifier.weight(1f), "发起会议", "从客户端直接开会并自动获得主持人权限", Mark.Plus, primary = true) {
                                val first = servers.firstOrNull()
                                if (first == null) showAddServer = true else startDialogServer = first
                            }
                            ActionCard(Modifier.weight(1f), "加入会议", "通过邀请链接、二维码或历史记录入会", Mark.Link, primary = false) { onOpenJoin("") }
                            ActionCard(Modifier.weight(1f), "添加服务端", "保存自托管服务端地址与管理密钥", Mark.Server, primary = false) { showAddServer = true }
                        }
                    }
                }
                quickCards()

                // Main Content: Meeting History + Saved Servers
                val historySection: @Composable (Modifier) -> Unit = { mod ->
                    Surface(mod, color = Color.White, shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, Color(0xFFE4E6F2))) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Symbol(Mark.History, Violet, 20.dp)
                                    Text("会议记录", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                                }
                                if (history.isNotEmpty()) {
                                    TextButton(onClearHistory) { Text("清空", color = Muted, fontSize = 13.sp) }
                                }
                            }
                            if (history.isEmpty()) {
                                Text("暂无会议记录。发起或加入会议后，主题、时长和服务器会自动记录在这里。",
                                    color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 14.dp))
                            } else {
                                history.take(10).forEach { rec ->
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                            .background(Paper).padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(rec.title, fontWeight = FontWeight.Medium, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                if (rec.hosted) {
                                                    Text("主持", Modifier.background(Color(0xFFECEBFF), CircleShape)
                                                        .padding(horizontal = 7.dp, vertical = 1.dp), fontSize = 11.sp, color = Violet)
                                                }
                                            }
                                            Text(
                                                listOfNotNull(
                                                    rec.serverAddress.takeIf { it.isNotBlank() },
                                                    formatTimestamp(rec.startedAt).takeIf { it.isNotBlank() },
                                                    formatDuration(rec.durationSec)
                                                ).joinToString(" · "),
                                                color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (rec.invite.isNotBlank()) {
                                            TextButton({ onOpenJoin(rec.invite) }) { Text("加入", fontSize = 13.sp) }
                                        }
                                        IconButton({ onDeleteHistory(rec.id) }, Modifier.size(32.dp)) {
                                            Symbol(Mark.Trash, Muted, 16.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val serversSection: @Composable (Modifier) -> Unit = { mod ->
                    Surface(mod, color = Color.White, shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, Color(0xFFE4E6F2))) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Symbol(Mark.Server, Violet, 20.dp)
                                    Text("我的服务端", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                                }
                                TextButton({ showAddServer = true }) {
                                    Symbol(Mark.Plus, Violet, 16.dp); Spacer(Modifier.width(4.dp)); Text("添加", fontSize = 13.sp)
                                }
                            }
                            if (servers.isEmpty()) {
                                Text("保存自托管服务端的地址与管理密钥后，可直接在客户端发起、查看和结束会议，无需打开网页管理台。",
                                    color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 14.dp))
                            } else {
                                servers.forEach { server ->
                                    val st = statuses[server.id]
                                    val busy = busyServers[server.id] == true
                                    val err = serverErrors[server.id]
                                    Column(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                            .background(Paper).padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(server.label.ifBlank { server.address }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(server.address, color = Muted, fontSize = 12.sp)
                                            }
                                            if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                            else IconButton({ refreshServer(server) }, Modifier.size(32.dp)) { Symbol(Mark.Refresh, Muted, 16.dp) }
                                            TextButton({ editingServer = server }) { Text("编辑", fontSize = 12.sp) }
                                        }
                                        if (err != null) {
                                            Text(err, color = Danger, fontSize = 12.sp)
                                        } else if (st != null) {
                                            if (st.running) {
                                                Text("进行中：${st.title} · ${st.names.size} 人在线", color = Violet, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Button(
                                                        onClick = {
                                                            if (nick.isBlank()) onOpenJoin(st.url)
                                                            else onJoinDirectly(st.url, server.adminKey)
                                                        },
                                                        shape = RoundedCornerShape(10.dp),
                                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                                    ) { Text("主持入会", fontSize = 13.sp) }
                                                    OutlinedButton(
                                                        onClick = { onCopyText(st.url); toast = "已复制会议邀请链接" },
                                                        shape = RoundedCornerShape(10.dp),
                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                                    ) { Text("复制邀请", fontSize = 13.sp) }
                                                    TextButton(
                                                        onClick = {
                                                            busyServers[server.id] = true
                                                            scope.launch {
                                                                runCatching { withContext(Dispatchers.IO) { ServerAdmin.endMeeting(server, st.id) } }
                                                                    .onSuccess { statuses[server.id] = it; toast = "已结束会议" }
                                                                    .onFailure { serverErrors[server.id] = it.message ?: "结束失败" }
                                                                busyServers[server.id] = false
                                                            }
                                                        },
                                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                                    ) { Text("结束", color = Danger, fontSize = 13.sp) }
                                                }
                                            } else {
                                                Text(
                                                    if (st.address.isBlank()) "空闲 · 尚未配置公网地址" else "空闲 · 可发起会议",
                                                    color = Muted, fontSize = 12.sp
                                                )
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    if (st.address.isBlank()) {
                                                        Button(
                                                            onClick = { addressDialogServer = server },
                                                            shape = RoundedCornerShape(10.dp),
                                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                                        ) { Text("配置公网地址", fontSize = 13.sp) }
                                                    } else {
                                                        Button(
                                                            onClick = { startDialogServer = server },
                                                            shape = RoundedCornerShape(10.dp),
                                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                                        ) { Text("发起会议", fontSize = 13.sp) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (compact) {
                    serversSection(Modifier.fillMaxWidth())
                    historySection(Modifier.fillMaxWidth())
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.Top) {
                        historySection(Modifier.weight(1.1f))
                        serversSection(Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showAddServer || editingServer != null) {
        ServerEditorDialog(
            initial = editingServer,
            onDismiss = { showAddServer = false; editingServer = null },
            onSave = { saved ->
                onSaveServer(saved)
                showAddServer = false; editingServer = null
                refreshServer(saved)
            },
            onDelete = editingServer?.let { target ->
                {
                    onDeleteServer(target.id)
                    statuses.remove(target.id)
                    editingServer = null
                }
            }
        )
    }

    startDialogServer?.let { initialServer ->
        StartMeetingDialog(
            servers = servers,
            initial = initialServer,
            nick = nick,
            setNick = setNick,
            onDismiss = { startDialogServer = null },
            onStart = { server, meetingTitle, autoJoin ->
                startDialogServer = null
                busyServers[server.id] = true
                serverErrors.remove(server.id)
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { ServerAdmin.startMeeting(server, meetingTitle) } }
                        .onSuccess { st ->
                            statuses[server.id] = st
                            if (server.certPin.isBlank() && st.certPin.isNotBlank()) {
                                onSaveServer(server.copy(certPin = st.certPin))
                            }
                            onCopyText(st.url)
                            toast = "会议已创建，邀请链接已复制到剪贴板"
                            if (autoJoin) onJoinDirectly(st.url, server.adminKey)
                        }
                        .onFailure { e -> serverErrors[server.id] = e.message ?: "发起会议失败" }
                    busyServers[server.id] = false
                }
            }
        )
    }

    addressDialogServer?.let { server ->
        var pubAddr by remember(server) { mutableStateOf(server.address) }
        AlertDialog(
            onDismissRequest = { addressDialogServer = null },
            title = { Text("配置服务端公网地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("请输入参会者连接使用的公网 IPv4:端口（如 203.0.113.10:8443）", fontSize = 13.sp, color = Muted)
                    OutlinedTextField(pubAddr, { pubAddr = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("公网地址") })
                }
            },
            confirmButton = {
                Button(onClick = {
                    val target = server
                    addressDialogServer = null
                    busyServers[target.id] = true
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { ServerAdmin.setAddress(target, pubAddr) } }
                            .onSuccess { st ->
                                statuses[target.id] = st
                                onSaveServer(target.copy(certPin = st.certPin))
                                toast = "公网地址已保存，现在可以发起会议"
                            }
                            .onFailure { serverErrors[target.id] = it.message ?: "保存公网地址失败" }
                        busyServers[target.id] = false
                    }
                }, enabled = pubAddr.isNotBlank()) { Text("保存") }
            },
            dismissButton = { TextButton({ addressDialogServer = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun ActionCard(modifier: Modifier, title: String, subtitle: String, icon: Mark, primary: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(20.dp)).clickable(onClick = onClick),
        color = if (primary) Violet else Color.White,
        contentColor = if (primary) Color.White else Ink,
        shape = RoundedCornerShape(20.dp),
        border = if (primary) null else BorderStroke(1.dp, Color(0xFFE4E6F2))
    ) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(
                Modifier.size(44.dp).background(if (primary) Color.White.copy(.18f) else Color(0xFFECEBFF), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) { Symbol(icon, if (primary) Color.White else Violet, 22.dp) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(subtitle, fontSize = 12.sp, color = if (primary) Color.White.copy(.82f) else Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ServerEditorDialog(
    initial: SavedServer?,
    onDismiss: () -> Unit,
    onSave: (SavedServer) -> Unit,
    onDelete: (() -> Unit)?
) {
    var label by remember(initial) { mutableStateOf(initial?.label.orEmpty()) }
    var address by remember(initial) { mutableStateOf(initial?.address.orEmpty()) }
    var adminKey by remember(initial) { mutableStateOf(initial?.adminKey.orEmpty()) }
    var certPin by remember(initial) { mutableStateOf(initial?.certPin.orEmpty()) }
    var showKey by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加服务端" else "编辑服务端") },
        text = {
            Column(Modifier.widthIn(min = 340.dp, max = 440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(label, { label = it.take(32) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("名称（可选）") }, placeholder = { Text("例如：团队会议室") })
                OutlinedTextField(address, { address = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("服务端地址") }, placeholder = { Text("IP:端口，如 1.2.3.4:8443") })
                OutlinedTextField(
                    adminKey, { adminKey = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("管理密钥（admin.key）") },
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton({ showKey = !showKey }) { Text(if (showKey) "隐藏" else "显示", fontSize = 12.sp) } }
                )
                OutlinedTextField(certPin, { certPin = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("TLS 证书指纹（留空则首次连接自动绑定）") })
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        (initial ?: SavedServer(label = "", address = "", adminKey = "")).copy(
                            label = label.trim(),
                            address = address.trim().removePrefix("https://").removePrefix("http://").trimEnd('/'),
                            adminKey = adminKey.trim(),
                            certPin = certPin.trim()
                        )
                    )
                },
                enabled = address.isNotBlank() && adminKey.length >= 20
            ) { Text("保存") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onDelete != null) TextButton(onDelete) { Text("删除", color = Danger) }
                TextButton(onDismiss) { Text("取消") }
            }
        }
    )
}

@Composable
private fun StartMeetingDialog(
    servers: List<SavedServer>,
    initial: SavedServer,
    nick: String,
    setNick: (String) -> Unit,
    onDismiss: () -> Unit,
    onStart: (SavedServer, String, Boolean) -> Unit
) {
    var selected by remember { mutableStateOf(initial) }
    var title by remember { mutableStateOf("") }
    var autoJoin by remember { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发起新会议") },
        text = {
            Column(Modifier.widthIn(min = 340.dp, max = 440.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (servers.size > 1) {
                    Box {
                        OutlinedButton({ menuOpen = true }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)) {
                            Text("服务端：${selected.label.ifBlank { selected.address }}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(" ▾")
                        }
                        DropdownMenu(menuOpen, { menuOpen = false }) {
                            servers.forEach { s ->
                                DropdownMenuItem(
                                    text = { Text("${s.label.ifBlank { s.address }} (${s.address})") },
                                    onClick = { selected = s; menuOpen = false }
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(title, { title = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("会议主题") }, placeholder = { Text("例如：产品周会 / 方案评审") })
                OutlinedTextField(nick, { setNick(it.take(24)) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("你的显示名称") }, placeholder = { Text("主持人名称") })
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { autoJoin = !autoJoin }) {
                    Checkbox(autoJoin, { autoJoin = it })
                    Text("创建后直接以主持人身份入会（同时复制邀请）", fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onStart(selected, title.trim(), autoJoin) },
                enabled = title.isNotBlank() && (!autoJoin || nick.isNotBlank())
            ) { Text("立即发起") }
        },
        dismissButton = { TextButton(onDismiss) { Text("取消") } }
    )
}
