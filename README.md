# RunMeet

自托管小型会议。每个服务端同时支持一场会议，最多六人，12 小时自动结束。客户端之间使用 WebRTC Mesh，优先直连，失败时使用同机 TURN。每个参会者的上行带宽随人数增加。

## 使用

```sh
make build
./dist/runmeet-server -public 203.0.113.10:8443
```

使用自己的公网 IPv4 替换示例。放行 TCP 8443、TCP/UDP 3478、UDP 50000–50100，NAT 使用同端口映射。Docker 使用 Linux host 网络。管理页只监听服务器回环地址，远程管理使用 `ssh -L 8090:127.0.0.1:8090 user@服务器IP`，再访问 http://127.0.0.1:8090 。同机用户可以直接管理会议。填写主题、开启、分享二维码。二维码含地址、会议通行证与本次启动的 TLS 证书指纹；仅向参会者分享，会议结束或服务端重启后失效。

- Windows x64：双击 `dist/runmeet-client.exe`，自动启动 Edge 应用窗口，退出时关闭控制台。Linux 运行 `dist/runmeet-client` 后访问 http://127.0.0.1:8091 。扫码、导入图片或粘贴邀请，输入昵称。最近八次邀请保存在当前浏览器中。麦克风、相机默认关闭。支持屏幕共享、聊天、文件（32 MiB）、批注和本地 WebM 混合录制。录制保存在内存中，离会前停止并下载。
- Android 10+：原生 Kotlin、Compose Material 3、WebRTC，扫码或粘贴邀请，保存上次入会信息，支持音视频、观看共享和聊天。

## 构建和测试

Go 1.24+，`make test build`；交叉编译 `GOOS=windows GOARCH=amd64 make build`。浏览器集成测试：`npm ci`、`npx playwright install --with-deps chromium`、`npm test`。Android 需要 JDK 17、SDK 35 和 Build Tools 35.0.0，执行 `bash android/gradlew -p android :app:assembleDebug`，输出 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 发布

GitHub 为主仓库。main 和 PR 在 Actions 构建并保留 runmeet-binaries；推送与 VERSION 匹配的 vMAJOR.MINOR.PATCH 标签后，发布同一份文件至 GitHub Release 和 GitHub Packages（GHCR OCI 制品）。Android APK 为调试签名，跨构建可能需要卸载重装。Linux、macOS 和 Windows 均含 amd64、arm64 服务端和客户端。下载后在 Unix 上对对应文件执行 chmod +x。

```sh
# 私有包先用有 read:packages 权限的账户登录
oras login ghcr.io
oras pull ghcr.io/yuitotdf/runmeet:v0.1.0
sha256sum -c SHA256SUMS
```

Gitea 保留原仓库及权限，由本机每十分钟同步新增分支、快进更新及标签。发生分叉或标签冲突时人工处理，不自动删除远端引用。

## 官方 Web 客户端

会议码为 `https://runmeet.stream/#runmeet://IPv4:端口/凭证#证书指纹`。旧格式仍可粘贴或由应用扫码加入。原生端和本机客户端提取参数直连，官网不在线也能用。Windows 首次运行注册当前用户的 runmeet 协议；Android 安装后即可响应“在客户端打开”。

在官网主机将域名解析至 Caddy，开放 TCP 80/443，使用 `deploy/Caddyfile`。以独立低权限用户运行 `dist/runmeet-client -web -port 8092`，反代保留 Host 和 Origin。把可分发的安装包放到 `/srv/runmeet/downloads/runmeet-android.apk` 和 `/srv/runmeet/downloads/runmeet-client.exe`。下载文件需单独发布，私有仓库不会自动公开。

浏览器打开链接时自动填入邀请并清除地址栏片段。选择网页入会后，官网通过同源 WSS 接收昵称和完整凭证，校验证书指纹并转发信令到公网 IPv4 会议服务器。媒体与数据仍由 WebRTC 传输。官网需要允许向会议服务器端口出站，部署时在出口隔离内部网络并限制连接频率。官网没有开会接口。
