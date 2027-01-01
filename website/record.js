function mixAudio(track) {
  if (audioMix)
    audioMix.context
      .createMediaStreamSource(new MediaStream([track]))
      .connect(audioMix);
}
$("#record").onclick = async () => {
  if (recorder) {
    if (recorder.state !== "inactive") recorder.stop();
    return;
  }
  const canvas = document.createElement("canvas"),
    ctx = canvas.getContext("2d");
  canvas.width = 1280;
  canvas.height = 720;
  const ac = new AudioContext();
  await ac.resume();
  audioMix = ac.createMediaStreamDestination();
  const output = canvas.captureStream(20);
  output.addTrack(audioMix.stream.getAudioTracks()[0]);
  const chunks = [];
  for (const v of document.querySelectorAll(".tiles video"))
    v.srcObject.getAudioTracks().forEach(mixAudio);
  const paint = () => {
    const tiles = [...document.querySelectorAll(".self:not([hidden])")],
      cols = Math.ceil(Math.sqrt(tiles.length)),
      w = 1280 / cols,
      h = 720 / Math.ceil(tiles.length / cols);
    ctx.fillStyle = "#171722";
    ctx.fillRect(0, 0, 1280, 720);
    tiles.forEach((el, i) => {
      const x = (i % cols) * w,
        y = Math.floor(i / cols) * h,
        v = el.querySelector("video");
      if (!el.classList.contains("compact") && v.readyState >= 2 && v.videoWidth) {
        const s = Math.min(w / v.videoWidth, h / v.videoHeight);
        const width = v.videoWidth * s, height = v.videoHeight * s;
        const left = x + (w - width) / 2, top = y + (h - height) / 2;
        ctx.drawImage(v, left, top, width, height);
        // Incoming Windows frames may contain just a region of the full canvas.
        const crop = el.videoRegion;
        ctx.drawImage(el.querySelector("canvas"),
          crop.x * 1280, crop.y * 720, 1280 / crop.s, 720 / crop.s,
          left, top, width, height);
      }
      ctx.font = "18px sans-serif";
      ctx.fillStyle = "white";
      ctx.fillText(
        el.querySelector("span").textContent,
        x + 12,
        y + h - 16,
        w - 24,
      );
    });
  };
  paint();
  const timer = setInterval(paint, 50);
  recorder = new MediaRecorder(output, { mimeType: "video/webm" });
  recorder.ondataavailable = (e) => chunks.push(e.data);
  recorder.onstop = () => {
    clearInterval(timer);
    output.getTracks().forEach((t) => t.stop());
    ac.close();
    audioMix = recorder = null;
    const a = document.createElement("a");
    a.download = `RunMeet-${Date.now()}.webm`;
    a.href = URL.createObjectURL(new Blob(chunks, { type: "video/webm" }));
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 60000);
    toggle();
  };
  recorder.start(1000);
  toggle();
  function toggle() {
    $("#record").textContent = recorder ? "停止录制" : "本地录制";
    $("#record").classList.toggle("on", !!recorder);
    broadcast(state());
  }
};
