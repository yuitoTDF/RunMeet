.DEFAULT_GOAL := help
VERSION := $(shell cat VERSION)
GOOS ?= $(shell go env GOOS)
GOARCH ?= $(shell go env GOARCH)
SERVER := dist/server/runmeet-server-$(VERSION)-$(GOOS)-$(GOARCH)$(if $(filter windows,$(GOOS)),.exe)
IMAGE ?= runmeet-server:v$(VERSION)

.PHONY: help server servers website build windows package-windows android android-release test test-web docker release changeset version tag-release clean

help: ## 查看命令和构建产物
	@echo 'RunMeet $(VERSION) · make <目标>'
	@awk -F ':.*## ' '/^[a-z-]+:.*## / {printf "  %-18s %s\n", $$1, $$2}' $(MAKEFILE_LIST)
	@echo '交叉编译示例：make server GOOS=linux GOARCH=arm64'

server: ## 编译当前平台服务端到 dist/server/（Go 1.24+）
	@mkdir -p dist/server
	CGO_ENABLED=0 GOOS=$(GOOS) GOARCH=$(GOARCH) go build -trimpath -ldflags '-s -w -X runmeet/server/ui.Version=$(VERSION)' -o $(SERVER) ./server

servers: ## 交叉编译 Linux、Windows、macOS 的 amd64 和 arm64 服务端
	@set -e; for os in linux windows darwin; do \
		for arch in amd64 arm64; do $(MAKE) server GOOS=$$os GOARCH=$$arch; done; \
	done

website: ## 生成可独立部署的静态官网 dist/website/，无需 Node.js
	@rm -rf dist/website
	@mkdir -p dist/website
	cp website/* server/ui/shared/theme.css dist/website/

build: server website ## 编译本机服务端与静态官网

windows: ## 编译 Windows 客户端依赖到 clients/windows/build/bundle/（JDK 17）
	bash clients/gradlew -p clients/windows bundle

package-windows: ## 在 Windows x64 打包并运行启动检查，输出 dist/windows/（JDK 17）
	pwsh -NoProfile -File clients/windows/package.ps1

android: ## 生成调试签名 APK 到 dist/android/（JDK 17、Android SDK 35）
	bash clients/gradlew -p clients/android :app:assembleDebug
	@mkdir -p dist/android
	cp clients/android/app/build/outputs/apk/debug/app-debug.apk dist/android/runmeet-android-debug.apk

android-release: ## 编译未签名的正式 APK；仅发布任务持有签名密钥
	bash clients/gradlew -p clients/android :app:assembleRelease
	@mkdir -p dist/android
	cp clients/android/app/build/outputs/apk/release/app-release-unsigned.apk dist/android/runmeet-android-unsigned.apk

test: ## 运行 Go 竞态测试与静态检查
	go test -race ./...
	go vet ./...

test-web: build ## 运行双浏览器会议测试（先在 tests/ 安装 Playwright 与 Chromium）
	RUNMEET_SERVER=$(SERVER) npm --prefix tests test

docker: ## 构建本机架构 Linux 镜像（Docker Buildx，可设 IMAGE 和 GOARCH）
	$(MAKE) server GOOS=linux GOARCH=$(GOARCH)
	docker buildx build --load --platform linux/$(GOARCH) --build-arg VERSION=$(VERSION) -t $(IMAGE) .

changeset: ## 交互式添加一条版本变更（Python 3.10+）
	@python3 scripts/changesets.py add

version: ## 汇总变更并更新 VERSION 和 CHANGELOG.md（通常由 CI 执行）
	@python3 scripts/changesets.py version

tag-release: ## 管理员为已合并的版本提交推送带注释的发布标签
	bash scripts/tag-release.sh

release: ## 验证签名并汇总客户端及六个服务端，生成 dist/release/ 和 SHA256SUMS
	bash scripts/release.sh

clean: ## 移除 dist/ 构建产物，保留配置和依赖缓存
	rm -rf dist
