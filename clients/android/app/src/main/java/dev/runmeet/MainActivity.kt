package dev.runmeet

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.Manifest.permission.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.*
import org.json.*
import org.webrtc.*
import java.nio.ByteBuffer

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("rooms", MODE_PRIVATE) }
    private var invite by mutableStateOf("")
    private var nick by mutableStateOf("")
    private var status by mutableStateOf("")
    private var titleText by mutableStateOf("")
    private var connecting by mutableStateOf(false)
    private val messages = mutableStateListOf<ChatMessage>()
    private val peers = mutableStateMapOf<String, Link>()
    private var socket: WebSocket? = null
    private var ice = listOf<PeerConnection.IceServer>()
    private val handler = Handler(Looper.getMainLooper())
    private val egl by lazy { EglBase.create() }
    private lateinit var factory: PeerConnectionFactory
    private var mic by mutableStateOf(false)
    private var cam by mutableStateOf(false)
    private var audio: AudioTrack? = null
    private var video: VideoTrack? = null
    private var capture: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var sound: AudioSource? = null
    private val scan = registerForActivityResult(ScanContract()) { result ->
        result.contents?.trim()?.let { value ->
            if (invitationAddress(value) == null) status = "这不是有效的会议二维码"
            else { invite = value; status = "" }
        }
    }
    private val permission = registerForActivityResult(RequestMultiplePermissions()) { result ->
        when {
            result[RECORD_AUDIO] == true -> toggle(true)
            result[CAMERA] == true -> toggle(false)
            else -> status = "未获得设备权限，请在系统设置中允许访问"
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
        factory=PeerConnectionFactory.builder().setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext,true,true)).setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        invite=intent.dataString ?: prefs.getString("invite","").orEmpty()
        nick=prefs.getString("name","").orEmpty()
        setContent {
            val inCall = titleText.isNotEmpty()
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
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
                        BackHandler(connecting) { leave("") }
                        Lobby(nick, { nick = it }, invite, { invite = it; status = "" }, "扫描二维码", {
                            if (cam) toggle(false)
                            scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false))
                        }, mic, cam, microphone, camera, status, connecting, { leave("") }, {
                            runCatching { joinRoom() }.onFailure { status = "请核对会议邀请" }
                        }, switchCam = ::switchCamera) { Picture(video) }
                    } else {
                        val room = remember { RoomState() }
                        BackHandler { room.back() }
                        val people = listOf(Person("self", "${nick.trim()}（我）", mic, cam) { Picture(video) }) +
                            peers.values.map { link ->
                                Person(link.id, link.label, link.media.optBoolean(0), link.media.optBoolean(1),
                                    link.sharing, link.recording) {
                                    link.selected?.let { track ->
                                        if (link.sharing) SharedScreen(track, egl.eglBaseContext, link.canCrop, link::requestZoom)
                                        else Picture(track)
                                    }
                                }
                            }
                        Room(room, titleText, people, messages, status, { status = "" }, microphone, camera,
                            { text -> broadcast(JSONObject().put("text", text)); messages.add(ChatMessage(null, text)) }, { leave("") }, switchCam = ::switchCamera)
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
    private fun toggle(isAudio:Boolean) {
        status = ""
        runCatching { setDevice(isAudio) }.onFailure { status = "打开设备失败，请检查权限或设备占用" }
    }
    private fun setDevice(isAudio: Boolean) {
        if(isAudio){
            if(audio==null){sound=factory.createAudioSource(MediaConstraints());audio=factory.createAudioTrack("mic",sound)}
            mic=!mic;audio?.setEnabled(mic)
        } else {
            if(capture==null){
                val cams=Camera2Enumerator(this)
                val device=cams.deviceNames.firstOrNull { cams.isFrontFacing(it) } ?: cams.deviceNames.firstOrNull() ?: error("没有摄像头")
                frontFacing = cams.isFrontFacing(device)
                capture=cams.createCapturer(device,null) ?: error("无法打开摄像头")
                source=factory.createVideoSource(false);helper=SurfaceTextureHelper.create("camera",egl.eglBaseContext)
                capture?.initialize(helper,applicationContext,source!!.capturerObserver)
                video=factory.createVideoTrack("camera",source)
            }
            if(!cam)capture?.startCapture(960,540,24) else capture?.stopCapture()
            cam=!cam
            video?.setEnabled(cam)
        }
        peers.values.forEach { it.attach() };broadcast(state())
    }
    private fun state()=JSONObject().put("media",JSONArray(listOf(mic,cam,false)))
    private fun broadcast(json:JSONObject)=peers.values.forEach { it.send(json) }
    private fun joinRoom(){
        require(nick.isNotBlank())
        socket?.cancel();status=""
        val user=nick.trim();val saved=invite
        socket=connect(saved,object:WebSocketListener(){
            override fun onOpen(ws:WebSocket,response:Response){ws.send(JSONObject().put("name",user).toString())}
            override fun onFailure(ws:WebSocket,t:Throwable,response:Response?){handler.post { if(socket===ws)leave("会议已结束或连接失败") }}
            override fun onClosing(ws:WebSocket,code:Int,reason:String){handler.post { if(socket===ws)leave("会议结束") }}
            override fun onMessage(ws:WebSocket,text:String){handler.post {
                if(socket!==ws)return@post
                val j=JSONObject(text);val id=j.optString("id")
                when(j.optString("kind")){
                    "ready"->{connecting=false;titleText=j.getString("title");prefs.edit().putString("invite",saved).putString("name",user).apply()
                        val servers=j.getJSONArray("ice");ice=List(servers.length()){i->val s=servers.getJSONObject(i);val urls=s.getJSONArray("urls");PeerConnection.IceServer.builder(List(urls.length()){urls.getString(it)}).setUsername(s.getString("username")).setPassword(s.getString("credential")).createIceServer()}}
                    "existing","new"->{val link=Link(id,j.getString("name"));peers[id]=link;if(j.getString("kind")=="existing")link.offer()}
                    "left"->peers.remove(id)?.close()
                    else->j.optJSONObject("data")?.let { peers[j.optString("from")]?.signal(it) }
                }
            }}
        })
        connecting = true
    }
    private inner class Link(val id:String,val label:String):PeerConnection.Observer,DataChannel.Observer {
        var selected by mutableStateOf<VideoTrack?>(null)
        var sharing by mutableStateOf(false)
        var canCrop by mutableStateOf(false)
        // Calling getTransceivers again disposes all previous receiver tracks on Android.
        private var channels = emptyList<RtpTransceiver>()
        val pc=factory.createPeerConnection(PeerConnection.RTCConfiguration(ice).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN },this)!!
        val dc=pc.createDataChannel("room",DataChannel.Init().apply { negotiated=true;this.id=0 })
        var closed=false
        var media by mutableStateOf(JSONArray())
        var recording by mutableStateOf(false)
        val pending=mutableListOf<IceCandidate>()
        var ready=false
        init { dc.registerObserver(this) }
        fun post(f:()->Unit){handler.post { if(!closed)f() }}
        fun close(){closed=true;dc.unregisterObserver();dc.dispose();pc.dispose()}
        fun attach() {
            if (channels.isEmpty()) channels = pc.transceivers.take(3)
            channels.forEachIndexed { i, t ->
                t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
                if (i < 2) t.sender.setTrack(if (i == 0) audio else video, false)
            }
        }
        fun offer(){pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO);repeat(2){pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)};attach();pc.createOffer(observer(),MediaConstraints())}
        fun relay(data:JSONObject){socket?.send(JSONObject().put("to",id).put("data",data).toString())}
        fun observer(done:()->Unit={}):SdpObserver=object:SdpObserver {
            override fun onCreateSuccess(s:SessionDescription){post { pc.setLocalDescription(observer { relay(JSONObject().put("sdp",JSONObject().put("type",s.type.canonicalForm()).put("sdp",s.description))) },s) }}
            override fun onSetSuccess()=post(done)
            override fun onSetFailure(error:String)=post { status = error }
            override fun onCreateFailure(error:String)=onSetFailure(error)
        }
        fun signal(j:JSONObject){
            j.optJSONObject("candidate")?.let { val c=IceCandidate(it.optString("sdpMid"),it.optInt("sdpMLineIndex"),it.optString("candidate"));if(ready)pc.addIceCandidate(c) else pending.add(c) }
            j.optJSONObject("sdp")?.let { val type=SessionDescription.Type.fromCanonicalForm(it.optString("type"));pc.setRemoteDescription(observer {
                ready=true;pending.forEach { c->pc.addIceCandidate(c) };pending.clear()
                if(type==SessionDescription.Type.OFFER){attach();pc.createAnswer(observer(),MediaConstraints())};select()
            },SessionDescription(type,it.optString("sdp"))) }
        }
        fun select() {
            sharing = media.optBoolean(2)
            val index = if (sharing) 2 else if (media.optBoolean(1)) 1 else -1
            selected = channels.getOrNull(index)?.receiver?.track() as? VideoTrack
        }
        fun requestZoom(message: JSONObject) {
            if (!closed && sharing && canCrop) send(message)
        }
        fun send(j:JSONObject){if(dc.state()==DataChannel.State.OPEN)dc.send(DataChannel.Buffer(ByteBuffer.wrap(j.toString().toByteArray()),false))}
        override fun onMessage(b: DataChannel.Buffer) {
            if (b.binary) return
            val bytes = ByteArray(b.data.remaining())
            b.data.get(bytes)
            post {
                val j = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: return@post
                j.optJSONArray("media")?.let {
                    media = it
                    recording = j.optBoolean("recording")
                    canCrop = j.optBoolean("canCrop")
                    select()
                }
                if (j.has("text")) messages.add(ChatMessage(label, j.optString("text")))
            }
        }
        override fun onStateChange()=post {send(state())}
        override fun onBufferedAmountChange(v:Long){}
        override fun onIceCandidate(c:IceCandidate)=post {relay(JSONObject().put("candidate",JSONObject().put("candidate",c.sdp).put("sdpMid",c.sdpMid).put("sdpMLineIndex",c.sdpMLineIndex)))}
        override fun onIceCandidatesRemoved(c:Array<out IceCandidate>){}
        override fun onSignalingChange(s:PeerConnection.SignalingState){}
        override fun onIceConnectionChange(s:PeerConnection.IceConnectionState){}
        override fun onIceConnectionReceivingChange(v:Boolean){}
        override fun onIceGatheringChange(s:PeerConnection.IceGatheringState){}
        override fun onAddStream(s:MediaStream){}
        override fun onRemoveStream(s:MediaStream){}
        override fun onDataChannel(d:DataChannel){}
        override fun onRenegotiationNeeded(){}
    }
    private fun leave(reason:String){
        connecting = false
        socket?.cancel();socket=null;peers.values.forEach {it.close()};peers.clear();messages.clear()
        if(cam)capture?.stopCapture();cam=false;mic=false;audio?.setEnabled(false);video?.setEnabled(false);titleText="";status=reason
    }
    override fun onDestroy(){leave("");capture?.dispose();helper?.dispose();audio?.dispose();video?.dispose();source?.dispose();sound?.dispose();factory.dispose();egl.release();super.onDestroy()}
}
