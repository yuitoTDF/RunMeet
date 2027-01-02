# RunMeet

RunMeet 是自托管的 WebRTC 会议工具。一个服务端同时开一场会，最多 6 人，12 小时后自动结束。原生客户端凭邀请直连服务端，无需域名。

[下载](https://github.com/yuitoTDF/RunMeet/releases/latest) · [更新日志](CHANGELOG.md) · [参与开发](CONTRIBUTING.md) · [Apache-2.0](LICENSE) · 官方协作者 [@RunlingDev](https://github.com/RunlingDev)

## 快速启动

### 二进制

从下载页选取对应系统和架构的 `runmeet-server` 文件。Windows 可直接运行 `.exe`。Linux x64 下载后重命名为 `runmeet-server`：

```sh
chmod +x runmeet-server
./runmeet-server
```

### Docker

Linux 主机网络可保留 TURN 端口。数据卷保存配置。第二条命令显示管理密钥，请勿转发。

```sh
docker run -d --name runmeet --restart unless-stopped --network host \
  -v runmeet-data:/data ghcr.io/yuitotdf/runmeet-server:latest
docker exec runmeet cat /data/runmeet-data/admin.key
```

要固定版本，将 `latest` 换为下载页的版本标签。本地构建需 Go 和 Docker Buildx，运行 `make docker` 后使用 `runmeet-server:v$(cat VERSION)`。

### 开启会议

1. 放行 TCP 8443。使用内置 TURN 时，另放行 TCP/UDP 3478 和 UDP 50000–50100。路由器需做同端口映射。
2. 访问 `https://公网IP:8443/`，核对启动日志中的证书指纹，用 `runmeet-data/admin.key` 登录。
3. 保存公网 IPv4 和端口，输入主题，开启会议。只分享邀请或二维码。会议结束或服务端重启后，旧邀请失效。

## 客户端入会

Windows x64 解压后运行 `RunMeet/RunMeet.exe`，可导入二维码图片。Android 10+ 安装 APK 后扫码。两端都能粘贴邀请，填写名字后加入。

Android 从 v0.3.0 起使用[固定签名](clients/android/release.sha256)。已装调试版（含 v0.2.1）的用户，请先备份所需数据并卸载旧版，之后可覆盖升级。

- **套件主页与服务端管理**：Windows 和 Android 启动后直接进入主页，自动保存历史会议记录（主题、时长与服务器），可保存自托管服务端地址与管理密钥，直接从客户端发起/结束会议并自动检测 GitHub 最新版本更新。
- **入会前**：点「加入会议」进入预览页，麦克风和摄像头默认关闭，可先预览画面、调整开关，再确认邀请中的服务器地址。
- **会议中**：支持主持人权限（全员静音、禁止开麦、锁定会议、仅主持人共享、全员焦点、移出成员、转让主持人、全员结束会议）与举手；允许多人同时共享并在顶部自由切换；观看 Windows 共享时支持「请求控制」（经共享人允许后可远程操作，按 `Esc` 随时收回）。聊天和成员列表从电脑右侧或手机底部打开。

## Web 入会限制

从[官网](https://runmeet.stream/)入会时，浏览器直连服务端。须用 `-cert fullchain.pem -key private.pem` 配置包含公网 IP 的受信证书。默认自签名证书请用原生客户端。

## 会议优化

- **连接**：参会者优先直连，失败后尝试 TURN 中继。人数越多，上行带宽需求越高，带宽紧张时先关摄像头。
- **共享范围与设备音频**：Windows 可共享整个显示器或单个窗口，并支持同时共享设备音频（Windows 10 2004+ 自动采用进程回环，共享整屏时自动排除本机会议人声避免回声，共享单窗口时支持仅采集该窗口音频）；共享期间可随时开关音频、调节共享音量并查看实时电平，同时自动提升音频码率至 128 kbps。来源名称为空时会自动显示“窗口/显示器 N”。
- **画质**：Windows 共享文字选 12 fps，播放视频选 30 fps，网络不稳选 8 fps。多人观看时共用 10 Mbps 共享码率预算。
- **音视频与画面控制**：Windows 入会前与会议中均支持选择麦克风（开启回声消除、降噪与自动增益）、扬声器（支持一键播放测试音）和实体/虚拟摄像头，查看实时输入电平，并将画面旋转 0/90/180/270 度或水平镜像。
- **会议体验**：Windows 支持说话人高亮边框、实时网络质量与连接详情（直连 P2P / TURN 中继、延迟、丢包、码率）、连接断开自动 ICE 重连、会议期间防熄屏、会内一键复制邀请，以及快捷键（`Ctrl+M` 麦克风、`Ctrl+E` 摄像头、`Alt+S` 共享、静音时长按 `空格` 临时发言）。
- **静态画面**：Windows 跳过内容相同的采集帧，每两秒刷新一次。翻页或移动窗口时恢复更新。
- **局部放大**：看 Windows 共享时，安卓双指缩放，Windows 滚轮缩放。放大后可拖动，双击恢复全景。发送端自动按你的视野裁剪原图，不影响其他人。

## 构建与发布

`make help` 查看命令。`make server` 编译服务端，`make website` 单独生成静态目录 `dist/website/`。功能 PR 直接更新 `VERSION` 和 `CHANGELOG.md`，合并后 CI 自动发布。见[发布流程](CONTRIBUTING.md#发布流程)。
