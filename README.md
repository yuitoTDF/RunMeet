# RunMeet

自托管小型会议。每个服务端同时支持一场会议，最多六人，12 小时自动结束。客户端之间使用 WebRTC Mesh，优先直连，失败时使用同机 TURN。每个参会者的上行带宽随人数增加。

## 运行服务端

```sh
make server
./dist/server/runmeet-server
```

1. 浏览器打开 `https://公网IP:8443/`，管理页与会议 WebSocket `/join` 共用同一个 TLS 监听端口。需要更换监听端口时使用 `-port 端口`。默认自签名证书可对照启动日志核对 SHA-256 指纹。
2. 使用 `runmeet-data/admin.key` 中首次启动生成的管理密钥登录，也可通过环境变量 `RUNMEET_ADMIN_KEY` 指定至少 20 位随机密钥。密钥只用于管理，不能作为入会凭证。
3. 在控制台保存公网 `IPv4:端口`，例如 `203.0.113.10:8443`。有 NAT 时填写映射后的外部地址。配置保存在 `runmeet-data/address`，重启自动读取。`-data` 可更换数据目录，Docker 使用 host 网络并持久化 `/data`（UID 10001 可写）。
4. 输入主题、开启会议、分享邀请或二维码。结束后可修改地址。修改 IP 会更新自签名证书与 TURN 公告地址。会议结束或服务端重启后旧邀请失效。

默认放行 TCP 8443；内置 TURN 另需 TCP/UDP 3478 与 UDP 50000–50100 同端口映射，`-turn 0` 可关闭中继。

## 客户端与官网

- Windows x64：Kotlin Compose Desktop Material 3，使用原生 WebRTC，支持粘贴邀请、导入二维码、音视频、聊天、窗口或显示器共享。共享有文档、动态和省流模式，Windows 之间可按观看者框选源画面。相同采集帧会跳过，保留周期刷新。
- Android 10+：原生 Kotlin、Jetpack Compose Material 3、WebRTC，扫码或粘贴邀请，支持音视频、观看共享和聊天。
- 官网：`make website` 输出静态目录 `dist/website/`，部署到 `https://runmeet.stream/`。下载链接对应 `downloads/runmeet-android.apk` 和 `downloads/runmeet-windows.zip`，由官网维护者放置。官网支持文件投递、批注和本地 WebM 录制。

邀请 `https://runmeet.stream/#runmeet://IPv4:端口/凭证#证书指纹` 可直接由原生应用解析，不依赖官网。官网浏览器直接连接会议服务端，需提供浏览器信任且包含公网 IP 的证书（服务端 `-cert fullchain.pem -key private.pem`）。原生应用支持默认的自签名证书。

## 构建与发布

Windows x64 上安装 JDK 17 并设置 `JAVA_HOME` 后，在项目根目录用 PowerShell 运行 `./windows/package.ps1`。脚本编译 Kotlin、打包运行时并启动客户端检查 Compose 与 WebRTC。解压 `dist/runmeet-windows.zip` 后运行 `RunMeet/RunMeet.exe`，无需另装 Java。

Go 1.24+，`make test build`，浏览器测试 `npm ci`、`npx playwright install --with-deps chromium`、`npm test`。原生端需要 JDK 17，`make windows` 生成 Windows 依赖目录，`make android` 需要 SDK 35 和 Build Tools 35.0.0。Actions 在 Windows 上使用 jpackage 打包，Linux 上编译各平台服务端和 Android Debug APK、归档静态官网。推送与 VERSION 匹配的 vMAJOR.MINOR.PATCH 标签后发布至 GitHub Releases 和 GHCR。Android 使用调试签名，跨构建可能需要重新安装。
