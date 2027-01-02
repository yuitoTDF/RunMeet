const $ = (s) => document.querySelector(s);
let id = "";
let key = sessionStorage.adminKey || "", request;
function showVersion(v) {
  if (!v) return;
  const el = $("#version");
  if (!el) return;
  el.textContent = v.startsWith("v") || v === "dev" ? v : "v" + v;
  el.hidden = false;
}
fetch("/version").then((r) => (r.ok ? r.json() : null)).then((d) => showVersion(d?.version)).catch(() => {});
function logout() {
  sessionStorage.removeItem("adminKey");
  location.reload();
}
$("#logout").onclick = logout;
// Opening this page means the browser already trusts the self-signed certificate.
// Guests only need to go back to where they came from and retry joining.
$("#back").onclick = () => {
  if (history.length > 1) history.back();
  else {
    window.close();
    // window.close() is ignored for tabs not opened by script; leave a visible hint.
    $("#back").textContent = "请手动关闭此标签页，返回入会页面";
  }
};
$("#login").onsubmit = e => {
  e.preventDefault();
  key = $("#key").value.trim();
  update();
};
$("#settings").onsubmit = e => {
  e.preventDefault();
  update("/address?address=" + encodeURIComponent($("#address").value.trim()));
};
async function update(path = "/status", background = false) {
  if (!key || (background && request)) return;
  request?.abort();
  const active = request = new AbortController();
  if (!background) $("#error").textContent = "";
  try {
    const r = await fetch(path, {
      method: path === "/status" ? "GET" : "POST",
      headers: { Authorization: "Bearer " + key },
      signal: active.signal,
    });
    if (r.status === 401) {
      if (sessionStorage.adminKey) return logout();
      key = "";
    }
    if (!r.ok) throw Error(await r.text());
    const d = await r.json();
    showVersion(d.version);
    sessionStorage.adminKey = key;
    // A successful AJAX login removes the form so password managers can detect it.
    $("#login")?.remove();
    $("#guest").classList.add("compact");
    $("#tip").hidden = false;
    $("#logout").hidden = $(".grid").hidden = false;
    if (!background || d.id || $("#address").value === $("#address").defaultValue) {
      $("#address").value = $("#address").defaultValue = d.address || location.hostname + ":" + (location.port || 443);
    }
    $("#address").disabled = $("#save").disabled = !!d.id;
    id = d.id;
    $("#state").textContent = id ? d.title : "尚未开启会议";
    $("#hint").textContent =
      !d.address ? "请先保存公网地址" : d.address +
      (id
        ? " · 会议结束时间 " + new Date(d.until).toLocaleString()
        : " · 填写主题后生成入会二维码");
    $("#start").disabled = !!id || !d.address;
    $("#end").disabled = !id;
    $("#title").hidden = !!id;
    $("#url").textContent = d.url || "—";
    $("#copy").hidden = !id;
    if (d.qr) {
      const img = new Image();
      img.src = "data:image/png;base64," + d.qr;
      img.alt = "入会二维码";
      $("#qrbox").replaceChildren(img);
    } else $("#qrbox").textContent = "会议开启后显示二维码";
    $("#count").textContent = d.names.length + " / 6";
    document.title = (id ? d.title + " · " : "") + "RunMeet 会议服务器";
    $("#names").replaceChildren(
      ...d.names.map((n) => {
        const tag = document.createElement("span");
        tag.className = "name";
        tag.textContent = n;
        return tag;
      }),
    );
    if (!d.names.length) $("#names").textContent = "等待参会者加入";
  } catch (e) {
    if (!active.signal.aborted) $("#error").textContent = e.message;
  } finally {
    if (request === active) request = null;
  }
}
$("#copy").onclick = async () => {
  await navigator.clipboard.writeText($("#url").textContent);
  $("#copy").textContent = "已复制";
  setTimeout(() => ($("#copy").textContent = "复制邀请"), 1500);
};
$("#start").onclick = () =>
  update("/start?title=" + encodeURIComponent($("#title").value));
$("#end").onclick = () => {
  if (confirm("结束会议并断开所有参会者？")) update("/end?id=" + id);
};
update();
setInterval(() => update("/status", true), 4000);
