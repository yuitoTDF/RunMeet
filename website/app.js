const $ = (s) => document.querySelector(s),
  peers = new Map(),
  local = new MediaStream(),
  tracks = [null, null, null];
let socket,
  ice,
  myID,
  me,
  scanning,
  draw = false,
  recorder,
  audioMix,
  stopping = false,
  activeInvite = "";
const saved = JSON.parse(localStorage.rooms || "[]");
$("#name").value = localStorage.nick || "";
for (const entry of saved) {
  const b = document.createElement("button");
  b.textContent =
    entry.title +
    " · " +
    entry.invite.replace("https://runmeet.stream/#", "").split("/")[2];
  b.onclick = () => {
    field.value = entry.invite;
    refreshInvite();
  };
  $("#saved").append(b);
}
if (saved.length) {
  const b = document.createElement("button");
  b.textContent = "清空历史";
  b.onclick = () => {
    localStorage.removeItem("rooms");
    $("#saved").replaceChildren();
  };
  $("#saved").append(b);
}
function notice(t) {
  $("#status").textContent = t;
}
function stopScan() {
  scanning?.getTracks().forEach((t) => t.stop());
  scanning = null;
  $(".scan").hidden = true;
  $("#camera").textContent = "扫码入会";
}
function decode(src) {
  const c = document.createElement("canvas"),
    x = c.getContext("2d"),
    w = src.videoWidth || src.width,
    h = src.videoHeight || src.height;
  if (!w) return false;
  c.width = Math.min(1280, w);
  c.height = Math.round((h * c.width) / w);
  x.drawImage(src, 0, 0, c.width, c.height);
  const q = jsQR(
    x.getImageData(0, 0, c.width, c.height).data,
    c.width,
    c.height,
  );
  if (!q) return false;
  stopScan();
  $("#invite").value = q.data;
  refreshInvite();
  notice("请核对地址后加入");
  return true;
}
$("#image").onchange = async (e) => {
  try {
    if (!decode(await createImageBitmap(e.target.files[0])))
      notice("未识别到二维码");
  } catch {
    notice("图片读取失败");
  }
};
$("#camera").onclick = async () => {
  if (scanning) return stopScan();
  try {
    const v = $("#video");
    scanning = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: "environment" },
    });
    v.srcObject = scanning;
    $(".scan").hidden = false;
    $("#camera").textContent = "停止扫描";
    await v.play();
    const scan = () => {
      if (scanning && !decode(v)) setTimeout(scan, 250);
    };
    scan();
  } catch (e) {
    stopScan();
    notice(e.message);
  }
};
$("#join").onclick = () => {
  stopScan();
  const invite = $("#invite").value.trim(),
    name = $("#name").value.trim();
  if (!name || !invite) return notice("请输入名字和邀请");
  $("#join").disabled = true;
  notice("正在验证邀请…");
  if(!refreshInvite()) {$("#join").disabled=false;return notice("无效邀请")}
 const url=new URL($("#launch").getAttribute("href"));
 socket=new WebSocket('wss://'+url.host+'/join');
 socket.onopen=()=>socket.send(JSON.stringify({name,token:url.pathname.slice(1)}));
  let error = "";
  socket.onclose = () => {
    if (myID) return leave("会议已结束或连接中断");
    notice(error || "连接失败或邀请已失效，请核对服务器证书和地址");
    $("#join").disabled = false;
  };
  socket.onmessage = (e) => {
    const m = JSON.parse(e.data);
    if (m.error) {
      error = m.error;
      return;
    }
    if (m.kind === "ready") {
      myID = m.id;
      ice = m.ice;
      $("#connect").hidden = true;
      $("#meeting").hidden = false;
      $("#meetingTitle").textContent = m.title;
      activeInvite = invite;
      $("#profileName").value = name;
      $("#profileLabel").textContent = name;
      $("#profileAvatar").textContent = name.slice(0, 1).toUpperCase() || "我";
      me = tile(myID, name + " · 我", local, true);
      count();
      localStorage.nick = name;
      localStorage.rooms = JSON.stringify(
        [
          { invite, title: m.title },
          ...saved.filter((x) => x.invite !== invite),
        ].slice(0, 8),
      );
      return;
    }
    if (["new", "existing"].includes(m.kind))
      return connect(m, m.kind === "existing");
    if (m.kind === "left") {
      const p = peers.get(m.id);
      p?.pc.close();
      p?.el.remove();
      peers.delete(m.id);
      count();
      return;
    }
    const p = peers.get(m.from);
    if (p)
      p.queue = p.queue
        .then(() => p.signal(m.data))
        .catch((e) => log(e.message));
  };
};
function count() {
  $("#participants").textContent = peers.size + 1 + " 人";
}
function log(text) {
  const d = document.createElement("div");
  d.className = "message";
  d.textContent = text;
  $("#messages").append(d);
  d.scrollIntoView({ block: "nearest" });
  return d;
}
function tile(id, name, stream, self) {
  const el = document.createElement("div");
  el.className = "self";
  el.innerHTML =
    '<video autoplay playsinline></video><canvas width="1280" height="720"></canvas><span></span>';
  $("#tiles").append(el);
  el.querySelector("span").textContent = name;
  const v = el.querySelector("video");
  v.muted = self;
  v.srcObject = stream;
  const c = el.querySelector("canvas");
  let last;
  c.onpointerdown = (e) => {
    c.setPointerCapture(e.pointerId);
    last = point(e, c);
  };
  c.onpointermove = (e) => {
    if (!last || !draw) return;
    const next = point(e, c),
      msg = { line: [...last, ...next], id };
    stroke(el, msg.line);
    broadcast(msg);
    last = next;
  };
  c.onlostpointercapture = () => (last = null);
  return el;
}
function point(e, c) {
  const r = c.getBoundingClientRect(),
    s = Math.min(r.width / 1280, r.height / 720);
  return [
    (e.clientX - r.left - r.width / 2) / s + 640,
    (e.clientY - r.top - r.height / 2) / s + 360,
  ];
}
function stroke(el, l) {
  if (!el) return;
  const x = el.querySelector("canvas").getContext("2d");
  x.strokeStyle = "#ffcd48";
  x.lineWidth = 5;
  x.lineCap = "round";
  x.beginPath();
  x.moveTo(l[0], l[1]);
  x.lineTo(l[2], l[3]);
  x.stroke();
}
function clearInk() {
  document
    .querySelectorAll(".tiles canvas")
    .forEach((c) => c.getContext("2d").clearRect(0, 0, 1280, 720));
}
$("#clear").onclick = () => {
  clearInk();
  broadcast({ clear: true });
};
$("#annotate").onclick = () => {
  draw = !draw;
  $("#tiles").classList.toggle("drawing", draw);
  $("#annotate").classList.toggle("on", draw);
};
function state() {
  return { media: tracks.map(Boolean), recording: !!recorder };
}
function connect({ id, name }, caller) {
  const pc = new RTCPeerConnection({
      iceServers: ice,
      bundlePolicy: "max-bundle",
    }),
    stream = new MediaStream(),
    el = tile(id, name, stream, false),
    dc = pc.createDataChannel("room", { negotiated: true, id: 0 });
  dc.binaryType = "arraybuffer";
  const p = { pc, dc, name, el, queue: Promise.resolve() };
  peers.set(id, p);
  count();
  const send = (data) => socket.send(JSON.stringify({ to: id, data }));
  const tx = !caller
    ? []
    : ["audio", "video", "video"].map((kind, i) =>
        pc.addTransceiver(tracks[i] || kind, {
          direction: "sendrecv",
          sendEncodings: [{ maxBitrate: [48000, 650000, 1300000][i] }],
        }),
      );
  p.tx = tx;
  const remote = [];
  function render() {
    const [mic, cam, screen] = p.media || [];
    const visible = remote[screen ? 2 : 1];
    for (const t of stream.getVideoTracks())
      if (t !== visible || !(cam || screen)) stream.removeTrack(t);
    if ((cam || screen) && visible) stream.addTrack(visible);
    el.classList.toggle("present", !!screen);
    el.querySelector("span").textContent =
      name + (!mic ? " · 静音" : "") + (p.recording ? " · 录制中" : "");
  }
  pc.ontrack = (e) => {
    const i = pc.getTransceivers().indexOf(e.transceiver);
    remote[i] = e.track;
    if (!i) {
      stream.addTrack(e.track);
      mixAudio(e.track);
    }
    render();
  };
  pc.onicecandidate = (e) => {
    if (e.candidate) send({ candidate: e.candidate });
  };
  const offer = async (restart) => {
    await pc.setLocalDescription(await pc.createOffer({ iceRestart: restart }));
    send({ sdp: pc.localDescription });
  };
  pc.onconnectionstatechange = () => {
    if (pc.connectionState === "failed") {
      log(name + " 连接失败，正在尝试重连");
      if (caller) offer(true).catch((e) => log(e.message));
    }
  };
  const pending = [];
  p.signal = async (m) => {
    if (m.sdp) {
      await pc.setRemoteDescription(m.sdp);
      for (const c of pending.splice(0)) await pc.addIceCandidate(c);
      if (m.sdp.type === "offer") {
        if (!tx.length) {
          tx.push(...pc.getTransceivers());
          for (const [i, t] of tx.entries()) {
            t.direction = "sendrecv";
            await t.sender.replaceTrack(tracks[i]);
          }
        }
        await pc.setLocalDescription(await pc.createAnswer());
        send({ sdp: pc.localDescription });
      }
    } else if (m.candidate) {
      if (pc.remoteDescription) await pc.addIceCandidate(m.candidate);
      else pending.push(m.candidate);
    }
  };
  dc.onopen = () => {
    dc.send(JSON.stringify(state()));
    log(name + " 已连接");
  };
  dc.onmessage = (e) => receive(p, e.data, render);
  if (caller) p.queue = offer(false).catch((e) => log(e.message));
}
function channels() {
  return [...peers.values()]
    .map((p) => p.dc)
    .filter((dc) => dc.readyState === "open");
}
function broadcast(m) {
  for (const dc of channels()) dc.send(JSON.stringify(m));
}
function receive(p, data, render) {
  if (typeof data !== "string") {
    const f = p.file;
    if (!f || !data.byteLength) return;
    if ((f.got += data.byteLength) > f.size) {
      p.file = null;
      return;
    }
    f.parts.push(data);
    if (f.got === f.size) {
      const a = document.createElement("a");
      a.download = f.name;
      a.textContent = f.name;
      a.href = URL.createObjectURL(new Blob(f.parts));
      log(p.name + " 投递了 ").append(a);
      p.file = null;
    }
    return;
  }
  const m = JSON.parse(data);
  if (m.text) log(p.name + "：" + m.text);
  else if (m.media) {
    p.media = m.media;
    p.recording = m.recording;
    render();
  } else if (m.line) stroke(m.id === myID ? me : peers.get(m.id)?.el, m.line);
  else if (m.clear) clearInk();
  else if (m.size > 0 && m.size <= 32 * 1024 * 1024)
    p.file = { name: m.name, size: m.size, got: 0, parts: [] };
}
$(".chat").onsubmit = (e) => {
  e.preventDefault();
  const text = $("#chat").value.trim();
  if (text && channels().length) {
    broadcast({ text });
    log("我：" + text);
    $("#chat").value = "";
  } else if (text) log("暂无已连接的参会者");
};
$("#file").onchange = async (e) => {
  const input = e.target,
    f = input.files[0],
    targets = channels();
  input.value = "";
  if (!targets.length) return log("暂无接收者");
  if (!f?.size || f.size > 32 * 1024 * 1024)
    return log("请选择 1 字节至 32 MiB 的文件");
  input.disabled = true;
  const d = log("正在投递 " + f.name);
  try {
    await Promise.all(
      targets.map(async (dc) => {
        dc.send(JSON.stringify({ name: f.name, size: f.size }));
        for (let i = 0; i < f.size; i += 16384) {
          while (dc.bufferedAmount > 262144 && dc.readyState === "open")
            await new Promise((r) => setTimeout(r, 25));
          if (dc.readyState !== "open") throw Error();
          dc.send(await f.slice(i, i + 16384).arrayBuffer());
        }
      }),
    );
    d.textContent = "已发送 " + f.name;
  } catch {
    d.textContent = "部分投递失败";
  } finally {
    input.disabled = false;
  }
};
async function setTrack(i, t) {
  const old = tracks[i];
  tracks[i] = t;
  old?.stop();
  if (t)
    t.onended = () => {
      if (tracks[i] === t) setTrack(i, null);
    };
  local.getTracks().forEach((x) => local.removeTrack(x));
  for (const x of [tracks[0], tracks[2] || tracks[1]]) if (x) local.addTrack(x);
  if (!i && t) mixAudio(t);
  me.classList.toggle("present", !!tracks[2]);
  const b = $(["#mic", "#cam", "#screen"][i]);
  b.classList.toggle("on", !!t);
  b.textContent = (
    t
      ? ["关闭麦克风", "关闭摄像头", "停止共享"]
      : ["打开麦克风", "打开摄像头", "共享屏幕"]
  )[i];
  await Promise.all(
    [...peers.values()].map((p) => p.tx[i]?.sender.replaceTrack(t)),
  );
  broadcast(state());
}
["#mic", "#cam", "#screen"].forEach(
  (s, i) =>
    ($(s).onclick = async () => {
      const b = $(s);
      b.disabled = true;
      try {
        if (tracks[i]) await setTrack(i, null);
        else {
          const stream = await (i === 2
            ? navigator.mediaDevices.getDisplayMedia({
                video: { frameRate: 15, width: { max: 1920 } },
              })
            : navigator.mediaDevices.getUserMedia(
                i
                  ? { video: { width: 960, height: 540, frameRate: 24 } }
                  : {
                      audio: {
                        echoCancellation: true,
                        noiseSuppression: true,
                        autoGainControl: true,
                      },
                    },
              ));
          await setTrack(i, stream.getTracks()[0]);
        }
      } catch (e) {
        log(e.message);
      } finally {
        b.disabled = false;
      }
    }),
);
function leave(msg) {
  if (stopping) return;
  stopping = true;
  socket.close();
  for (const p of peers.values()) p.pc.close();
  tracks.forEach((t) => t?.stop());
  if (recorder && recorder.state !== "inactive") {
    recorder.addEventListener("stop", () =>
      setTimeout(() => location.reload(), 900),
    );
    recorder.stop();
  } else {
    if (msg) sessionStorage.reason = msg;
    location.reload();
  }
}
$("#leave").onclick = () => leave();
if (sessionStorage.reason) {
  notice(sessionStorage.reason);
  delete sessionStorage.reason;
}
const field = $("#invite"),
  prefix = "https://runmeet.stream/#";
