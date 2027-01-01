package dev.runmeet

import androidx.compose.runtime.*
import dev.onvoid.webrtc.*
import dev.onvoid.webrtc.media.Device
import dev.onvoid.webrtc.media.DeviceChangeListener
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import dev.onvoid.webrtc.media.audio.AudioOptions
import dev.onvoid.webrtc.media.audio.AudioTrack
import dev.onvoid.webrtc.media.audio.AudioTrackSink
import dev.onvoid.webrtc.media.video.*
import java.nio.ByteBuffer
import java.util.prefs.Preferences
import javax.swing.SwingUtilities
import okhttp3.*
import org.json.*
import kotlin.math.abs

val prefs: Preferences = Preferences.userRoot().node("dev/runmeet")
fun ui(run: () -> Unit) = SwingUtilities.invokeLater(run)

enum class NetworkQuality(val label: String, val bars: Int) {
    IDLE("等待成员", 0),
    EXCELLENT("网络极佳", 3),
    GOOD("网络良好", 3),
    FAIR("网络一般", 2),
    POOR("网络较差", 1)
}

data class PeerStats(
    val rttMs: Int? = null,
    val lossPercent: Double = 0.0,
    val sendKbps: Int = 0,
    val recvKbps: Int = 0,
    val relay: Boolean = false,
    val state: String = "连接中"
)

class Meeting(private val customFactory: (() -> PeerConnectionFactory)? = null) {
    var title by mutableStateOf("")
    var status by mutableStateOf("")
    var connecting by mutableStateOf(false)
        private set
    var activeInvite by mutableStateOf("")
        private set
    var myId by mutableStateOf("")
        private set
    var policy by mutableStateOf(RoomPolicy())
        private set
    val isHost: Boolean get() = myId.isNotEmpty() && policy.hostId == myId
    var handRaised by mutableStateOf(false)
        private set
    var incomingControlRequest by mutableStateOf<Pair<String, String>?>(null)
        private set
    var activeControllerId by mutableStateOf<String?>(null)
        private set
    val activeControllerName: String? get() = activeControllerId?.let { peers[it]?.name }
    var controlRole by mutableStateOf(RemoteControlRole.NONE)
        private set
    var controllingPeerId by mutableStateOf<String?>(null)
        private set
    var onMeetingEnded: ((MeetingRecord) -> Unit)? = null

    private var joinedAtMs = 0L
    private var hostedSession = false
    private val remoteInput = RemoteInputInjector()
    val messages = mutableStateListOf<ChatMessage>()
    val peers = mutableStateMapOf<String, Peer>()
    internal val ink = MeetingInk({ myId }, ::broadcast)
    private var avatarData = if (customFactory == null) prefs.get("avatar", "") else ""
    internal var avatar by mutableStateOf(decodeAvatar(avatarData))
        private set

    private fun broadcast(msg: JSONObject) = peers.values.forEach { peer -> attempt { peer.send(msg) } }

    internal fun changeAvatar(encoded: String) {
        val bitmap = decodeAvatar(encoded)
        require(encoded.isEmpty() || bitmap != null)
        prefs.put("avatar", encoded)
        avatarData = encoded
        avatar = bitmap
        broadcast(JSONObject().put("avatar", encoded))
    }

    private var socket: WebSocket? = null
    private var config = RTCConfiguration()
    private var adm: AudioDeviceModule? = null
    private var factoryInitialized = false
    private val factory by lazy {
        factoryInitialized = true
        if (customFactory != null) {
            customFactory.invoke()
        } else {
            val module = AudioDeviceModule()
            adm = module
            selectedMic?.let { runCatching { module.setRecordingDevice(it) } }
            selectedSpeaker?.let { runCatching { module.setPlayoutDevice(it) } }
            PeerConnectionFactory(module)
        }
    }

    private var localAudioSinkAttached = false
    private val localAudioSink = AudioTrackSink { data, _, _, _, _ ->
        if (!mic || systemAudioActive) return@AudioTrackSink
        val level = pcmRmsLevel(data)
        val now = System.nanoTime()
        if (now - lastLocalLevelUiNs >= 45_000_000L) {
            lastLocalLevelUiNs = now
            ui {
                localMicLevel = maxOf(level, localMicLevel * 0.72f)
                if (localMicLevel > 0.07f) lastLocalSpeechNs = now
                localSpeaking = mic && (now - lastLocalSpeechNs < 420_000_000L)
            }
        }
    }
    @Volatile private var lastLocalLevelUiNs = 0L
    @Volatile private var lastLocalSpeechNs = 0L

    private val audio by lazy {
        val opts = AudioOptions().apply {
            echoCancellation = true
            noiseSuppression = true
            autoGainControl = true
            highpassFilter = true
        }
        factory.createAudioTrack("mic", factory.createAudioSource(opts)).apply {
            setEnabled(false)
            if (customFactory == null) {
                runCatching {
                    addSink(localAudioSink)
                    localAudioSinkAttached = true
                }
            }
        }
    }

