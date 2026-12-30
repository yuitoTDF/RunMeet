const { chromium } = require("playwright"),
  { spawn } = require("node:child_process"),
  assert = require("node:assert/strict");
const children = [
  spawn(
    "dist/runmeet-server",
    ["-public", "127.0.0.1:18443", "-admin-port", "18090", "-turn", "0"],
    { stdio: "inherit" },
  ),
  spawn("dist/runmeet-client", ["-port", "18091"], { stdio: "inherit" }),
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
    const admin = await browser.newPage();
    await admin.goto("http://127.0.0.1:18090");
    await admin.fill("#title", "demo");
    await admin.click("#start");
    const qr = await admin.locator("#qrbox img").getAttribute("src");
    const pages = [];
    for (const name of ["Ada", "Bob"]) {
      const p = await browser.newPage();
      pages.push(p);
      p.on("pageerror", (e) => console.error(e));
      p.setDefaultTimeout(12000);
      await p.goto("http://127.0.0.1:18091");
      await p.fill("#name", name);
      if (name === "Bob") {
        const link = await admin.textContent("#url");
        assert.ok(link.startsWith("https://runmeet.stream/#"));
        await p.goto("http://127.0.0.1:18091/" + link.slice(link.indexOf("#")));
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
    }
    const [a, b] = pages;
    await a.waitForFunction(() => channels().length === 1);
    await a.click("#mic");
    await a.click("#cam");
    await b.waitForFunction(
      () => document.querySelectorAll(".tiles video")[1].videoWidth > 0,
    );
    await a.fill("#chat", "hello");
    await a.click("#send");
    await b.getByText("Ada：hello").waitFor();
    await a.setInputFiles("#file", {
      name: "test.txt",
      mimeType: "text/plain",
      buffer: Buffer.alloc(70000, 65),
    });
    await b.waitForSelector("#messages a[download]");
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
    await browser?.close();
  }
})();
