package dev.runmeet

import android.Manifest.permission.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.*
import org.json.*
import org.webrtc.*
import java.nio.ByteBuffer

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("rooms", MODE_PRIVATE) }
    private var invite by mutableStateOf("")
    private var nick by mutableStateOf("")
    private var avatar by mutableStateOf<ImageBitmap?>(null)
    private var avatarData = ""
    private var avatarJob: Job? = null
    private val pickAvatar = registerForActivityResult(GetContent()) { uri ->
        if (uri != null) {
            avatarJob?.cancel()
            avatarJob = lifecycleScope.launch {
                val data = withContext(Dispatchers.IO) { runCatching { readAvatar(contentResolver, uri) }.getOrNull() }
                if (data != null) updateAvatar(data) else status = "头像读取失败，请选择其他图片"
            }
        }
    }

    private fun updateAvatar(data: String) {
        avatarData = data
        avatar = decodeAvatar(data)
        prefs.edit().putString("avatar", data).apply()
        broadcast(avatarMessage())
    }

    private fun avatarMessage() = JSONObject().put("avatar", avatarData)
    private var status by mutableStateOf("")
    private var titleText by mutableStateOf("")
    private var connecting by mutableStateOf(false)
    private var showJoinLobby by mutableStateOf(false)
    private var servers by mutableStateOf(emptyList<SavedServer>())
    private var history by mutableStateOf(emptyList<MeetingRecord>())
    private var updateInfo by mutableStateOf<UpdateInfo?>(null)

    private var myId by mutableStateOf("")
    private val ink = MeetingInk({ myId }, { broadcast(it) })
    private var policy by mutableStateOf(RoomPolicy())
    private val isHost: Boolean get() = myId.isNotEmpty() && policy.hostId == myId
    private var handRaised by mutableStateOf(false)
    private var controlRole by mutableStateOf(RemoteControlRole.NONE)
    private var controllingPeerId by mutableStateOf<String?>(null)
    private var activeInvite = ""
    private var joinedAtMs = 0L
    private var hostedSession = false

    private val messages = mutableStateListOf<ChatMessage>()
    private val peers = mutableStateMapOf<String, Link>()
    private var socket: WebSocket? = null
    private var ice = listOf<PeerConnection.IceServer>()
    private val handler = Handler(Looper.getMainLooper())
    private val egl by lazy { EglBase.create() }
    private lateinit var factory: PeerConnectionFactory
    private var mic by mutableStateOf(false)
    private var cam by mutableStateOf(false)
    private var sharing by mutableStateOf(false)
    private var audio: AudioTrack? = null
    private var screen: VideoTrack? = null
    private var screenCapture: ScreenCapturerAndroid? = null
    private var screenSource: VideoSource? = null
    private var screenHelper: SurfaceTextureHelper? = null
    private val projection = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) startScreen(result.data!!)
        else status = "未获得屏幕共享授权"
    }
    private var video: VideoTrack? = null
    private var capture: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var sound: AudioSource? = null
    private val scan = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra(ScanActivity.EXTRA_QR_RESULT)?.trim()?.let { value ->
                if (invitationAddress(value) == null) status = "这不是有效的会议二维码"
                else { invite = value; status = "" }
            }
        }
    }
    private val permission = registerForActivityResult(RequestMultiplePermissions()) { result ->
        when {
            result[RECORD_AUDIO] == true -> toggle(true)
            result[CAMERA] == true -> toggle(false)
            else -> status = "未获得设备权限，请在系统设置中允许访问"
        }
    }

    private fun saveServers(next: List<SavedServer>) {
        servers = next
        prefs.edit().putString("saved_servers", SuiteCodec.encodeServers(next)).apply()
    }

    private fun saveHistory(next: List<MeetingRecord>) {
        history = next.take(30)
        prefs.edit().putString("meeting_history", SuiteCodec.encodeHistory(history)).apply()
    }

    private fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("RunMeet", text))
    }

    private fun openBrowser(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        val deepLink = intent.dataString
        invite = deepLink ?: prefs.getString("invite", "").orEmpty()
        nick = prefs.getString("name", "").orEmpty()
        val savedAvatar = prefs.getString("avatar", "").orEmpty()
        avatar = decodeAvatar(savedAvatar)
        if (avatar != null) avatarData = savedAvatar
        showJoinLobby = !deepLink.isNullOrBlank()
        servers = SuiteCodec.decodeServers(prefs.getString("saved_servers", "").orEmpty())
        history = SuiteCodec.decodeHistory(prefs.getString("meeting_history", "").orEmpty())

        setContent {
            val inCall = titleText.isNotEmpty()
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            val scope = rememberCoroutineScope()
            LaunchedEffect(Unit) {
                val found = withContext(Dispatchers.IO) { UpdateChecker.checkLatest(APP_VERSION) }
                if (found != null) updateInfo = found
            }
            SideEffect {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !inCall && !dark
                    isAppearanceLightNavigationBars = !inCall && !dark
                }
            }
            Box(Modifier.fillMaxSize().background(if (inCall || dark) Night else Paper).safeDrawingPadding().imePadding()) {
                RunMeetTheme(inCall) {
                    val microphone = { permission.launch(arrayOf(RECORD_AUDIO)) }
                    val camera = { permission.launch(arrayOf(CAMERA)) }
                    if (!inCall) {
                        if (!showJoinLobby) {
                            HomeDashboard(
                                nick = nick,
                                avatar = avatar,
                                onPickAvatar = { pickAvatar.launch("image/*") },
                                onClearAvatar = { avatarJob?.cancel(); updateAvatar("") },
                                setNick = { nick = it; prefs.edit().putString("name", it.trim()).apply() },
                                servers = servers,
                                onSaveServer = { saved -> saveServers(servers.filterNot { it.id == saved.id } + saved) },
                                onDeleteServer = { id -> saveServers(servers.filterNot { it.id == id }) },
                                history = history,
                                onDeleteHistory = { id -> saveHistory(history.filterNot { it.id == id }) },
                                onClearHistory = { saveHistory(emptyList()) },
                                update = updateInfo,
                                onDismissUpdate = { updateInfo = null },
                                onOpenUrl = ::openBrowser,
                                onCopyText = ::copyText,
                                onOpenJoin = { prefill ->
                                    if (prefill.isNotBlank()) invite = prefill
                                    status = ""
                                    showJoinLobby = true
                                },
                                onJoinDirectly = { targetInvite, key ->
                                    invite = targetInvite
                                    if (nick.isBlank()) nick = "主持人"
                                    runCatching { joinRoom(key) }.onFailure { status = "请核对会议邀请" }
                                },
                                status = status,
                                onClearStatus = { status = "" },
                                onCheckUpdate = {
                                    status = ""
                                    scope.launch {
                                        val found = withContext(Dispatchers.IO) { UpdateChecker.checkLatest(APP_VERSION) }
                                        if (found != null) updateInfo = found
                                        else status = "当前已是最新版本 v$APP_VERSION"
                                    }
                                }
                            )
                        } else {
                            BackHandler {
                                if (connecting) leave("") else { showJoinLobby = false; status = "" }
                            }
                            Lobby(
                                nick, { nick = it }, invite, { invite = it; status = "" }, "扫描二维码", {
                                    if (cam) toggle(false)
                                    scan.launch(Intent(this@MainActivity, ScanActivity::class.java))
                                }, mic, cam, microphone, camera, status, connecting, { leave("") }, {
                                    val key = findAdminKeyForInvite(invite, servers)
                                    runCatching { joinRoom(key) }.onFailure { status = "请核对会议邀请" }
                                },
                                switchCam = ::switchCamera,
                                avatar = avatar,
                                headerExtra = {
                                    TextButton({ if (!connecting) { showJoinLobby = false; status = "" } }) {
                                        Text("← 主页", color = Muted)
                                    }
                                }
                            ) { Picture(video) }
                        }
                    } else {
                        val room = remember { RoomState() }
                        BackHandler { room.back() }
                        val people = listOf(
                            Person(
                                id = "self", name = "${nick.trim()}（我）", mic = mic, camera = cam,
                                sharing = sharing, isHost = isHost, handRaised = handRaised, avatar = avatar,
                                screen = screen?.let { track -> { SharedScreen(track, egl.eglBaseContext, false, {}) } },
                                picture = { Picture(video) }
                            )
                        ) + peers.values.map { link ->
                            val controllingThis = controlRole == RemoteControlRole.CONTROLLING && controllingPeerId == link.id
                            Person(
                                id = link.id,
                                name = link.label,
                                mic = link.media.optBoolean(0),
                                camera = link.media.optBoolean(1),
                                sharing = link.sharing,
                                recording = link.recording,
                                sharingAudio = link.sharingAudio,
                                isHost = policy.hostId == link.id,
                                handRaised = link.handRaised,
                                avatar = link.avatar,
                                canControl = link.canControl
                            ) {
                                link.selected?.let { track ->
                                    if (link.sharing) SharedScreen(
                                        track = track,
                                        egl = egl.eglBaseContext,
                                        canCrop = link.canCrop,
                                        send = link::requestZoom,
                                        controlling = controllingThis,
                                        onControlInput = { payload -> sendControlInput(link.id, payload) }
                                    )
                                    else Picture(track)
                                }
                            }
                        }
                        Room(
                            state = room,
                            ink = ink,
                            title = titleText,
                            people = people,
                            messages = messages,
                            status = status,
                            dismiss = { status = "" },
                            toggleMic = microphone,
                            toggleCam = camera,
                            send = { text -> broadcast(JSONObject().put("text", text)); messages.add(ChatMessage(null, text)) },
                            leave = { leave("") },
                            switchCam = ::switchCamera,
                            share = { if (sharing) stopScreen() else requestScreen() },
                            sharing = sharing,
                            policy = policy,
                            isHost = isHost,
                            handRaised = handRaised,
                            onToggleHand = { handRaised = !handRaised; broadcast(state()) },
                            onHostAction = { action, target, value -> hostAction(action, target, value) },
                            controlRole = controlRole,
                            controllingPeerId = controllingPeerId,
                            onRequestControl = ::requestControl,
                            onStopControl = ::stopControl
                        )
                    }
                }
            }
        }
    }

    @Composable private fun Picture(track: VideoTrack?) {
        if (track != null) CameraPicture(track, egl.eglBaseContext, mirror = track === video && frontFacing)
    }
    private var frontFacing by mutableStateOf(false)
    private fun switchCamera() {
        capture?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) { handler.post { frontFacing = isFront } }
            override fun onCameraSwitchError(error: String?) { handler.post { status = "切换摄像头失败" } }
        })
    }
    private fun toggle(isAudio: Boolean) {
        status = ""
        if (isAudio && !mic && checkSelfPermission(RECORD_AUDIO) != PERMISSION_GRANTED) {
            permission.launch(arrayOf(RECORD_AUDIO))
            return
        }
        if (isAudio && !mic && policy.muteLocked && !isHost) {
            status = "主持人已开启全员静音，暂不允许自行开麦"
            return
        }
        runCatching { setDevice(isAudio) }.onFailure { status = "打开设备失败，请检查权限或设备占用" }
    }
    private fun setDevice(isAudio: Boolean) {
        if (isAudio) {
            if (audio == null) { sound = factory.createAudioSource(MediaConstraints()); audio = factory.createAudioTrack("mic", sound) }
            mic = !mic
            audio?.setEnabled(mic)
            // Gate the WebRTC AudioRecord engine as well as the sender. setAudioRecording
            // is present in the pinned M125 API and does not affect remote playout.
            peers.values.forEach { it.setAudioRecording(mic); it.setLocalAudio(if (mic) audio else null) }
        } else {
            if (capture == null) {
                val cams = Camera2Enumerator(this)
                val device = cams.deviceNames.firstOrNull { cams.isFrontFacing(it) } ?: cams.deviceNames.firstOrNull() ?: error("没有摄像头")
                frontFacing = cams.isFrontFacing(device)
                capture = cams.createCapturer(device, null) ?: error("无法打开摄像头")
                source = factory.createVideoSource(false); helper = SurfaceTextureHelper.create("camera", egl.eglBaseContext)
                capture?.initialize(helper, applicationContext, source!!.capturerObserver)
                video = factory.createVideoTrack("camera", source)
            }
            if (!cam) capture?.startCapture(960, 540, 24) else capture?.stopCapture()
            cam = !cam
            video?.setEnabled(cam)
            ink.reset("self")
        }
        peers.values.forEach { it.attach() }; broadcast(state())
    }

    private fun requestScreen() {
        if (policy.hostOnlyShare && !isHost) { status = "主持人已限制仅主持人共享"; return }
        projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    private fun startScreen(permission: Intent) {
        runCatching {
            startService(Intent(this, ProjectionService::class.java))
            screenSource = factory.createVideoSource(true)
            screenHelper = SurfaceTextureHelper.create("screen", egl.eglBaseContext)
            screenCapture = ScreenCapturerAndroid(permission, object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() { handler.post { stopScreen() } }
            })
            screenCapture!!.initialize(screenHelper, applicationContext, screenSource!!.capturerObserver)
            screen = factory.createVideoTrack("screen", screenSource)
            screenCapture!!.startCapture(1280, 720, 15)
            sharing = true; peers.values.forEach { it.attach() }; broadcast(state())
        }.onFailure { status = "无法开始屏幕共享"; stopScreen() }
    }

    private fun stopScreen() {
        if (!sharing && screenCapture == null) return
        runCatching { screenCapture?.stopCapture() }; screenCapture?.dispose(); screenCapture = null
        screen?.dispose(); screen = null; screenSource?.dispose(); screenSource = null; screenHelper?.dispose(); screenHelper = null
        sharing = false; peers.values.forEach { it.attach() }; broadcast(state())
        stopService(Intent(this, ProjectionService::class.java))
    }

    private fun hostAction(action: String, target: String, value: Boolean) {
        if (!isHost) return
        socket?.send(JSONObject().put("action", action).put("target", target).put("value", value).toString())
    }

    private fun requestControl(peerId: String) {
        val link = peers[peerId] ?: return
        if (!link.sharing || !link.canControl) return
        controllingPeerId = peerId
        controlRole = RemoteControlRole.REQUESTING
        link.send(JSONObject().put("ctrl", "request"))
    }

    private fun stopControl(peerId: String) {
        peers[peerId]?.send(JSONObject().put("ctrl", "release"))
        if (controllingPeerId == peerId) {
            controllingPeerId = null
            controlRole = RemoteControlRole.NONE
        }
    }

    private fun sendControlInput(peerId: String, payload: JSONObject) {
        if (controlRole == RemoteControlRole.CONTROLLING && controllingPeerId == peerId) {
            peers[peerId]?.send(payload)
        }
    }

    private fun state() = JSONObject()
        .put("media", JSONArray(listOf(mic, cam, sharing)))
        .put("canCrop", sharing)
        .put("canControl", sharing)
        .put("hand", handRaised)
    private fun broadcast(json: JSONObject) = peers.values.forEach { it.send(json) }

    private fun joinRoom(adminKey: String? = null) {
        require(nick.isNotBlank())
        socket?.cancel(); status = ""
        val user = nick.trim(); val saved = invite
        hostedSession = !adminKey.isNullOrBlank()
        socket = connect(saved, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val hello = JSONObject().put("name", user)
                if (!adminKey.isNullOrBlank()) hello.put("admin", adminKey.trim())
                ws.send(hello.toString())
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { handler.post { if (socket === ws) leave("会议已结束或连接失败") } }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) { handler.post { if (socket === ws) leave("会议结束") } }
            override fun onMessage(ws: WebSocket, text: String) {
                handler.post {
                    if (socket !== ws) return@post
                    val j = JSONObject(text)
                    val err = j.optString("error")
                    if (err.isNotBlank()) { leave(err); return@post }
                    val id = j.optString("id")
                    when (j.optString("kind")) {
                        "ready" -> {
                            connecting = false
                            myId = id
                            activeInvite = saved
                            joinedAtMs = System.currentTimeMillis()
                            policy = RoomPolicy(
                                hostId = j.optString("hostId"),
                                locked = j.optBoolean("locked"),
                                muteLocked = j.optBoolean("muteLocked"),
                                hostOnlyShare = j.optBoolean("hostOnlyShare"),
                                spotlightId = j.optString("spotlightId")
                            )
                            titleText = j.getString("title")
                            prefs.edit().putString("invite", saved).putString("name", user).apply()
                            val serversArr = j.getJSONArray("ice")
                            ice = List(serversArr.length()) { i ->
                                val s = serversArr.getJSONObject(i)
                                val urls = s.getJSONArray("urls")
                                PeerConnection.IceServer.builder(List(urls.length()) { urls.getString(it) })
                                    .setUsername(s.getString("username")).setPassword(s.getString("credential")).createIceServer()
                            }
                        }
                        "room" -> {
                            policy = RoomPolicy(
                                hostId = j.optString("hostId"),
                                locked = j.optBoolean("locked"),
                                muteLocked = j.optBoolean("muteLocked"),
                                hostOnlyShare = j.optBoolean("hostOnlyShare"),
                                spotlightId = j.optString("spotlightId")
                            )
                        }
                        "command" -> {
                            when (j.optString("action")) {
                                "mute" -> if (mic) { setDevice(true); status = "主持人已将你静音" }
                                "kick" -> leave("你已被主持人移出会议")
                            }
                        }
                        "existing", "new" -> {
                            val link = Link(id, j.getString("name")); peers[id] = link
                            if (j.getString("kind") == "existing") link.offer() else MeetingChime.join()
                        }
                        "left" -> {
                            if (peers.containsKey(id)) MeetingChime.leave()
                            if (controllingPeerId == id) { controllingPeerId = null; controlRole = RemoteControlRole.NONE }
                            peers.remove(id)?.close()
                            ink.reset(id)
                        }
                        else -> j.optJSONObject("data")?.let { peers[j.optString("from")]?.signal(it) }
                    }
                }
            }
        })
        connecting = true
    }

    private inner class Link(val id: String, val label: String) : PeerConnection.Observer, DataChannel.Observer {
        var selected by mutableStateOf<VideoTrack?>(null)
        var sharing by mutableStateOf(false)
        var sharingAudio by mutableStateOf(false)
        var canCrop by mutableStateOf(false)
        var canControl by mutableStateOf(false)
        var handRaised by mutableStateOf(false)
        var avatar by mutableStateOf<ImageBitmap?>(null)
        // Calling getTransceivers again disposes all previous receiver tracks on Android.
        private var channels = emptyList<RtpTransceiver>()
        val pc = factory.createPeerConnection(PeerConnection.RTCConfiguration(ice).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }, this)!!
        val dc = pc.createDataChannel("room", DataChannel.Init().apply { negotiated = true; this.id = 0 })
        var closed = false
        var media by mutableStateOf(JSONArray())
        var recording by mutableStateOf(false)
        val pending = mutableListOf<IceCandidate>()
        var ready = false
        init { dc.registerObserver(this) }
        fun post(f: () -> Unit) { handler.post { if (!closed) f() } }
        fun close() { closed = true; dc.unregisterObserver(); dc.dispose(); pc.dispose() }
        fun setAudioRecording(enabled: Boolean) {
            pc.setAudioRecording(enabled)
        }

        fun setLocalAudio(track: AudioTrack?) {
            channels.getOrNull(0)?.sender?.setTrack(track, false)
        }
        fun attach() {
            if (channels.isEmpty()) channels = pc.transceivers.take(3)
            channels.forEachIndexed { i, t ->
                t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                if (i < 3) {
                    if (i == 0) {
                        t.sender.setTrack(audio?.takeIf { mic }, false)
                        pc.setAudioRecording(mic)
                    } else if (i == 1) t.sender.setTrack(video?.takeIf { cam }, false)
                    else t.sender.setTrack(screen?.takeIf { sharing }, false)
                }
            }
        }
        fun offer() { pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO); repeat(2) { pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) }; attach(); pc.createOffer(observer(), MediaConstraints()) }
        fun relay(data: JSONObject) { socket?.send(JSONObject().put("to", id).put("data", data).toString()) }
        fun observer(done: () -> Unit = {}): SdpObserver = object : SdpObserver {
            override fun onCreateSuccess(s: SessionDescription) { post { pc.setLocalDescription(observer { relay(JSONObject().put("sdp", JSONObject().put("type", s.type.canonicalForm()).put("sdp", s.description))) }, s) } }
            override fun onSetSuccess() = post(done)
            override fun onSetFailure(error: String) = post { status = error }
            override fun onCreateFailure(error: String) = onSetFailure(error)
        }
        fun signal(j: JSONObject) {
            j.optJSONObject("candidate")?.let { val c = IceCandidate(it.optString("sdpMid"), it.optInt("sdpMLineIndex"), it.optString("candidate")); if (ready) pc.addIceCandidate(c) else pending.add(c) }
            j.optJSONObject("sdp")?.let {
                val type = SessionDescription.Type.fromCanonicalForm(it.optString("type"))
                pc.setRemoteDescription(observer {
                    ready = true; pending.forEach { c -> pc.addIceCandidate(c) }; pending.clear()
                    if (type == SessionDescription.Type.OFFER) { attach(); pc.createAnswer(observer(), MediaConstraints()) }; select()
                }, SessionDescription(type, it.optString("sdp")))
            }
        }
        fun select() {
            sharing = media.optBoolean(2)
            val index = if (sharing) 2 else if (media.optBoolean(1)) 1 else -1
            val next = channels.getOrNull(index)?.receiver?.track() as? VideoTrack
            if (selected !== next) ink.reset(id)
            selected = next
            if (!sharing && controllingPeerId == id) {
                controllingPeerId = null
                controlRole = RemoteControlRole.NONE
            }
        }
        fun requestZoom(message: JSONObject) {
            if (!closed && sharing && canCrop) send(message)
        }
        fun send(j: JSONObject) { if (dc.state() == DataChannel.State.OPEN) dc.send(DataChannel.Buffer(ByteBuffer.wrap(j.toString().toByteArray()), false)) }
        override fun onMessage(b: DataChannel.Buffer) {
            if (b.binary) return
            val bytes = ByteArray(b.data.remaining())
            b.data.get(bytes)
            post {
                val j = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: return@post
                ink.receive(j)
                (j.opt("avatar") as? String)?.let { raw ->
                    if (raw.isEmpty()) avatar = null else decodeAvatar(raw)?.let { avatar = it }
                }
                (j.opt("hand") as? Boolean)?.let { handRaised = it }
                j.optJSONArray("media")?.let {
                    media = it
                    recording = j.optBoolean("recording")
                    canCrop = j.optBoolean("canCrop")
                    canControl = j.optBoolean("canControl")
                    sharingAudio = j.optBoolean("systemAudio")
                    select()
                }
                if (j.has("text")) messages.add(ChatMessage(label, j.optString("text")))
                if (j.has("ctrl")) {
                    when (j.optString("ctrl")) {
                        "grant" -> if (controllingPeerId == id) {
                            controlRole = RemoteControlRole.CONTROLLING
                            status = "已获得 $label 的远程控制权限，轻点左键、长按右键、拖动移动光标"
                        }
                        "deny" -> if (controllingPeerId == id) {
                            controllingPeerId = null; controlRole = RemoteControlRole.NONE
                            status = "$label 拒绝了远程控制请求"
                        }
                        "revoke" -> if (controllingPeerId == id) {
                            controllingPeerId = null; controlRole = RemoteControlRole.NONE
                            status = "$label 已收回远程控制权限"
                        }
                    }
                }
            }
        }
        override fun onStateChange() = post {
            if (dc.state() == DataChannel.State.OPEN) {
                send(state())
                send(avatarMessage())
            }
        }
        override fun onBufferedAmountChange(v: Long) {}
        override fun onIceCandidate(c: IceCandidate) = post { relay(JSONObject().put("candidate", JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))) }
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(v: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onDataChannel(d: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private fun leave(reason: String) {
        if (titleText.isNotEmpty() && joinedAtMs > 0L) {
            val dur = ((System.currentTimeMillis() - joinedAtMs) / 1000L).coerceAtLeast(1L)
            val rec = MeetingRecord(
                title = titleText,
                serverAddress = invitationAddress(activeInvite).orEmpty(),
                invite = activeInvite,
                startedAt = joinedAtMs,
                durationSec = dur,
                hosted = hostedSession || isHost
            )
            saveHistory(listOf(rec) + history.filterNot { it.id == rec.id })
        }
        connecting = false
        stopScreen()
        ink.clearLocal()
        socket?.cancel(); socket = null; peers.values.forEach { it.setAudioRecording(false); it.close() }; peers.clear(); messages.clear()
        if (cam) capture?.stopCapture(); cam = false; mic = false; handRaised = false
        controllingPeerId = null; controlRole = RemoteControlRole.NONE
        myId = ""; policy = RoomPolicy(); joinedAtMs = 0L; hostedSession = false; activeInvite = ""
        audio?.setEnabled(false); video?.setEnabled(false); titleText = ""; status = reason
    }

    override fun onDestroy() { leave(""); capture?.dispose(); helper?.dispose(); audio?.dispose(); video?.dispose(); source?.dispose(); sound?.dispose(); factory.dispose(); egl.release(); super.onDestroy() }
}
