# RunMeet Windows 原生客户端（WinUI 3 + .NET 10 C#）

原生 Windows App SDK (WinUI 3) 与 .NET 10 C# 实现的 RunMeet Windows 客户端。

## 特性

- **原生高 DPI 清晰渲染**：`app.manifest` 声明 `PerMonitorV2` 与 `dpiAware=true/pm`，窗口尺寸按显示器实际 DPI（`GetDpiForWindow`）缩放，XAML 启用 `UseLayoutRounding="True"`。
- **软件图标**：内置 16–256px 多分辨率 [Assets/RunMeet.ico](Assets/RunMeet.ico)，绑定到 EXE、任务栏/标题栏窗口图标及 MSI 安装程序（开始菜单、桌面快捷方式与“添加/删除程序”）。
- **应用内自更新**：[Services/UpdateService.cs](Services/UpdateService.cs) 启动时静默检查 GitHub Releases 最新版本（也支持顶部手动点击「检查更新」），下载 `.msi` 安装包并校验 `SHA256SUMS`（如发布），随后调用 `msiexec /i ... /passive` 原地升级。
- **完整会议能力**：Lobby 摄像头预览、二维码图片导入（`ZXing.Net` + WinRT `BitmapDecoder`）、WSS `/join` 叶子证书 SHA-256 指纹校验、`SIPSorcery` WebRTC 音视频与预协商 `id=0` DataChannel、Win32/DWM 屏幕/窗口共享（3 档画质、静态帧跳过、按观看者独立 ROI 裁剪）与 `WriteableBitmap` 局部缩放平移。
- **原生 MSI 与便携 ZIP 打包**：内置 WiX v6 安装包工程 [Installer/RunMeet.Installer.wixproj](Installer/RunMeet.Installer.wixproj) + [Installer/Package.wxs](Installer/Package.wxs)，通过 `package.ps1` 一键输出 `dist/windows/RunMeet-<VERSION>-win-x64.msi` 与 `dist/windows/runmeet-windows.zip`。

## 构建与打包

需要 .NET 10 SDK（Windows 10/11）：

```powershell
# 编译 Release
dotnet build clients/windows/RunMeet.Windows.csproj -c Release -p:Platform=x64

# 一键发布、运行冒烟测试并生成 MSI + ZIP 到 dist/windows/
powershell -NoProfile -ExecutionPolicy Bypass -File clients/windows/package.ps1
```
