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

1. 按 SemVer 更新 `VERSION`，同步 README 示例。通过发布 PR 合并到 `main`，确认 CI 成功。Android 当前使用调试签名，跨构建升级可能需要先卸载。
2. 仓库管理员从已合并的提交推送带注释的 `vMAJOR.MINOR.PATCH` 标签。`v*` 标签不可移动或删除。

```sh
git switch main
git pull --ff-only
tag="v$(cat VERSION)"
git tag -a "$tag" -m "RunMeet $tag"
git push origin "refs/tags/$tag"
```

3. [Actions](https://github.com/yuitoTDF/RunMeet/actions/workflows/release.yml) 测试官网、管理页、原生入会及容器启动，构建 Windows x64 ZIP、Android APK 和六个服务端。`make release` 将各平台产物和 `SHA256SUMS` 汇总至 `dist/release/`。
4. CI 将 Linux amd64、arm64 服务端打包为 `ghcr.io/yuitotdf/runmeet-server` 的版本标签和 `latest`，用 ORAS 将同一套下载文件推送至 `ghcr.io/yuitotdf/runmeet:$tag`，最后公开 Release 草稿。
5. 首次发布时检查两个 GHCR 包的可见性。匿名拉取镜像，在空目录下载全部 Release 附件并执行 `sha256sum -c SHA256SUMS`。官网由维护者单独部署，不上传 Release。
6. 网络等临时错误可重跑失败任务。代码问题通过新补丁版本修复；回滚时部署上个已验证的版本标签。不要覆盖已发布附件。

分支和标签规则见 [`.github/rulesets/`](.github/rulesets/)。更改检查名称时同步更新 GitHub 上的活动规则。
