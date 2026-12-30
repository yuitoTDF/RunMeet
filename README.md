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

修改 VERSION 中的 SemVer 三段版本号，合并 main 后推送匹配的 vMAJOR.MINOR.PATCH 标签。Gitea Actions 使用 latest runner，构建后通过 release.sh 发布各平台二进制、调试 APK 和 SHA256SUMS。调试 APK 无稳定签名，跨构建安装时可能需要卸载旧版。
