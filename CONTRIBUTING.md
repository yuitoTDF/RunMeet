# 参与 RunMeet

维护者 [@yuitoTDF](https://github.com/yuitoTDF)，官方协作者 [@RunlingDev](https://github.com/RunlingDev)。参与项目即同意遵守[行为准则](CODE_OF_CONDUCT.md)。贡献按 [Apache-2.0](LICENSE) 授权，请保留第三方许可。

## 提交改动

1. 先查已有 Issue。协议变更、跨端功能或破坏兼容性的改动，请先说明场景、设计和迁移方式。
2. 从最新 `main` 建立 `feat/主题`、`fix/主题` 或 `docs/主题` 分支。没有写权限时先 Fork。
3. 每个 PR 解决一个问题。提交示例：`fix(windows): 离会时释放共享轨道`。更新对应测试和文档。
4. PR 说明复现步骤、改动、验证结果和未覆盖平台。界面改动附截图。请勿提交密钥、真实邀请、录音或参会者信息。
5. 同步最新 `main`，通过 `windows` 和 `build` 检查，解决讨论并取得一名代码所有者批准后 Squash 合并。新增提交需要重新审批。

涉及安全问题请[私下报告](https://github.com/yuitoTDF/RunMeet/security/advisories/new)，不要公开敏感细节。

## 目录与验证

| 路径 | 内容 | 验证 |
| --- | --- | --- |
| `server/` | Go 信令、TURN、内嵌管理页 | Go 1.24+、C 编译器，`gofmt -w server`，`make test` |
| `clients/windows/` | Compose Desktop、WebRTC | JDK 17，`make windows`；Windows x64 上用 PowerShell 运行 `./clients/windows/package.ps1` |
| `clients/android/` | Compose、WebRTC | JDK 17、SDK 35、Build Tools 35.0.0，`make android` |
| `clients/shared/` | 邀请解析与证书指纹校验 | 验证原生两端，包含旧邀请和指纹不匹配场景 |
| `website/` | 独立官网 | `make website`，仅部署生成的 `dist/website/` |
| `tests/` | 双端会议测试 | Node.js 22、Playwright；Windows 原生测试由 CI 执行 |
| `scripts/` | 版本校验与打包 | `make help` 查看依赖及输出 |

在仓库根目录运行浏览器测试：

```sh
npm --prefix tests ci
(cd tests && npx playwright install --with-deps chromium)
make test-web
```

Windows 原生测试在 Git Bash 中运行。先执行 `make windows`，再运行：

```sh
mkdir -p dist/server
go build -o dist/server/runmeet-server.exe ./server
bash tests/native-meeting.sh
```

CI 使用模拟音频。涉及采集或编解码时，请在真机验证麦克风、摄像头、窗口与全屏切换、框选恢复及离会重连。

## 发布流程

### 贡献者：直接更新版本和日志

需要进入下一版的改动，在同一个功能 PR 中更新 `VERSION` 和 `CHANGELOG.md`。日志顶部先写新的版本章节，版本号必须与 `VERSION` 一致。纯文档和 CI 改动可跳过版本发布。

```md
## 0.3.0

### 新功能

- 在 Android 上双指放大共享画面，拖动即可查看其他区域。双击恢复全景。
```

### 维护者：审核功能 PR 并发布

1. 功能 PR 合并到 `main` 后，CI 检查 `VERSION` 和 `CHANGELOG.md`。只要版本高于最近标签，当前这次 CI 就直接创建标签并发布。
2. 发布任务签名 APK，构建 Windows ZIP、六个服务端、Docker 镜像和 GitHub Packages，并从对应日志章节生成 Release 文案。
3. 同一个版本的后续提交不会重复发布。版本标签不可移动或删除。

本地可运行 `python3 scripts/release-notes.py notes` 预览 Release 正文。Android 的次版本与补丁号各限 0–999，防止 `versionCode` 重复。

### Android 签名

`make android` 生成调试包，`make android-release` 生成未签名正式包。仅自动发布任务使用 GitHub Environment `android-release`。

- `ANDROID_KEYSTORE_BASE64`：PKCS#12 密钥库的 Base64，别名 `runmeet`；`ANDROID_KEYSTORE_PASSWORD`：密钥库和私钥共用的密码。
- `scripts/android-apk.sh` 通过 Build Tools 35.0.0 签名，按 `clients/android/release.sha256` 校验证书。包名、版本或证书不符，或 APK 可调试，发布都会失败。
- 请离线保管密钥库及密码。GitHub Secrets 无法导出。恢复时使用同一密钥；换新密钥会影响已安装用户覆盖升级。

分支和标签规则见 [`.github/rulesets/`](.github/rulesets/)。更改检查名称时同步更新 GitHub 上的活动规则。
