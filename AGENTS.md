# RunMeet Agent & Contributor Guide (`AGENTS.md`)

本文件为 AI Agent 与开发者提供 RunMeet 项目的核心架构约束、开发规范及发布前必检清单。

## 发布前必做提醒（非常重要！）

> **每次提交面向用户的新功能、重要修复或准备发布版本时，务必同步更新以下文件：**
> 1. **`VERSION`**：按 SemVer 三段式（`MAJOR.MINOR.PATCH`，如 `0.4.0`）递增版本号；Android 次版本与补丁号上限为 `999`。
> 2. **`CHANGELOG.md`**：在文件顶部新增与 `VERSION` 完全一致的章节 `## X.Y.Z`，清晰列出新功能、修复与改进。
> 3. **`clients/shared/Suite.kt`**：同步更新 `APP_VERSION` 常量，使其与 `VERSION` 保持一致（用于客户端比对 GitHub 最新 Tag 提示更新）。
> 4. **校验发布元数据**：执行 `python3 scripts/release-notes.py check`，确保通过无报错。CI 在合入 `main` 后会自动依据 `VERSION` 与 `CHANGELOG.md` 创建 Tag 并发布 Release。

## 项目架构

| 目录 | 技术栈 | 说明 |
| --- | --- | --- |
| `server/` | Go 1.24+ | HTTPS 管理台、WSS 信令、内置 TURN 中继、房间主持人权限与治理 |
| `clients/shared/` | Kotlin + Compose Multiplatform (M3) | Windows 与 Android **共用**的界面、设计系统、邀请解析、会议记录/服务端管理、GitHub 更新检测与会议室组件 |
| `clients/windows/` | Kotlin JVM 17 + Compose Desktop + `webrtc-java` + JNA | Windows 原生客户端：屏幕/窗口共享、WASAPI 进程回环设备音频共享与实时混音、远程控制输入注入、音视频设备管理与网络监控 |
| `clients/android/` | Kotlin + Jetpack Compose + WebRTC Android SDK | Android 原生客户端：主页仪表盘、扫码入会、服务端直启会议、主持人权限、多画面共享切换与触控远程控制 |
| `website/` | 原生 HTML/CSS/JS | 静态官网与浏览器入会页，通过 `.github/workflows/pages.yml` 自动部署至 GitHub Pages（自定义域名 `website/CNAME`） |
| `tests/` | Java / Node.js + Playwright | `NativeMeeting.java` 原生会议集成测试、`meeting.cjs` 浏览器端到端测试 |

## 关键工程约束

1. **三路固定 WebRTC Transceiver 协议**：所有端（Windows / Android / Web）均约定 3 路固定 Transceiver：`0 = 音频`、`1 = 摄像头视频`、`2 = 屏幕共享视频`。新增音频能力（如设备音频）应通过本地混音复用 0 号轨道，避免破坏跨端兼容性。
2. **`clients/shared/` 必须保持跨平台纯净**：该目录同时被 `clients/windows/build.gradle` 与 `clients/android/app/build.gradle` 编译。禁止在 `clients/shared/` 中引入 AWT/Swing、JNA、Win32 或 Android 专属 API。
3. **保持原生集成测试兼容**：修改 `Meeting` / `Screen` 时，需保持 `Meeting(customFactory)`、`join(raw, nick)` 以及 `tests/NativeMeeting.java` 中反射/属性调用的签名兼容（可使用 `@JvmOverloads`）。
4. **音频回声与安全**：Windows 共享设备音频优先使用 Win10 2004+ WASAPI Process Loopback（整屏排除自身 PID、单窗口限定目标 PID），并保留旧系统回退；远程控制必须经共享人显式允许，且在收回权限、按 `Esc` 或停止共享时立即释放所有按键与鼠标状态。

## 常用验证命令

- **Windows 编译打包与启动冒烟测试**：
  ```powershell
  .\clients\gradlew.bat -p clients/windows bundle
  pwsh -NoProfile -File clients/windows/package.ps1
  ```
- **Go 服务端检查与测试**：
  ```sh
  gofmt -w server
  go test -race ./...
  go vet ./...
  ```
- **静态官网构建与发布元数据检查**：
  ```sh
  make website
  python3 scripts/release-notes.py check
  ```