    private var mixerInitialized = false
    private val audioMixer by lazy {
        mixerInitialized = true
        SystemAudioMixer(
            factory = factory,
            onLevels = { sys, micLvl ->
                val now = System.nanoTime()
                ui {
                    systemAudioLevel = sys
                    if (systemAudioActive) {
                        localMicLevel = if (mic) micLvl else 0f
                        if (mic && micLvl > 0.07f) lastLocalSpeechNs = now
                        localSpeaking = mic && (now - lastLocalSpeechNs < 420_000_000L)
                    }
                }
            },
            onError = { msg ->
                ui {
                    status = msg
                    stopSystemAudio()
                }
            }
        ).apply { systemVolume = systemAudioVolume }
    }

    private val micPreview = MicLevelPreview { level ->
        ui {
            if (!systemAudioActive && title.isEmpty()) {
                localMicLevel = level
            } else if (!systemAudioActive && !mic) {
                localMicLevel = level
            }
        }
    }

    private val camera by lazy { VideoDeviceSource() }
    val video by lazy { factory.createVideoTrack("camera", camera).apply { setEnabled(false) } }
    val share by lazy { Screen(factory) }

    var mic by mutableStateOf(false)
    var cam by mutableStateOf(false)
    var pttActive by mutableStateOf(false)
        private set
    var rotation by mutableIntStateOf(0)
    var mirrored by mutableStateOf(prefs.getBoolean("video_mirror", false))

    // Device audio sharing state
    var systemAudioActive by mutableStateOf(false)
        private set
    var systemAudioMode by mutableStateOf(SystemAudioMode.OFF)
        private set
    var preferredShareAudio by mutableStateOf(prefs.getBoolean("share_audio_default", true))
    var systemAudioVolume by mutableFloatStateOf(prefs.getFloat("sys_audio_vol", 0.85f).coerceIn(0f, 1f))
        private set
    var systemAudioLevel by mutableFloatStateOf(0f)
        private set
    var usingProcessLoopback by mutableStateOf(false)
        private set

    // Live audio level & active speaker state
    var localMicLevel by mutableFloatStateOf(0f)
        private set
    var localSpeaking by mutableStateOf(false)
        private set

    // Device inventory & selections
    var videoDeviceList by mutableStateOf(emptyList<VideoDevice>())
        private set
    var micDeviceList by mutableStateOf(emptyList<AudioDevice>())
        private set
    var speakerDeviceList by mutableStateOf(emptyList<AudioDevice>())
        private set
    var selectedCamera by mutableStateOf<VideoDevice?>(null)
        private set
    var selectedMic by mutableStateOf<AudioDevice?>(null)
        private set
    var selectedSpeaker by mutableStateOf<AudioDevice?>(null)
        private set

    private var deviceListenerRegistered = false
    private val deviceChangeListener = object : DeviceChangeListener {
        override fun deviceConnected(device: Device) = ui { refreshDevices() }
        override fun deviceDisconnected(device: Device) = ui { refreshDevices() }
    }

    init {
        if (customFactory == null) {
            refreshDevices()
            runCatching {
                MediaDevices.addDeviceChangeListener(deviceChangeListener)
                deviceListenerRegistered = true
            }
        }
    }

    fun refreshDevices() {
        val cams = runCatching { MediaDevices.getVideoCaptureDevices() }.getOrDefault(emptyList())
        val mics = runCatching { MediaDevices.getAudioCaptureDevices() }.getOrDefault(emptyList())
        val speakers = runCatching { MediaDevices.getAudioRenderDevices() }.getOrDefault(emptyList())
        videoDeviceList = cams
        micDeviceList = mics
        speakerDeviceList = speakers

        val savedCam = prefs.get("camera_id", "")
        val savedMic = prefs.get("mic_id", "")
        val savedSpeaker = prefs.get("speaker_id", "")

        selectedCamera = selectedCamera?.takeIf { cur -> cams.any { it.descriptor == cur.descriptor } }
            ?: cams.firstOrNull { it.descriptor == savedCam }
            ?: cams.firstOrNull()

        selectedMic = selectedMic?.takeIf { cur -> mics.any { it.descriptor == cur.descriptor } }
            ?: mics.firstOrNull { it.descriptor == savedMic }
            ?: runCatching { MediaDevices.getDefaultAudioCaptureDevice() }.getOrNull()
            ?: mics.firstOrNull()

        selectedSpeaker = selectedSpeaker?.takeIf { cur -> speakers.any { it.descriptor == cur.descriptor } }
            ?: speakers.firstOrNull { it.descriptor == savedSpeaker }
            ?: runCatching { MediaDevices.getDefaultAudioRenderDevice() }.getOrNull()
            ?: speakers.firstOrNull()
    }

    fun videoDevices(): List<VideoDevice> {
        val list = runCatching { MediaDevices.getVideoCaptureDevices() }.getOrDefault(emptyList())
        videoDeviceList = list
        return list
    }

