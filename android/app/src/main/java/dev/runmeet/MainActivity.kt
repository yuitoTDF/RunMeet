package dev.runmeet

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.Manifest.permission.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import javax.net.ssl.*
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
    private var chat by mutableStateOf("")
    private val messages = mutableStateListOf<String>()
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
    private val scan = registerForActivityResult(ScanContract()) { it.contents?.let { value -> invite=value } }
    private val permission = registerForActivityResult(RequestMultiplePermissions()) { result ->
        if(result[RECORD_AUDIO]==true) toggle(true)
        if(result[CAMERA]==true) toggle(false)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
        factory=PeerConnectionFactory.builder().setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext,true,true)).setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
        invite=intent.dataString ?: prefs.getString("invite","").orEmpty()
        nick=prefs.getString("name","").orEmpty()
        setContent { MaterialTheme {
            Scaffold { inset -> LazyColumn(Modifier.padding(inset).fillMaxSize().padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                item { Text(titleText.ifEmpty { "RunMeet" },style=MaterialTheme.typography.headlineLarge) }
                if(titleText.isEmpty()) {
                    item { OutlinedTextField(nick,{nick=it.take(24)},label={Text("名字")}) }
                    item { OutlinedTextField(invite,{invite=it.trim()},label={Text("入会邀请")}) }
                    item { FilledTonalButton(onClick={scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false))}) { Text("扫描二维码") } }
                    item { Button(onClick={runCatching { joinRoom() }.onFailure { status="邀请格式错误" }}) { Text("加入会议") } }
                    item { Text(status) }
                } else {
                    item { Row {
                        Button(onClick={permission.launch(arrayOf(RECORD_AUDIO))}) { Text(if(mic) "静音" else "开麦") }
                        FilledTonalButton(onClick={permission.launch(arrayOf(CAMERA))}) { Text(if(cam) "关相机" else "开相机") }
                        TextButton(onClick={leave("")}) { Text("离开") }
                    } }
                    if(cam) item { Picture(video) }
                    items(peers.keys.toList(),key={it}) { id -> peers[id]?.let { Text(it.label); Picture(it.selected) } }
                    item { OutlinedTextField(chat,{chat=it.take(1000)},label={Text("消息")});Button(onClick={if(chat.isNotBlank()){broadcast(JSONObject().put("text",chat));messages.add("我：$chat");chat=""}}){Text("发送")} }
                    items(messages.reversed()) { Text(it) }
                }
            } }
        } }
    }
    @Composable fun Picture(track: VideoTrack?) {
        if(track==null)return
        key(track) {
            val view=remember { SurfaceViewRenderer(this).apply { init(egl.eglBaseContext,null) } }
            AndroidView(factory={view},modifier=Modifier.fillMaxWidth().height(210.dp))
            DisposableEffect(track) { track.addSink(view);onDispose { runCatching { track.removeSink(view) };view.release() } }
        }
    }
    private fun toggle(isAudio:Boolean) {
        if(titleText.isEmpty()) return
        if(isAudio){
            if(audio==null){sound=factory.createAudioSource(MediaConstraints());audio=factory.createAudioTrack("mic",sound)}
            mic=!mic;audio?.setEnabled(mic)
        } else {
            if(capture==null){
                val cams=Camera2Enumerator(this)
                val device=cams.deviceNames.firstOrNull { cams.isFrontFacing(it) } ?: cams.deviceNames.firstOrNull() ?: return
                capture=cams.createCapturer(device,null) ?: return
                source=factory.createVideoSource(false);helper=SurfaceTextureHelper.create("camera",egl.eglBaseContext)
                capture?.initialize(helper,applicationContext,source!!.capturerObserver)
                video=factory.createVideoTrack("camera",source)
            }
            cam=!cam
            if(cam)capture?.startCapture(960,540,24) else capture?.stopCapture()
            video?.setEnabled(cam)
        }
        peers.values.forEach { it.attach() };broadcast(state())
    }
    private fun state()=JSONObject().put("media",JSONArray(listOf(mic,cam,false)))
    private fun broadcast(json:JSONObject)=peers.values.forEach { it.send(json) }
    private fun joinRoom(){
        require(nick.isNotBlank())
        val (_,addr,token,pin)=Regex("runmeet://([0-9.]+:[0-9]{1,5})/([A-Za-z0-9_-]{32})#([0-9a-f]{64})").matchEntire(invite.removePrefix("https://runmeet.stream/#"))!!.groupValues
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String){throw CertificateException()}
            override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String){
                val actual=MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).joinToString(""){"%02x".format(it)}
                if(actual!=pin)throw CertificateException("fingerprint")
            }
        }
        val tls=SSLContext.getInstance("TLS").apply { init(null,arrayOf(trust),null) }
        val client=OkHttpClient.Builder().sslSocketFactory(tls.socketFactory,trust).followRedirects(false).build()
        val req=Request.Builder().url("wss://$addr/join").header("Authorization","Bearer $token").build()
        socket?.cancel();status="正在连接…"
        val user=nick.trim();val saved=invite
        socket=client.newWebSocket(req,object:WebSocketListener(){
            override fun onOpen(ws:WebSocket,response:Response){ws.send(JSONObject().put("name",user).toString())}
            override fun onFailure(ws:WebSocket,t:Throwable,response:Response?){handler.post { if(socket===ws)leave("会议已结束或连接失败") }}
            override fun onClosing(ws:WebSocket,code:Int,reason:String){handler.post { if(socket===ws)leave("会议结束") }}
            override fun onMessage(ws:WebSocket,text:String){handler.post {
                if(socket!==ws)return@post
                val j=JSONObject(text);val id=j.optString("id")
                when(j.optString("kind")){
                    "ready"->{titleText=j.getString("title");prefs.edit().putString("invite",saved).putString("name",user).apply()
                        val servers=j.getJSONArray("ice");ice=List(servers.length()){i->val s=servers.getJSONObject(i);val urls=s.getJSONArray("urls");PeerConnection.IceServer.builder(List(urls.length()){urls.getString(it)}).setUsername(s.getString("username")).setPassword(s.getString("credential")).createIceServer()}}
                    "existing","new"->{val link=Link(id,j.getString("name"));peers[id]=link;if(j.getString("kind")=="existing")link.offer()}
                    "left"->peers.remove(id)?.close()
                    else->j.optJSONObject("data")?.let { peers[j.optString("from")]?.signal(it) }
                }
            }}
        })
    }
    private inner class Link(val id:String,val label:String):PeerConnection.Observer,DataChannel.Observer {
        var selected by mutableStateOf<VideoTrack?>(null)
        val pc=factory.createPeerConnection(PeerConnection.RTCConfiguration(ice).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN },this)!!
        val dc=pc.createDataChannel("room",DataChannel.Init().apply { negotiated=true;this.id=0 })
        var closed=false
        var media=JSONArray()
        val pending=mutableListOf<IceCandidate>()
        var ready=false
        init { dc.registerObserver(this) }
        fun post(f:()->Unit){handler.post { if(!closed)f() }}
        fun close(){closed=true;dc.unregisterObserver();dc.dispose();pc.dispose()}
        fun attach(){pc.transceivers.take(3).forEachIndexed { i,t->t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV);t.sender.setTrack(when(i){0->audio;1->video;else->null},false) }}
        fun offer(){pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO);repeat(2){pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)};attach();pc.createOffer(observer(),MediaConstraints())}
        fun relay(data:JSONObject){socket?.send(JSONObject().put("to",id).put("data",data).toString())}
        fun observer(done:()->Unit={}):SdpObserver=object:SdpObserver {
            override fun onCreateSuccess(s:SessionDescription){post { pc.setLocalDescription(observer { relay(JSONObject().put("sdp",JSONObject().put("type",s.type.canonicalForm()).put("sdp",s.description))) },s) }}
            override fun onSetSuccess()=post(done)
            override fun onSetFailure(error:String)=post { messages.add(error) }
            override fun onCreateFailure(error:String)=onSetFailure(error)
        }
        fun signal(j:JSONObject){
            j.optJSONObject("candidate")?.let { val c=IceCandidate(it.optString("sdpMid"),it.optInt("sdpMLineIndex"),it.optString("candidate"));if(ready)pc.addIceCandidate(c) else pending.add(c) }
            j.optJSONObject("sdp")?.let { val type=SessionDescription.Type.fromCanonicalForm(it.optString("type"));pc.setRemoteDescription(observer {
                ready=true;pending.forEach { c->pc.addIceCandidate(c) };pending.clear()
                if(type==SessionDescription.Type.OFFER){attach();pc.createAnswer(observer(),MediaConstraints())};select()
            },SessionDescription(type,it.optString("sdp"))) }
        }
        fun select(){val index=if(media.optBoolean(2))2 else if(media.optBoolean(1))1 else return run { selected=null };selected=pc.transceivers.getOrNull(index)?.receiver?.track() as? VideoTrack}
        fun send(j:JSONObject){if(dc.state()==DataChannel.State.OPEN)dc.send(DataChannel.Buffer(ByteBuffer.wrap(j.toString().toByteArray()),false))}
        override fun onMessage(b:DataChannel.Buffer){if(b.binary)return;val bytes=ByteArray(b.data.remaining());b.data.get(bytes);post { val j=runCatching { JSONObject(String(bytes)) }.getOrNull()?:return@post;j.optJSONArray("media")?.let {media=it;select()};if(j.has("text"))messages.add("$label：${j.optString("text")}") }}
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
        socket?.cancel();socket=null;peers.values.forEach {it.close()};peers.clear();messages.clear()
        if(cam)capture?.stopCapture();cam=false;mic=false;audio?.setEnabled(false);video?.setEnabled(false);titleText="";status=reason
    }
    override fun onDestroy(){leave("");capture?.dispose();helper?.dispose();audio?.dispose();video?.dispose();source?.dispose();sound?.dispose();factory.dispose();egl.release();super.onDestroy()}
}
