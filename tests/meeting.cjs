const { chromium } = require("playwright"),
  { spawn } = require("node:child_process"),
  assert = require("node:assert/strict");
process.chdir(require("node:path").join(__dirname, ".."));
const fs = require("node:fs"), data = fs.mkdtempSync("dist/test-");
const children = [
  spawn(
    process.env.RUNMEET_SERVER || "dist/server/runmeet-server",
    ["-port", "18443", "-data", data, "-turn", "0"],
    { stdio: "inherit" },
  ),

];
(async () => {
  let browser;
  try {
    browser = await chromium.launch({
      args: [
        "--use-fake-device-for-media-stream",
        "--use-fake-ui-for-media-stream",
        "--autoplay-policy=no-user-gesture-required",
      ],
    });
    const admin = await browser.newPage({ignoreHTTPSErrors:true});
    await admin.goto("https://127.0.0.1:18443");
    await admin.fill("#key",fs.readFileSync(data+"/admin.key","utf8"));
    await admin.click("#login button");
    await admin.fill("#address","127.0.0.1:18443");
    await admin.click("#save");
    await admin.fill("#title", "demo");
    await admin.click("#start");
    const qr = await admin.locator("#qrbox img").getAttribute("src");
    const pages = [];
    for (const name of ["Ada", "Bob"]) {
      const p = await browser.newPage({ ignoreHTTPSErrors: true });
      // The simulated public site connects to a loopback meeting server in CI.
      await p.context().grantPermissions(["local-network-access"], {
        origin: "https://runmeet.stream",
      });
      await p.route("https://runmeet.stream/**", (route) => {
        const file = new URL(route.request().url()).pathname.slice(1);
        return route.fulfill({ path: "dist/website/" + (file || "index.html") });
      });
      pages.push(p);
      p.on("pageerror", (e) => console.error(e));
      p.on("console", (msg) => {
        if (msg.type() === "error") console.error(msg.text());
      });
      p.setDefaultTimeout(12000);
      await p.goto("https://runmeet.stream");
      await p.fill("#name", name);
      if (name === "Bob") {
        const link = await admin.textContent("#url");
        assert.ok(link.startsWith("https://runmeet.stream/#"));
        await p.goto("https://runmeet.stream/" + link.slice(link.indexOf("#")));
        await p.waitForFunction(() => location.hash === "");
        assert.equal(await p.inputValue("#invite"), link);
        assert.equal(
          await p.getAttribute("#launch", "href"),
          link.slice("https://runmeet.stream/#".length),
        );
      } else
        await p.setInputFiles("#image", {
          name: "invite.png",
          mimeType: "image/png",
          buffer: Buffer.from(qr.split(",")[1], "base64"),
        });
      await p.waitForFunction(() => document.querySelector("#invite").value);
      await p.click("#join");
      await p.waitForSelector("#meeting");
      if (name === "Ada") await p.click("#hand"); // Raised before Bob joins.
    }
    const [a, b] = pages;
    await a.waitForFunction(() => channels().length === 1);
    assert.equal(await a.locator(".self.compact").count(), 4);
    await b.waitForFunction(() => [...document.querySelectorAll(".hand-badge")].some(x => !x.hidden));
    assert.match(await b.textContent("#hands"), /Ada/);
    assert.match(await a.textContent("#hand"), /放下手/);
    assert.equal(await b.locator(".hand-badge").evaluateAll(xs => xs.filter(x => !x.hidden).length), 3);
    await a.click("#hand");
    await b.waitForFunction(() => [...document.querySelectorAll(".hand-badge")].every(x => x.hidden));
    await b.click("#hand");
    await a.waitForFunction(() => [...document.querySelectorAll(".hand-badge")].some(x => !x.hidden));
    await b.click("#hand");
    await a.waitForFunction(() => !document.querySelector("#hands").textContent);
    await a.click("#mic");
    await a.click("#cam");
    await b.waitForFunction(
      () => [...document.querySelectorAll(".tiles video")].some(v => v.videoWidth > 0),
    );
    // Camera and screen share must coexist as independent video tiles.
    await a.click("#screen");
    await b.waitForFunction(() => {
      const tiles = [...document.querySelectorAll(".self:not([hidden])")];
      return tiles.length >= 3 && tiles.some((x) => x.classList.contains("present"));
    });
    assert.equal(await a.evaluate(() => tracks[1] !== null && tracks[2] !== null), true);
    // Stopping screen share keeps the camera live; stopping camera is independent too.
    await a.click("#screen");
    await a.waitForFunction(() => tracks[1] !== null && tracks[2] === null);
    await a.click("#cam");
    await a.waitForFunction(() => tracks[1] === null && tracks[2] === null);
    await a.click("#cam");
    await a.waitForFunction(() => tracks[1] !== null);
    await a.fill("#chat", "hello");
    await a.click("#send");
    await b.getByText("Ada：hello").waitFor();
    await a.setInputFiles("#file", {
      name: "test.txt",
      mimeType: "text/plain",
      buffer: Buffer.alloc(70000, 65),
    });
    await b.waitForSelector("#messages a[download]");
    await a.evaluate(() => {
      broadcast({ line: [100, 100, 300, 200], id: myID });
    });
    await b.waitForFunction(() => {
      return [...document.querySelectorAll(".tiles canvas")].some(c =>
        c.getContext("2d").getImageData(100, 100, 1, 1).data[3] > 0,
      );
    });
    assert.equal(
      await b.evaluate(
        async () =>
          (
            await (
              await fetch(document.querySelector("#messages a[download]").href)
            ).blob()
          ).size,
      ),
      70000,
    );
    await b.click("#record");
    await b.waitForFunction(() => recorder?.state === "recording");
    await b.waitForTimeout(1100);
    const download = b.waitForEvent("download");
    await b.click("#record");
    assert.ok(require("fs").statSync(await (await download).path()).size > 500);
    admin.on("dialog", (d) => d.accept());
    await admin.click("#end");
    await a.waitForSelector("#connect");
    await a.click("#saved button");
    await a.click("#join");
    await a.getByText(/邀请已失效/).waitFor();
    console.log("meeting passed");
  } finally {
    children.forEach((c) => c.kill());
    fs.rmSync(data,{recursive:true,force:true});
    await browser?.close();
  }
})();