    private fun pickCameraCapability(device: VideoDevice): VideoCaptureCapability? {
        val caps = runCatching { MediaDevices.getVideoCaptureCapabilities(device) }.getOrDefault(emptyList())
        if (caps.isEmpty()) return null
        // Prefer crisp 720p (1280x720) or 540p around 24-30fps for lightweight bandwidth & low CPU
        return caps.minByOrNull { c ->
            val targetPixels = 1280 * 720
            val pixelDiff = abs(c.width * c.height - targetPixels) / 10000
            val overHdPenalty = if (c.width > 1280 || c.height > 720) 500 else 0
            val fpsPenalty = when {
                c.frameRate in 24..30 -> 0
                c.frameRate > 30 -> 20
                else -> (24 - c.frameRate) * 15
            }
            pixelDiff + overHdPenalty + fpsPenalty
        }
    }

    fun selectCamera(device: VideoDevice) = attempt {
        if (cam) camera.stop()
        selectedCamera = device
        prefs.put("camera_id", device.descriptor.orEmpty())
        camera.setVideoCaptureDevice(device)
        pickCameraCapability(device)?.let { runCatching { camera.setVideoCaptureCapability(it) } }
        if (cam) camera.start()
    }

    private var previewRunning = false

    fun selectMic(device: AudioDevice) = attempt {
        // Do not commit a device that the native ADM (or mixer recorder) rejected:
        // callers can safely retry the old device after a hot-plug transition.
        if (!systemAudioActive) adm?.setRecordingDevice(device)
        selectedMic = device
        prefs.put("mic_id", device.descriptor.orEmpty())
        if (systemAudioActive) audioMixer.setMicState(mic, device)
        if (previewRunning && !systemAudioActive) micPreview.start(device)
    }

    fun selectSpeaker(device: AudioDevice) = attempt {
        adm?.setPlayoutDevice(device)
        selectedSpeaker = device
        prefs.put("speaker_id", device.descriptor.orEmpty())
    }

    fun testSpeaker() {
        SpeakerTester.play(selectedSpeaker) { msg -> ui { status = msg } }
    }

    fun setMicPreviewActive(active: Boolean) {
        if (customFactory != null) return
        previewRunning = active
        if (active && !systemAudioActive) micPreview.start(selectedMic)
        else micPreview.stop()
    }

    var chimeEnabled by mutableStateOf(prefs.getBoolean("join_chime", true))
        private set

    fun setChime(on: Boolean) {
        chimeEnabled = on
        prefs.putBoolean("join_chime", on)
    }

    private fun playChime(join: Boolean) {
        if (!chimeEnabled || customFactory != null) return
        if (join) MeetingChime.join(selectedSpeaker) else MeetingChime.leave(selectedSpeaker)
    }

    fun rotate() { rotation = (rotation + 90) % 360 }

    fun toggleMirror() {
        mirrored = !mirrored
        prefs.putBoolean("video_mirror", mirrored)
    }

    fun attempt(action: () -> Unit) {
        runCatching(action).onFailure { status = it.message ?: "操作失败，请检查设备和连接" }
    }

    private fun activeAudioTrack(): AudioTrack = if (systemAudioActive) audioMixer.track else audio

    private fun replaceAudioTrackOnPeers() {
        val current = activeAudioTrack()
        peers.values.forEach { p -> p.replaceAudio(current) }
    }

    fun toggleMic() = attempt {
        val next = !mic
        if (next && policy.muteLocked && !isHost) {
            status = "主持人已开启全员静音，暂不允许自行开麦"
            return@attempt
        }
        if (!next) pttActive = false
        mic = next
        if (systemAudioActive) {
            audio.setEnabled(false)
            audioMixer.setMicState(mic, selectedMic)
        } else {
            if (next && nativeRecordingPaused) restartNativeRecording()
            audio.setEnabled(mic)
        }
        if (!mic) {
            localMicLevel = 0f
            localSpeaking = false
        }
        update()
    }

    fun toggleHand() = attempt {
        handRaised = !handRaised
        broadcast(state())
    }

    fun hostAction(action: String, target: String = "", value: Boolean = false) {
        if (!isHost) return
        val payload = JSONObject().put("action", action).put("target", target).put("value", value)
        socket?.send(payload.toString())
    }

    fun requestControl(peerId: String) {
        val peer = peers[peerId] ?: return
        if (!peer.sharing || !peer.canControl) return
        controllingPeerId = peerId
        controlRole = RemoteControlRole.REQUESTING
        peer.send(JSONObject().put("ctrl", "request"))
    }

    fun stopControl(peerId: String? = controllingPeerId) {
        val target = peerId ?: return
        peers[target]?.send(JSONObject().put("ctrl", "release"))
        if (controllingPeerId == target) {
            controllingPeerId = null
            controlRole = RemoteControlRole.NONE
        }
    }

    fun sendControlInput(peerId: String, payload: JSONObject) {
        if (controlRole == RemoteControlRole.CONTROLLING && controllingPeerId == peerId) {
            peers[peerId]?.send(payload)
        }
    }

    fun respondControl(peerId: String, allow: Boolean) {
        if (incomingControlRequest?.first == peerId) incomingControlRequest = null
        val peer = peers[peerId] ?: return
        if (allow && share.active) {
            if (activeControllerId != null && activeControllerId != peerId) revokeControl()
            activeControllerId = peerId
            peer.send(JSONObject().put("ctrl", "grant"))
        } else {
            peer.send(JSONObject().put("ctrl", "deny"))
        }
    }

