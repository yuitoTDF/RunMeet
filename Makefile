VERSION ?= $(shell cat VERSION)
LDFLAGS=-s -w -X runmeet/ui.Version=$(VERSION)
.PHONY: build test docker website server windows android
build: server website
server:
	mkdir -p dist/server
	CGO_ENABLED=0 go build -trimpath -ldflags '$(LDFLAGS)' -o dist/server/runmeet-server$(if $(filter windows,$(GOOS)),.exe,) ./cmd/server
website:
	mkdir -p dist/website
	cp website/* ui/shared/theme.css dist/website/
windows:
	bash android/gradlew -p windows bundle
android:
	bash android/gradlew -p android :app:assembleDebug
test:
	go test -race ./...
	go vet ./...
docker:
	docker build --build-arg VERSION=$(VERSION) -t runmeet:$(VERSION) .
