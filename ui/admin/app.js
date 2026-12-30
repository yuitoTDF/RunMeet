const $ = (s) => document.querySelector(s);
let id = "";
async function update(path = "/status") {
  try {
    const r = await fetch(path, {
      method: path === "/status" ? "GET" : "POST",
      headers: { "X-RunMeet": "1" },
    });
    if (!r.ok) throw Error(await r.text());
    const d = await r.json();
    id = d.id;
    $("#state").textContent = id ? d.title : "尚未开启会议";
    $("#hint").textContent =
      d.address +
      (id
        ? " · 会议结束时间 " + new Date(d.until).toLocaleString()
        : " · 填写主题后生成入会二维码");
    $("#start").disabled = !!id;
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
    $("#hint").textContent = e.message;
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
setInterval(() => update(), 4000);