    fun revokeControl() {
        val id = activeControllerId
        activeControllerId = null
        remoteInput.releaseAll()
        if (id != null) peers[id]?.send(JSONObject().put("ctrl", "revoke"))
    }

    fun setPushToTalk(pressed: Boolean) {
        if (pressed) {
            if (!mic && !pttActive) {
                pttActive = true
                toggleMic()
            }
        } else if (pttActive) {
            pttActive = false
            if (mic) toggleMic()
        }
    }

    fun toggleVideo() = attempt {
        if (cam) camera.stop() else {
            val device = selectedCamera ?: videoDevices().firstOrNull() ?: error("没有摄像头")
            selectedCamera = device
            camera.setVideoCaptureDevice(device)
            pickCameraCapability(device)?.let { runCatching { camera.setVideoCaptureCapability(it) } }
            camera.start()
        }
        if (!share.active) ink.reset("self")
        cam = !cam
        video.setEnabled(cam)
        update()
    }

    fun startShare(sourceId: Long, window: Boolean, label: String, audioMode: SystemAudioMode, index: Int = 0) = attempt {
        if (policy.hostOnlyShare && !isHost) {
            status = "主持人已设置为仅主持人可共享屏幕"
            return@attempt
        }
        prefs.putBoolean("share_audio_default", audioMode != SystemAudioMode.OFF)
        preferredShareAudio = audioMode != SystemAudioMode.OFF
        share.start(sourceId, window, label, index)
        ink.reset("self")
        if (audioMode != SystemAudioMode.OFF) {
            runCatching { startSystemAudio(audioMode, if (window) sourceId else null) }
                .onFailure { status = "屏幕已共享，但设备音频启动失败：${it.message ?: "请检查系统音频设置"}" }
        } else {
            stopSystemAudio()
        }
        update()
    }

    fun stopShare() = attempt {
        revokeControl()
        incomingControlRequest = null
        stopSystemAudio()
        share.stop()
        ink.reset("self")
        update()
    }

    private var nativeRecordingPaused = false

    private fun restartNativeRecording() {
        if (!factoryInitialized || customFactory != null || !mic) return
        adm?.let { module ->
            module.initRecording()
            module.startRecording()
            nativeRecordingPaused = false
        }
    }

    fun startSystemAudio(mode: SystemAudioMode, windowId: Long? = if (share.sourceIsWindow) share.sourceId else null) = attempt {
        if (mode == SystemAudioMode.OFF) {
            stopSystemAudio()
            return@attempt
        }
        micPreview.stop()
        // Disable the native source before stopping its device thread. Replacing a live ADM
        // sender while the custom source is pushing can trip WebRTC's audio race checker.
        audio.setEnabled(false)
        adm?.let { runCatching { it.stopRecording() } }
        nativeRecordingPaused = true
        try {
            audioMixer.systemVolume = systemAudioVolume
            audioMixer.start(mode, windowId, mic, selectedMic)
        } catch (failure: Throwable) {
            // start() may have opened WASAPI before failing. Always tear it down and
            // restore the native ADM so a failed switch does not strand the microphone.
            runCatching { audioMixer.stop() }
            audio.setEnabled(mic)
            runCatching { restartNativeRecording() }
                .onFailure { status = "麦克风恢复失败：${it.message ?: "请重新打开麦克风"}" }
            throw failure
        }
        systemAudioMode = mode
        systemAudioActive = true
        usingProcessLoopback = audioMixer.usingProcessLoopback
        audio.setEnabled(false)
        replaceAudioTrackOnPeers()
        update()
    }

    fun stopSystemAudio() {
        if (!systemAudioActive && systemAudioMode == SystemAudioMode.OFF) return
        val shouldRestartNativeRecording = systemAudioActive && customFactory == null && mic && peers.isNotEmpty()
        if (mixerInitialized) audioMixer.stop()
        systemAudioActive = false
        systemAudioMode = SystemAudioMode.OFF
        systemAudioLevel = 0f
        usingProcessLoopback = false
        if (factoryInitialized) {
            audio.setEnabled(mic)
            // Detach/replace first, then restart the native ADM. Starting it before
            // replaceTrack can overlap the mixer drain and trigger WebRTC's audio
            // race checker; replaceTrack alone does not restart ADM on Windows.
            replaceAudioTrackOnPeers()
            if (shouldRestartNativeRecording) {
                runCatching { restartNativeRecording() }
                    .onFailure { status = "麦克风恢复失败：${it.message ?: "请重新打开麦克风"}" }
            }
        }
        update()
    }

    fun updateSystemAudioVolume(vol: Float) {
        val clamped = vol.coerceIn(0f, 1f)
        systemAudioVolume = clamped
        prefs.putFloat("sys_audio_vol", clamped)
        if (mixerInitialized) audioMixer.systemVolume = clamped
    }