function refreshInvite() {
  const value = field.value.trim(),
    uri = value.startsWith(prefix) ? value.slice(prefix.length) : value;
  const m = /^runmeet:\/\/([0-9.]+:\d{1,5})\/[\w-]{32}#[a-f0-9]{64}$/.exec(uri);
  $("#launch").hidden = !m;
  $("#launch").href = m ? uri : "";
  $("#destination").textContent = m ? `会议服务器 · ${m[1]}` : "";
  return !!m;
}
function fromLink() {
  if (!location.hash) return;
  field.value = prefix + location.hash.slice(1);
  history.replaceState(null, "", "/");
  if (!refreshInvite()) return notice("邀请链接格式错误");
  $("#name").focus();
}
if (location.hostname === "runmeet.stream") {
  $("#handoff").hidden = false;
  $("#join").textContent = "在网页加入";
  $("#connect > p").textContent =
    "直接连接会议服务器。网页入会需要浏览器信任的 IP 证书，自签名服务器请使用客户端。";
}
field.oninput = refreshInvite;
window.addEventListener("hashchange", fromLink);
fromLink();

const stage = $("#stage"), sidePanel = $("#sidePanel");
for (const button of document.querySelectorAll("[data-layout]")) {
  button.onclick = () => {
    const layout = button.dataset.layout;
    stage.className = "stage layout-" + layout + (sidePanel.hidden ? " side-collapsed" : "");
    document.querySelectorAll("[data-layout]").forEach((b) => b.classList.toggle("active", b === button));
  };
}
function setSidePanel(open) {
  sidePanel.hidden = !open;
  stage.classList.toggle("side-collapsed", !open);
  $("#toggleSidePanel").textContent = open ? "隐藏侧栏" : "显示侧栏";
  $("#toggleSidePanel").setAttribute("aria-expanded", String(open));
}
$("#toggleSidePanel").onclick = () => setSidePanel(sidePanel.hidden);
$("#closeSidePanel").onclick = () => setSidePanel(false);
$("#profileButton").onclick = () => { $("#profilePanel").hidden = !$("#profilePanel").hidden; };
$("#closeProfile").onclick = () => { $("#profilePanel").hidden = true; };
$("#profileName").oninput = (e) => {
  const name = e.target.value.trim();
  if (!name) return;
  localStorage.nick = name;
  $("#profileLabel").textContent = name;
  $("#profileAvatar").textContent = name.slice(0, 1).toUpperCase();
  if (me) me.querySelector("span").textContent = name + " · 我";
};
$("#profileAvatarInput").onchange = (e) => {
  const file = e.target.files?.[0];
  if (!file) return;
  const reader = new FileReader();
  reader.onload = () => {
    localStorage.avatar = reader.result;
    $("#profileAvatar").innerHTML = `<img alt="个人头像" src="${reader.result}">`;
  };
  reader.readAsDataURL(file);
};
if (localStorage.avatar) $("#profileAvatar").innerHTML = `<img alt="个人头像" src="${localStorage.avatar}">`;
$("#shareInvite").onclick = async () => {
  const invite = activeInvite || field.value.trim();
  if (!invite) return log("暂无可分享的邀请链接");
  try {
    if (navigator.share) await navigator.share({ title: $("#meetingTitle").textContent || "RunMeet 会议", text: invite });
    else { await navigator.clipboard.writeText(invite); log("邀请链接已复制，可直接发送给参会者"); }
  } catch (e) {
    if (e.name !== "AbortError") log("邀请链接复制失败，请手动复制");
  }
};
