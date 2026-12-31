package dev.runmeet

import androidx.compose.runtime.*
import dev.onvoid.webrtc.*
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.AudioOptions
import dev.onvoid.webrtc.media.video.*
import java.nio.ByteBuffer
import java.util.prefs.Preferences
import javax.swing.SwingUtilities
import okhttp3.*
import org.json.*

val prefs = Preferences.userRoot().node("dev/runmeet")
fun ui(run: () -> Unit) = SwingUtilities.invokeLater(run)

class Meeting(createFactory: () -> PeerConnectionFactory = { PeerConnectionFactory() }) {
    var title by mutableStateOf("")
    var status by mutableStateOf("")
    var connecting by mutableStateOf(false)
        private set
    val messages = mutableStateListOf<ChatMessage>()
    val peers = mutableStateMapOf<String, Peer>()
    private var socket: WebSocket? = null
    private var config = RTCConfiguration()
    private val factory by lazy(createFactory)
    private val audio by lazy { factory.createAudioTrack("mic", factory.createAudioSource(AudioOptions())).apply { setEnabled(false) } }
    private val camera by lazy { VideoDeviceSource() }
    private var selectedCamera: VideoDevice? = null
    val video by lazy { factory.createVideoTrack("camera", camera).apply { setEnabled(false) } }
    val share by lazy { Screen(factory) }
    var mic by mutableStateOf(false)
    var cam by mutableStateOf(false)
    var rotation by mutableIntStateOf(0)
    var mirrored by mutableStateOf(false)

    fun videoDevices() = runCatching { MediaDevices.getVideoCaptureDevices() }.getOrDefault(emptyList())

    fun selectCamera(device: VideoDevice) = attempt {
        if (cam) camera.stop()
        selectedCamera = device
        camera.setVideoCaptureDevice(device)
        if (cam) camera.start()
    }

    fun rotate() { rotation = (rotation + 90) % 360 }
    fun toggleMirror() { mirrored = !mirrored }

    fun attempt(action: () -> Unit) {
        runCatching(action).onFailure { status = it.message ?: "操作失败，请检查设备和连接" }
    }

    fun toggleMic() = attempt {
        audio.setEnabled(!mic)
        mic = !mic
        update()
    }

    fun toggleVideo() = attempt {
        if (cam) camera.stop() else {
            val device = selectedCamera ?: videoDevices().firstOrNull() ?: error("没有摄像头")
            selectedCamera = device
            camera.setVideoCaptureDevice(device)
            camera.start()
        }
        cam = !cam
        video.setEnabled(cam)
        update()
    }

    private fun state() = JSONObject().put("media", JSONArray(listOf(mic, cam, share.active))).put("canCrop", share.active)
    fun update() = peers.values.forEach { p -> attempt { p.send(state()); p.tune() } }
    fun chat(text: String) {
        peers.values.forEach { it.send(JSONObject().put("text", text)) }
        messages.add(ChatMessage(null, text))
    }

    fun leave(reason: String = "") {
        socket?.cancel(); socket = null
        peers.values.forEach { it.close() }
        peers.clear(); messages.clear()
        if (mic) audio.setEnabled(false)
        if (cam) { camera.stop(); video.setEnabled(false) }
        if (title.isNotEmpty()) share.stop()
        mic = false; cam = false; title = ""; status = reason; connecting = false
    }

    fun join(raw: String, nick: String) {
        socket?.cancel()
        status = ""
        socket = connect(raw, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) { ws.send(JSONObject().put("name", nick).toString()) }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) = ui {
                if (socket === ws) leave("连接中断，请核对地址、邀请及证书")
            }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) = ui { if (socket === ws) leave("会议结束") }
            override fun onMessage(ws: WebSocket, text: String) = ui {
                if (socket !== ws) return@ui
                attempt {
                    val msg = JSONObject(text)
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
                            title = msg.getString("title"); status = ""; connecting = false
                        }
                        "existing", "new" -> {
                            val p = Peer(id, msg.getString("name"))
                            peers[id] = p
                            if (msg.getString("kind") == "existing") p.offer()
                        }
                        "left" -> { peers.remove(id)?.close(); update() }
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
        private val tracks = listOf(audio, video, output.track)
        private var ready = false
        private val pending = mutableListOf<RTCIceCandidate>()
        private var visibleIndex = -1
        var visible by mutableStateOf<VideoTrack?>(null)
        var microphone by mutableStateOf(false)
        var cameraOn by mutableStateOf(false)
        var sharing by mutableStateOf(false)
        var canCrop by mutableStateOf(false)
        var recording by mutableStateOf(false)

        init { dc.registerObserver(this) }
        private fun dispatch(action: () -> Unit) = ui { if (peers[id] === this) attempt(action) }
        fun close() {
            dc.unregisterObserver(); dc.close(); dc.dispose()
            try {
                // close() alone leaves sender references alive past track.dispose().
                pc.senders.forEach { it.replaceTrack(null) }
            } finally {
                pc.close()
                share.remove(id)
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
            pc.transceivers.take(3).forEachIndexed { i, t ->
                val sender = t.sender
                val params = sender.parameters
                params.encodings.forEach { encoding ->
                    encoding.maxBitrate = when (i) {
                        0 -> 48000
                        1 -> if (share.active) 240000 else 750000
                        else -> minOf(share.profile.bps, 10000000 / peers.size.coerceAtLeast(1))
                    }
                    if (i == 2) encoding.maxFramerate = share.profile.fps.toDouble()
                }
                sender.setParameters(params)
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
        fun offer() {
            tracks.forEach { pc.addTransceiver(it, RTCRtpTransceiverInit().apply { direction = RTCRtpTransceiverDirection.SEND_RECV }) }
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
                    if (d.sdpType == RTCSdpType.OFFER) {
                        pc.transceivers.take(3).forEachIndexed { i, t ->
                            t.direction = RTCRtpTransceiverDirection.SEND_RECV
                            t.sender.replaceTrack(tracks[i])
                        }
                        pc.createAnswer(RTCAnswerOptions(), create)
                    }
                })
            }
        }
        override fun onIceCandidate(c: RTCIceCandidate) = dispatch {
            relay(JSONObject().put("candidate", JSONObject().put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).put("candidate", c.sdp)))
        }
        override fun onStateChange() = dispatch { if (dc.state == RTCDataChannelState.OPEN) update() }
        override fun onBufferedAmountChange(n: Long) {}
        override fun onMessage(b: RTCDataChannelBuffer) {
            if (b.binary) return
            val bytes = ByteArray(b.data.remaining()); b.data.get(bytes)
            dispatch {
                val msg = JSONObject(String(bytes, Charsets.UTF_8))
                msg.optJSONArray("media")?.let {
                    microphone = it.optBoolean(0)
                    cameraOn = it.optBoolean(1)
                    val index = if (it.optBoolean(2)) 2 else if (it.optBoolean(1)) 1 else -1
                    if (visibleIndex != index) {
                        visible = pc.transceivers.getOrNull(index)?.receiver?.track as? VideoTrack
                        visibleIndex = if (visible == null) -1 else index
                    }
                    sharing = index == 2
                    canCrop = sharing && msg.optBoolean("canCrop")
                    recording = msg.optBoolean("recording")
                }
                if (msg.has("text")) messages.add(ChatMessage(name, msg.optString("text")))
                if (msg.has("roi") && share.active) output.select(msg.optJSONArray("roi"))
            }
        }
    }
}