    fun networkQuality(): NetworkQuality {
        if (peers.isEmpty()) return NetworkQuality.IDLE
        var worst = NetworkQuality.EXCELLENT
        for (p in peers.values) {
            val s = p.stats
            val q = when {
                s.state == "重连中" || s.state == "已断开" -> NetworkQuality.POOR
                (s.rttMs ?: 0) >= 260 || s.lossPercent >= 5.0 -> NetworkQuality.POOR
                (s.rttMs ?: 0) >= 130 || s.lossPercent >= 1.5 -> NetworkQuality.FAIR
                (s.rttMs ?: 0) >= 55 -> NetworkQuality.GOOD
                else -> NetworkQuality.EXCELLENT
            }
            if (q.ordinal > worst.ordinal) worst = q
        }
        return worst
    }

    fun pollStats() {
        peers.values.forEach { it.pollStats() }
    }

    private fun state() = JSONObject()
        .put("media", JSONArray(listOf(mic, cam, share.active)))
        .put("canCrop", share.active)
        .put("canControl", share.active)
        .put("systemAudio", systemAudioActive)
        .put("hand", handRaised)

    fun update() = peers.values.forEach { p -> attempt { p.send(state()); p.tune() } }

    fun chat(text: String) {
        peers.values.forEach { it.send(JSONObject().put("text", text)) }
        messages.add(ChatMessage(null, text))
    }

    fun leave(reason: String = "") {
        if (title.isNotEmpty() && joinedAtMs > 0L) {
            val dur = ((System.currentTimeMillis() - joinedAtMs) / 1000L).coerceAtLeast(1L)
            onMeetingEnded?.invoke(
                MeetingRecord(
                    title = title,
                    serverAddress = invitationAddress(activeInvite).orEmpty(),
                    invite = activeInvite,
                    startedAt = joinedAtMs,
                    durationSec = dur,
                    hosted = hostedSession || isHost
                )
            )
        }
        revokeControl()
        incomingControlRequest = null
        controllingPeerId = null
        controlRole = RemoteControlRole.NONE
        socket?.cancel(); socket = null
        peers.values.forEach { it.close() }
        peers.clear(); messages.clear(); ink.clearLocal()
        stopSystemAudio()
        micPreview.stop()
        setKeepAwake(false)
        if (mic && factoryInitialized) audio.setEnabled(false)
        if (cam) { camera.stop(); video.setEnabled(false) }
        if (title.isNotEmpty() && factoryInitialized) share.stop()
        mic = false; cam = false; pttActive = false; handRaised = false
        localMicLevel = 0f; localSpeaking = false
        myId = ""; policy = RoomPolicy(); joinedAtMs = 0L; hostedSession = false
        title = ""; activeInvite = ""; status = reason; connecting = false
    }

    fun dispose() {
        leave("")
        if (deviceListenerRegistered) {
            runCatching { MediaDevices.removeDeviceChangeListener(deviceChangeListener) }
            deviceListenerRegistered = false
        }
        if (localAudioSinkAttached) {
            runCatching { audio.removeSink(localAudioSink) }
            localAudioSinkAttached = false
        }
        if (mixerInitialized) runCatching { audioMixer.dispose() }
    }

