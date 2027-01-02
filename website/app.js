const $ = (s) => document.querySelector(s),
  peers = new Map(),
  local = new MediaStream(),
  tracks = [null, null, null];
let socket,
  ice,
  myID,
  me,
  meCam,
  meScreen,
  scanning,
  draw = false,
  hand = false,
  chimeAudio,
  avatar = localStorage.avatar || "",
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
const jpegPrefix = "data:image/jpeg;base64,";
function showAvatar(el, data) {
  const box = el.querySelector(".avatar");
  const initial = box.dataset.initial;
  box.textContent = initial;
  if (!data) return;
  const img = new Image();
  img.alt = "";
  img.hidden = true;
  img.onload = () => {
    if (img.naturalWidth > 128 || img.naturalHeight > 128) return;
    if (img.parentNode === box) {
      box.replaceChildren(img);
      img.hidden = false;
    }
  };
  box.append(img);
  img.src = jpegPrefix + data;
}
function updateAvatar(data) {
  avatar = data;
  const preview = $("#avatarPreview");
  preview.hidden = $("#clearAvatar").hidden = !data;
  if (data) {
    localStorage.avatar = data;
    preview.src = jpegPrefix + data;
  } else {
    localStorage.removeItem("avatar");
    preview.removeAttribute("src");
  }
  if (me) {
    showAvatar(me, data);
    broadcast({ avatar });
  }
}
function validAvatar(data) {
  return typeof data === "string" && data.length <= 12000 &&
    (!data || /^\/9j\/[A-Za-z0-9+/]*={0,2}$/.test(data));
}
updateAvatar(validAvatar(avatar) ? avatar : "");
$("#chooseAvatar").onclick = () => $("#avatar").click();
$("#clearAvatar").onclick = () => updateAvatar("");
$("#avatar").onchange = async (e) => {
  const file = e.target.files[0];
  if (!file) return;
  e.target.value = "";
  let img;
  $("#chooseAvatar").disabled = $("#clearAvatar").disabled = true;
  try {
    img = await createImageBitmap(file);
    const c = document.createElement("canvas"), ctx = c.getContext("2d");
    const side = Math.min(img.width, img.height);
    for (const size of [128, 96, 64]) {
      c.width = c.height = size;
      ctx.fillStyle = "white";
      ctx.fillRect(0, 0, size, size);
      ctx.drawImage(img, (img.width - side) / 2, (img.height - side) / 2,
        side, side, 0, 0, size, size);
      const data = c.toDataURL("image/jpeg", 0.78).slice(jpegPrefix.length);
      if (data && validAvatar(data)) return updateAvatar(data);
    }
    throw Error();
  } catch {
    (me ? log : notice)("头像读取失败，请选择其他图片");
  } finally {
    img?.close();
    $("#chooseAvatar").disabled = $("#clearAvatar").disabled = false;
  }
};
function chime(joining) {
  if (chimeAudio?.state !== "running") return;
  const ctx = chimeAudio, start = ctx.currentTime;
  const tone = ctx.createOscillator(), gain = ctx.createGain();
  tone.frequency.setValueAtTime(joining ? 550 : 825, start);
  tone.frequency.exponentialRampToValueAtTime(joining ? 825 : 550, start + 0.16);
  gain.gain.setValueAtTime(0, start);
  gain.gain.linearRampToValueAtTime(0.07, start + 0.015);
  gain.gain.exponentialRampToValueAtTime(0.0001, start + 0.28);
  tone.connect(gain).connect(ctx.destination);
  tone.start(start);
  tone.stop(start + 0.3);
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
function showCertHelper(host) {
  const card = $("#certHelper");
  if (!card || !host) return;
  const url = "https://" + host + "/";
  $("#certOpen").href = url;
  $("#certOpen").textContent = "打开 " + url + " 去信任证书 ↗";
  card.dataset.url = url;
  card.hidden = false;
}
function hideCertHelper() {
  const card = $("#certHelper");
  if (card) card.hidden = true;
}
$("#certRetry")?.addEventListener("click", () => {
  hideCertHelper();
  $("#join").click();
});
$("#certCopy")?.addEventListener("click", async () => {
  const url = $("#certHelper")?.dataset.url;
  if (!url) return;
  try {
    await navigator.clipboard.writeText(url);
    $("#certCopy").textContent = "已复制";
    setTimeout(() => ($("#certCopy").textContent = "复制地址"), 1500);
  } catch {
    notice("请长按上方按钮复制地址");
  }
});
$("#join").onclick = () => {
  stopScan();
  hideCertHelper();
  const invite = $("#invite").value.trim(),
    name = $("#name").value.trim();
  if (!name || !invite) return notice("请输入名字和邀请");
  $("#join").disabled = true;
  notice("正在验证邀请…");
  if(!refreshInvite()) {$("#join").disabled=false;return notice("无效邀请")}
  // Unlock notification audio in the join gesture, not a later socket callback.
  try {
    chimeAudio ??= new AudioContext();
    chimeAudio.resume().catch(() => {});
  } catch { /* Audio is optional. */ }
  const url = new URL($("#launch").getAttribute("href"));
 socket=new WebSocket('wss://'+url.host+'/join');
 socket.onopen=()=>socket.send(JSON.stringify({name,token:url.pathname.slice(1)}));
  let error = "";
  let opened = false;
  socket.addEventListener("open", () => { opened = true; });
  socket.onclose = () => {
    if (myID) return leave("会议已结束或连接中断");
    notice(error || "连接失败或邀请已失效，请核对服务器证书和地址");
    if (!error && !opened) showCertHelper(url.host);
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
      $(".stage aside").prepend($(".avatar-picker"));
      me = tile(myID, name + " · 我", local, true);
      meCam = tile(myID, name + " · 我（摄像头）", local, true);
      meScreen = tile(myID, name + " · 我（共享）", local, true);
      meCam.hidden = meScreen.hidden = true;
      showAvatar(me, avatar);
      showAvatar(meCam, avatar);
      showAvatar(meScreen, avatar);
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
    if (["new", "existing"].includes(m.kind)) {
      if (m.kind === "new") chime(true);
      return connect(m, m.kind === "existing");
    }
    if (m.kind === "left") {
      const p = peers.get(m.id);
      if (!p) return;
      chime(false);
      p.pc.close();
      for (const el of p.els || [p.el]) { el.dispose(); el.remove(); }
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
  const raised = [hand ? "我" : "", ...[...peers.values()].filter((p) => p.hand).map((p) => p.name)].filter(Boolean);
  $("#hands").textContent = raised.length ? ` · ✋ ${raised.length} 人：${raised.join("、")}` : "";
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
  el.className = "self compact";
  el.dataset.id = id;
  el.innerHTML = `
    <div class="frame">
      <video autoplay playsinline></video>
      <canvas width="1280" height="720"></canvas>
    </div>
    <div class="avatar" aria-hidden="true"></div>
    <span></span>
    <b class="hand-badge" role="status" hidden>✋ 举手</b>
    <div class="zoom-bar">
      <button type="button" data-z="-">−</button>
      <button type="button" data-z="0">100%</button>
      <button type="button" data-z="+">+</button>
    </div>`;
  $("#tiles").append(el);
  const box = el.querySelector(".avatar");
  box.dataset.initial = box.textContent = Array.from(name)[0];
  const frame = el.querySelector(".frame");
  el.querySelector("span").textContent = name;
  const v = el.querySelector("video");
  v.muted = self;
  v.srcObject = stream;
  const c = el.querySelector("canvas");
  const zReset = el.querySelector('[data-z="0"]');
  // Both viewports use normalized coordinates in the original, uncropped video.
  const full = { x: 0, y: 0, s: 1 };
  let zoom = full, source = 0, pending, debounce, fallback, frameCallback;
  el.videoRegion = full;
  function fit() {
    if (!source || !v.videoWidth || !v.videoHeight) return;
    const scale = Math.min(el.clientWidth / v.videoWidth, el.clientHeight / v.videoHeight);
    frame.style.width = v.videoWidth * scale + "px";
    frame.style.height = v.videoHeight * scale + "px";
  }
  const observer = new ResizeObserver(fit);
  observer.observe(el);
  function transform(region) {
    if (region === zoom) return "";
    const dx = (region.x - zoom.x) * zoom.s * 100;
    const dy = (region.y - zoom.y) * zoom.s * 100;
    return `translate(${dx}%, ${dy}%) scale(${zoom.s / region.s})`;
  }
  function paint() {
    v.style.transform = transform(el.videoRegion);
    c.style.transform = transform(full);
    el.classList.toggle("zoomed", zoom.s > 1);
    zReset.textContent = Math.round(zoom.s * 100) + "%";
    syncRoi();
  }
  function cancelRoi() {
    clearTimeout(debounce);
    clearTimeout(fallback);
    if (frameCallback != null) v.cancelVideoFrameCallback(frameCallback);
    frameCallback = pending = null;
  }
  function acceptRoi() {
    if (!pending) return;
    el.videoRegion = pending;
    cancelRoi();
    paint();
  }
  v.onresize = () => {
    fit();
    if (v.videoWidth) acceptRoi();
  };
  function syncRoi() {
    clearTimeout(debounce);
    const p = peers.get(id);
    if (source !== 2 || !p?.canCrop || pending || zoom === el.videoRegion) return;
    // Serialize requests: resize carries no ID. Restore a full frame between
    // crops so pans with unchanged scale also get a decoder size transition.
    const next = el.videoRegion === full ? zoom : full;
    debounce = setTimeout(() => {
      if (p.dc.readyState !== "open" || !p.canCrop) return;
      const side = 1 / next.s;
      p.dc.send(JSON.stringify({ roi: next === full ? null : [next.x, next.y, side, side] }));
      pending = next;
      // An adaptive encoder can keep the same dimensions. In that case wait
      // for a fresh frame after allowing for the decoder to catch up.
      fallback = setTimeout(() => {
        if (v.requestVideoFrameCallback) frameCallback = v.requestVideoFrameCallback(acceptRoi);
        else acceptRoi();
      }, 700);
    }, next === full ? 0 : 180);
  }
  el.setSource = (index) => {
    if (source === index) return;
    cancelRoi();
    source = index;
    el.classList.toggle("compact", !source);
    el.classList.toggle("present", source === 2);
    zoom = el.videoRegion = full;
    last = panStart = null;
    pinchDist = 0;
    clearCanvas(c);
    fit();
    paint();
  };
  el.dispose = () => {
    cancelRoi();
    observer.disconnect();
    v.srcObject = null;
  };
  function setView(s, x, y) {
    const clamp = (n) => Math.max(0, Math.min(1 - 1 / s, n));
    zoom = s <= 1.01 ? full : { s, x: clamp(x), y: clamp(y) };
    paint();
  }
  function applyZoom(s, fx = 0.5, fy = 0.5) {
    if (!source || !v.videoWidth) return;
    const next = Math.max(1, Math.min(6, s));
    const delta = 1 / zoom.s - 1 / next;
    setView(next, zoom.x + fx * delta, zoom.y + fy * delta);
  }
  el.querySelector(".zoom-bar").onclick = (e) => {
    const z = e.target.dataset?.z;
    if (!z) return;
    e.stopPropagation();
    if (z === "0") applyZoom(1);
    else if (z === "+") applyZoom(zoom.s * 1.35);
    else if (z === "-") applyZoom(zoom.s / 1.35);
  };
  el.addEventListener("wheel", (e) => {
    if (!source || draw) return;
    if (e.deltaY > 0 && zoom.s <= 1) return;
    e.preventDefault();
    const r = el.getBoundingClientRect();
    const fx = r.width ? (e.clientX - r.left) / r.width : 0.5;
    const fy = r.height ? (e.clientY - r.top) / r.height : 0.5;
    applyZoom(zoom.s * (e.deltaY < 0 ? 1.18 : 1 / 1.18), fx, fy);
  }, { passive: false });
  el.addEventListener("dblclick", (e) => {
    if (draw || e.target.closest(".zoom-bar")) return;
    const r = el.getBoundingClientRect();
    const fx = r.width ? (e.clientX - r.left) / r.width : 0.5;
    const fy = r.height ? (e.clientY - r.top) / r.height : 0.5;
    applyZoom(zoom.s > 1 ? 1 : 2.2, fx, fy);
  });
  let panStart = null;
  let pinchDist = 0;
  el.addEventListener("pointerdown", (e) => {
    if (draw || zoom.s <= 1 || e.target.closest(".zoom-bar")) return;
    panStart = { id: e.pointerId, x: e.clientX, y: e.clientY, ox: zoom.x, oy: zoom.y };
    el.setPointerCapture?.(e.pointerId);
  });
  el.addEventListener("pointermove", (e) => {
    if (!panStart || e.pointerId !== panStart.id) return;
    const r = el.getBoundingClientRect();
    if (!r.width || !r.height) return;
    setView(zoom.s,
      panStart.ox - (e.clientX - panStart.x) / (zoom.s * r.width),
      panStart.oy - (e.clientY - panStart.y) / (zoom.s * r.height));
  });
  const endPan = () => { panStart = null; };
  el.addEventListener("pointerup", endPan);
  el.addEventListener("pointercancel", endPan);
  el.addEventListener("touchstart", (e) => {
    if (source && e.touches.length === 2) {
      panStart = null;
      pinchDist = Math.hypot(
        e.touches[0].clientX - e.touches[1].clientX,
        e.touches[0].clientY - e.touches[1].clientY,
      );
    }
  }, { passive: true });
  el.addEventListener("touchmove", (e) => {
    if (draw || e.touches.length !== 2 || !pinchDist) return;
    e.preventDefault();
    const d = Math.hypot(
      e.touches[0].clientX - e.touches[1].clientX,
      e.touches[0].clientY - e.touches[1].clientY,
    );
    const r = el.getBoundingClientRect();
    const cx = (e.touches[0].clientX + e.touches[1].clientX) / 2;
    const cy = (e.touches[0].clientY + e.touches[1].clientY) / 2;
    const fx = r.width ? (cx - r.left) / r.width : 0.5;
    const fy = r.height ? (cy - r.top) / r.height : 0.5;
    applyZoom(zoom.s * (d / pinchDist), fx, fy);
    pinchDist = d;
  }, { passive: false });
  el.addEventListener("touchend", () => { pinchDist = 0; });
  let last;
  c.onpointerdown = (e) => {
    if (!draw || !source || !e.isPrimary) return;
    c.setPointerCapture(e.pointerId);
    last = point(e, c);
  };
  c.onpointermove = (e) => {
    if (!last || !draw || !e.isPrimary) return;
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
  const r = c.getBoundingClientRect();
  const unit = (n) => Math.max(0, Math.min(1, n));
  return [
    unit((e.clientX - r.left) / r.width) * c.width,
    unit((e.clientY - r.top) / r.height) * c.height,
  ];
}
function stroke(el, l) {
  if (!el || !Array.isArray(l) || l.length !== 4 || !l.every(Number.isFinite)) return;
  const x = el.querySelector("canvas").getContext("2d");
  x.strokeStyle = "#ffcd48";
  x.lineWidth = 5;
  x.lineCap = "round";
  x.beginPath();
  x.moveTo(l[0], l[1]);
  x.lineTo(l[2], l[3]);
  x.stroke();
}
function clearCanvas(c) {
  c.getContext("2d").clearRect(0, 0, c.width, c.height);
}
function clearInk() {
  document.querySelectorAll(".tiles canvas").forEach(clearCanvas);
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
  return { media: tracks.map(Boolean), recording: !!recorder, hand };
}
function setHand(raised) {
  hand = raised;
  const b = $("#hand");
  b.classList.toggle("on", hand);
  b.setAttribute("aria-pressed", String(hand));
  b.textContent = hand ? "放下手" : "举手";
  for (const el of [me, meCam, meScreen]) el?.querySelector(".hand-badge") && (el.querySelector(".hand-badge").hidden = !hand);
  count();
  broadcast(state());
}
$("#hand").onclick = () => setHand(!hand);
function connect({ id, name }, caller) {
  const pc = new RTCPeerConnection({
      iceServers: ice,
      bundlePolicy: "max-bundle",
    }),
    stream = new MediaStream(),
    el = tile(id, name, stream, false),
    camEl = tile(id + ":cam", name + "（摄像头）", stream, false),
    screenEl = tile(id + ":screen", name + "（共享）", stream, false),
    dc = pc.createDataChannel("room", { negotiated: true, id: 0 });
  dc.binaryType = "arraybuffer";
  camEl.hidden = screenEl.hidden = true;
  const p = { pc, dc, name, el, camEl, screenEl, els: [el, camEl, screenEl], queue: Promise.resolve() };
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
    const camTrack = remote[1], screenTrack = remote[2];
    const title = name + (!mic ? " · 静音" : "") + (p.recording ? " · 录制中" : "");
    const visible = screen || cam ? null : el;
    el.hidden = !!visible;
    camEl.hidden = !cam;
    screenEl.hidden = !screen;
    for (const [x, track, source] of [[el, null, 0], [camEl, camTrack, 1], [screenEl, screenTrack, 2]]) {
      x.setSource(source);
      if (track) x.querySelector("video").srcObject = new MediaStream([track]);
      else if (x === el) x.querySelector("video").srcObject = stream;
      x.querySelector(".hand-badge").hidden = !p.hand;
      x.querySelector("span").textContent = title;
    }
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
    dc.send(JSON.stringify({ avatar }));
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
  else if (validAvatar(m.avatar)) showAvatar(p.el, m.avatar);
  else if (Array.isArray(m.media)) {
    p.media = m.media;
    p.recording = m.recording;
    if (typeof m.hand === "boolean") p.hand = m.hand;
    p.canCrop = !!m.media[2] && !!m.canCrop;
    render();
    count();
  } else if (typeof m.hand === "boolean") {
    p.hand = m.hand;
    render();
    count();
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
  for (const x of [me, meCam, meScreen]) x.hidden = false;
  me.hidden = !!(tracks[1] || tracks[2]);
  meCam.hidden = !tracks[1];
  meScreen.hidden = !tracks[2];
  me.setSource(0); meCam.setSource(1); meScreen.setSource(2);
  me.querySelector("video").srcObject = new MediaStream(tracks[0] ? [tracks[0]] : []);
  meCam.querySelector("video").srcObject = new MediaStream(tracks[1] ? [tracks[1]] : []);
  meScreen.querySelector("video").srcObject = new MediaStream(tracks[2] ? [tracks[2]] : []);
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
  if (hand) setHand(false);
  chimeAudio?.close();
  socket.close();
  for (const el of [me, meCam, meScreen]) el?.dispose();
  for (const p of peers.values()) {
    for (const el of p.els || [p.el]) el.dispose();
    p.pc.close();
  }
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
field.oninput = () => {
  hideCertHelper();
  refreshInvite();
};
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
