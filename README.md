# RunMeet

自托管、无中心服务器的会议系统。服务端通过本机管理页面开启会议并生成二维码；客户端扫描二维码后直连对应服务端。

## 架构

- `cmd/server`：Go 服务端，HTTPS/WebSocket 信令、会议状态、二维码、TURN relay。
- `ui/admin`：Material 3 风格管理控制台，默认仅绑定 `127.0.0.1:8090`。
- `ui/client`：浏览器参会端，支持摄像头、麦克风、屏幕共享、文件投递入口、批注入口和本地 WebM 录制。
- 不依赖中心服务或 DNS；二维码使用 `runmeet://公网地址/一次性凭证#证书指纹`。

## 开发

```bash
# 公网地址必须是服务端可被客户端访问的 IPv4:port
make build
dist/runmeet-server -public 203.0.113.10:8443
```

管理员访问 `http://127.0.0.1:8090`。服务端通过自签名 TLS 证书运行，生产部署建议在防火墙放行 `8443/tcp`、`3478/tcp+udp` 和 `50000-50100/udp`，并通过端口映射把服务端实际公网地址写入 `-public`。

## 版本与交付

版本遵循 Semantic Versioning，发布 `vMAJOR.MINOR.PATCH` 标签会触发 Gitea Actions 校验和制品上传。`Dockerfile`、`Makefile` 和 `.gitea/workflows/ci.yml` 已纳入仓库设施。