    @JvmOverloads
    fun join(raw: String, nick: String, adminKey: String? = null) {
        socket?.cancel()
        status = ""
        micPreview.stop()
        hostedSession = !adminKey.isNullOrBlank()
        socket = connect(raw, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val hello = JSONObject().put("name", nick)
                if (!adminKey.isNullOrBlank()) hello.put("admin", adminKey.trim())
                ws.send(hello.toString())
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) = ui {
                if (socket === ws) leave("连接中断，请核对地址、邀请及证书")
            }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) = ui { if (socket === ws) leave("会议结束") }
            override fun onMessage(ws: WebSocket, text: String) = ui {
                if (socket !== ws) return@ui
                attempt {
                    val msg = JSONObject(text)
                    val err = msg.optString("error")
                    if (err.isNotBlank()) {
                        leave(err)
                        return@attempt
                    }
                    val id = msg.optString("id")
                    when (msg.optString("kind")) {
                        "ready" -> {
                            config = RTCConfiguration()
                            for (entry in msg.getJSONArray("ice")) {
                                val s = entry as JSONObject
                                config.iceServers.add(RTCIceServer().apply {
                                    urls = s.getJSONArray("urls").map { it.toString() }
                                    username = s.getString("username"); password = s.getString("credential")
                                })
                            }
                            prefs.put("invite", raw); prefs.put("name", nick)
                            myId = id
                            activeInvite = raw
                            joinedAtMs = System.currentTimeMillis()
                            policy = RoomPolicy(
                                hostId = msg.optString("hostId"),
                                locked = msg.optBoolean("locked"),
                                muteLocked = msg.optBoolean("muteLocked"),
                                hostOnlyShare = msg.optBoolean("hostOnlyShare"),
                                spotlightId = msg.optString("spotlightId")
                            )
                            title = msg.getString("title"); status = ""; connecting = false
                            setKeepAwake(true)
                        }
                        "room" -> {
                            policy = RoomPolicy(
                                hostId = msg.optString("hostId"),
                                locked = msg.optBoolean("locked"),
                                muteLocked = msg.optBoolean("muteLocked"),
                                hostOnlyShare = msg.optBoolean("hostOnlyShare"),
                                spotlightId = msg.optString("spotlightId")
                            )
                            if (policy.hostOnlyShare && !isHost && share.active) {
                                stopShare()
                                status = "主持人已设置为仅主持人可共享"
                            }
                        }
                        "command" -> {
                            when (msg.optString("action")) {
                                "mute" -> {
                                    if (mic) {
                                        toggleMic()
                                        status = "主持人已将你静音"
                                    }
                                }
                                "stop_share" -> {
                                    if (share.active) {
                                        stopShare()
                                        status = "主持人已停止你的屏幕共享"
                                    }
                                }
                                "kick" -> leave("你已被主持人移出会议")
                            }
                        }
                        "existing", "new" -> {
                            val p = Peer(id, msg.getString("name"))
                            peers[id] = p
                            if (msg.getString("kind") == "existing") p.offer() else playChime(true)
                        }
                        "left" -> {
                            if (peers.containsKey(id)) playChime(false)
                            if (activeControllerId == id) revokeControl()
                            if (incomingControlRequest?.first == id) incomingControlRequest = null
                            if (controllingPeerId == id) {
                                controllingPeerId = null
                                controlRole = RemoteControlRole.NONE
                            }
                            ink.reset(id)
                            peers.remove(id)?.close(); update()
                        }
                        else -> peers[msg.optString("from")]?.signal(msg.getJSONObject("data"))
                    }
                }
            }
        })
        connecting = true
    }

    inner class Peer(val id: String, val name: String) : PeerConnectionObserver, RTCDataChannelObserver {
        private val pc = factory.createPeerConnection(config, this)
        private val dc = pc.createDataChannel("room", RTCDataChannelInit().apply { negotiated = true; this.id = 0 })
        private val output = share.add(id)
        private fun currentTracks() = listOf(activeAudioTrack(), video, output.track)
        private var ready = false
        private var isCaller = false
        private var lastIceRestartNs = 0L
        private val pending = mutableListOf<RTCIceCandidate>()
        private var remoteAudioTrack: AudioTrack? = null
        @Volatile private var lastRemoteSpeechNs = 0L
        @Volatile private var lastRemoteLevelUiNs = 0L
        private val remoteAudioSink = AudioTrackSink { data, _, _, _, _ ->
            val level = pcmRmsLevel(data)
            val now = System.nanoTime()
            if (level > 0.06f) lastRemoteSpeechNs = now
            if (now - lastRemoteLevelUiNs >= 90_000_000L) {
                lastRemoteLevelUiNs = now
                val active = (now - lastRemoteSpeechNs < 450_000_000L) && (microphone || sharingAudio)
                if (speaking != active) ui { speaking = active }
            }
        }

        // Previous counters for bitrate & loss delta calculation
        private var prevStatsNs = 0L
        private var prevBytesSent = 0L
        private var prevBytesRecv = 0L
        private var prevPacketsLost = 0L
        private var prevPacketsRecv = 0L

        var avatar by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
            private set
        var cameraTrack by mutableStateOf<VideoTrack?>(null)
            private set
        var screenTrack by mutableStateOf<VideoTrack?>(null)
            private set
        val visible get() = screenTrack ?: cameraTrack
        var microphone by mutableStateOf(false)
        var cameraOn by mutableStateOf(false)
        var sharing by mutableStateOf(false)
        var sharingAudio by mutableStateOf(false)
        var canCrop by mutableStateOf(false)
        var canControl by mutableStateOf(false)
        var handRaised by mutableStateOf(false)
        var recording by mutableStateOf(false)
        var speaking by mutableStateOf(false)
        var stats by mutableStateOf(PeerStats())
            private set

        init { dc.registerObserver(this) }
        private fun dispatch(action: () -> Unit) = ui { if (peers[id] === this) attempt(action) }

        fun close() {
            remoteAudioTrack?.let { runCatching { it.removeSink(remoteAudioSink) } }
            remoteAudioTrack = null
            dc.unregisterObserver(); dc.close(); dc.dispose()
            try {
                // close() alone leaves sender references alive past track.dispose().
                pc.senders.forEach { it.replaceTrack(null) }
            } finally {
                pc.close()
                share.remove(id)
            }
        }

        fun replaceAudio(track: AudioTrack) {
            if (!ready) return
            runCatching {
                pc.transceivers.getOrNull(0)?.sender?.replaceTrack(track)
            }
        }

        fun send(msg: JSONObject) {
            if (dc.state == RTCDataChannelState.OPEN) dc.send(RTCDataChannelBuffer(ByteBuffer.wrap(msg.toString().toByteArray()), false))
        }

        fun requestZoom(msg: JSONObject) {
            if (peers[id] === this && canCrop) attempt { send(msg) }
        }

        private fun relay(data: JSONObject) { socket?.send(JSONObject().put("to", id).put("data", data).toString()) }

        fun tune() {
            if (!ready) return
            val audioBps = if (systemAudioActive) 128000 else 48000
            pc.transceivers.take(3).forEachIndexed { i, t ->
                val sender = t.sender
                val params = sender.parameters
                params.encodings.forEach { encoding ->
                    encoding.maxBitrate = when (i) {
                        0 -> audioBps
                        1 -> if (share.active) 240000 else 750000
                        else -> minOf(share.profile.bps, 10000000 / peers.size.coerceAtLeast(1))
                    }
                    if (i == 2) encoding.maxFramerate = share.profile.fps.toDouble()
                }
                sender.setParameters(params)
            }
        }

        private fun attachRemoteAudioSink() {
            if (remoteAudioTrack != null || customFactory != null) return
            val rx = pc.transceivers.getOrNull(0)?.receiver?.track as? AudioTrack ?: return
            runCatching {
                rx.addSink(remoteAudioSink)
                remoteAudioTrack = rx
            }
        }

        fun pollStats() {
            if (!ready) return
            runCatching {
                pc.getStats { report ->
                    val map = report.stats
                    var rttMs: Int? = null
                    var relay = false
                    var bytesSent = 0L
                    var bytesRecv = 0L
                    var packetsLost = 0L
                    var packetsRecv = 0L

                    for (s in map.values) {
                        when (s.type) {
                            RTCStatsType.CANDIDATE_PAIR -> {
                                val st = s.attributes["state"]?.toString()
                                val nom = s.attributes["nominated"] as? Boolean == true
                                if (st == "succeeded" || nom) {
                                    (s.attributes["currentRoundTripTime"] as? Number)?.let {
                                        rttMs = (it.toDouble() * 1000.0).toInt()
                                    }
                                    val localId = s.attributes["localCandidateId"]?.toString()
                                    val remoteId = s.attributes["remoteCandidateId"]?.toString()
                                    val localType = localId?.let { map[it]?.attributes?.get("candidateType")?.toString() }
                                    val remoteType = remoteId?.let { map[it]?.attributes?.get("candidateType")?.toString() }
                                    if (localType == "relay" || remoteType == "relay") relay = true
                                }
                            }
                            RTCStatsType.OUTBOUND_RTP -> {
                                bytesSent += (s.attributes["bytesSent"] as? Number)?.toLong() ?: 0L
                            }
                            RTCStatsType.INBOUND_RTP -> {
                                bytesRecv += (s.attributes["bytesReceived"] as? Number)?.toLong() ?: 0L
                                packetsLost += (s.attributes["packetsLost"] as? Number)?.toLong() ?: 0L
                                packetsRecv += (s.attributes["packetsReceived"] as? Number)?.toLong() ?: 0L
                            }
                            else -> {}
                        }
                    }

                    val now = System.nanoTime()
                    val dtSec = if (prevStatsNs > 0L) ((now - prevStatsNs) / 1_000_000_000.0).coerceAtLeast(0.5) else 0.0
                    val sendKbps = if (dtSec > 0.0 && bytesSent >= prevBytesSent) ((bytesSent - prevBytesSent) * 8.0 / 1000.0 / dtSec).toInt() else 0
                    val recvKbps = if (dtSec > 0.0 && bytesRecv >= prevBytesRecv) ((bytesRecv - prevBytesRecv) * 8.0 / 1000.0 / dtSec).toInt() else 0
                    val dLost = (packetsLost - prevPacketsLost).coerceAtLeast(0L)
                    val dRecv = (packetsRecv - prevPacketsRecv).coerceAtLeast(0L)
                    val lossPct = if (prevStatsNs > 0L && dLost + dRecv > 0L) (dLost * 100.0 / (dLost + dRecv)) else 0.0

                    prevStatsNs = now
                    prevBytesSent = bytesSent
                    prevBytesRecv = bytesRecv
                    prevPacketsLost = packetsLost
                    prevPacketsRecv = packetsRecv

                    val stateLabel = when (pc.connectionState) {
                        RTCPeerConnectionState.CONNECTED -> "已连接"
                        RTCPeerConnectionState.CONNECTING, RTCPeerConnectionState.NEW -> "连接中"
                        RTCPeerConnectionState.DISCONNECTED -> "波动"
                        RTCPeerConnectionState.FAILED -> "重连中"
                        RTCPeerConnectionState.CLOSED -> "已断开"
                        else -> "连接中"
                    }

                    dispatch {
                        stats = PeerStats(rttMs, lossPct, sendKbps, recvKbps, relay, stateLabel)
                    }
                }
            }
        }

        private fun set(done: () -> Unit) = object : SetSessionDescriptionObserver {
            override fun onSuccess() = dispatch(done)
            override fun onFailure(error: String) = dispatch { status = error }
        }

        private val create = object : CreateSessionDescriptionObserver {
            override fun onFailure(error: String) = dispatch { status = error }
            override fun onSuccess(d: RTCSessionDescription) = dispatch {
                pc.setLocalDescription(d, set {
                    relay(JSONObject().put("sdp", JSONObject().put("type", d.sdpType.name.lowercase()).put("sdp", d.sdp)))
                })
            }
        }

        fun offer(iceRestart: Boolean = false) {
            isCaller = true
            if (!iceRestart) {
                currentTracks().forEach { pc.addTransceiver(it, RTCRtpTransceiverInit().apply { direction = RTCRtpTransceiverDirection.SEND_RECV }) }
            } else {
                pc.restartIce()
            }
            pc.createOffer(RTCOfferOptions(), create)
        }

        fun signal(msg: JSONObject) {
            msg.optJSONObject("candidate")?.let {
                val c = RTCIceCandidate(it.optString("sdpMid"), it.optInt("sdpMLineIndex"), it.getString("candidate"))
                if (ready) pc.addIceCandidate(c) else pending.add(c)
            }
            msg.optJSONObject("sdp")?.let {
                val d = RTCSessionDescription(RTCSdpType.valueOf(it.getString("type").uppercase()), it.getString("sdp"))
                pc.setRemoteDescription(d, set {
                    ready = true
                    pending.forEach { c -> pc.addIceCandidate(c) }; pending.clear()
                    attachRemoteAudioSink()
                    if (d.sdpType == RTCSdpType.OFFER) {
                        val tracks = currentTracks()
                        pc.transceivers.take(3).forEachIndexed { i, t ->
                            t.direction = RTCRtpTransceiverDirection.SEND_RECV
                            t.sender.replaceTrack(tracks[i])
                        }
                        pc.createAnswer(RTCAnswerOptions(), create)
                    }
                    tune()
                })
            }
        }

        override fun onConnectionChange(newState: RTCPeerConnectionState) = dispatch {
            if (newState == RTCPeerConnectionState.CONNECTED) {
                attachRemoteAudioSink()
                tune()
            } else if (newState == RTCPeerConnectionState.FAILED && isCaller) {
                val now = System.nanoTime()
                if (now - lastIceRestartNs > 6_000_000_000L) {
                    lastIceRestartNs = now
                    offer(iceRestart = true)
                }
            }
        }

        override fun onIceCandidate(c: RTCIceCandidate) = dispatch {
            relay(JSONObject().put("candidate", JSONObject().put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).put("candidate", c.sdp)))
        }

        override fun onStateChange() = dispatch {
            if (dc.state == RTCDataChannelState.OPEN) {
                send(state())
                if (avatarData.isNotEmpty()) send(JSONObject().put("avatar", avatarData))
                tune()
            }
        }
        override fun onBufferedAmountChange(n: Long) {}

        override fun onMessage(b: RTCDataChannelBuffer) {
            if (b.binary) return
            val bytes = ByteArray(b.data.remaining()); b.data.get(bytes)
            dispatch {
                val msg = JSONObject(String(bytes, Charsets.UTF_8))
                if (msg.has("avatar")) avatar = decodeAvatar(msg.optString("avatar"))
                ink.receive(msg)
                msg.optJSONArray("media")?.let {
                    microphone = it.optBoolean(0)
                    val previous = visible
                    cameraOn = it.optBoolean(1)
                    sharing = it.optBoolean(2)
                    if (!cameraOn) cameraTrack = null
                    else if (cameraTrack == null) cameraTrack = pc.transceivers.getOrNull(1)?.receiver?.track as? VideoTrack
                    if (!sharing) screenTrack = null
                    else if (screenTrack == null) screenTrack = pc.transceivers.getOrNull(2)?.receiver?.track as? VideoTrack
                    if (previous !== visible) ink.reset(id)
                    sharingAudio = msg.optBoolean("systemAudio")
                    canCrop = sharing && msg.optBoolean("canCrop")
                    canControl = sharing && msg.optBoolean("canControl")
                    recording = msg.optBoolean("recording")
                    if (!sharing && controllingPeerId == id) {
                        controllingPeerId = null
                        controlRole = RemoteControlRole.NONE
                    }
                    if (!microphone && !sharingAudio) speaking = false
                }
                // Hand state is a standalone boolean field. Do not drop it when an
                // older/newer peer omits the media array in a signaling update.
                if (msg.has("hand")) handRaised = msg.optBoolean("hand")
                if (msg.has("text")) messages.add(ChatMessage(name, msg.optString("text")))
                if (msg.has("roi") && share.active) output.select(msg.optJSONArray("roi"))
                if (msg.has("ctrl")) {
                    when (msg.optString("ctrl")) {
                        "request" -> if (share.active) incomingControlRequest = id to name
                        "release" -> if (activeControllerId == id) {
                            activeControllerId = null
                            remoteInput.releaseAll()
                        }
                        "grant" -> if (controllingPeerId == id) {
                            controlRole = RemoteControlRole.CONTROLLING
                            status = "已获得 $name 的远程控制权限，点击共享画面即可操作"
                        }
                        "deny" -> if (controllingPeerId == id) {
                            controllingPeerId = null
                            controlRole = RemoteControlRole.NONE
                            status = "$name 拒绝了远程控制请求"
                        }
                        "revoke" -> if (controllingPeerId == id) {
                            controllingPeerId = null
                            controlRole = RemoteControlRole.NONE
                            status = "$name 已收回远程控制权限"
                        }
                        "move", "down", "up", "wheel", "key", "text" -> {
                            if (share.active && activeControllerId == id) {
                                remoteInput.handle(msg, share.sourceId, share.sourceIsWindow, share.sourceIndex)
                            }
                        }
                    }
                }
            }
        }
    }
}
