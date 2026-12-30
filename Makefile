VERSION ?= $(shell cat VERSION)
LDFLAGS=-s -w -X runmeet/ui.Version=$(VERSION)
EXT=$(if $(filter windows,$(GOOS)),.exe,)
.PHONY: build test docker
build:
	mkdir -p dist
	CGO_ENABLED=0 go build -trimpath -ldflags '$(LDFLAGS)' -o dist/runmeet-server$(EXT) ./cmd/server
	CGO_ENABLED=0 go build -trimpath -ldflags '$(LDFLAGS)' -o dist/runmeet-client$(EXT) ./cmd/client
test:
	go test -race ./...
	go vet ./...
docker:
	docker build --build-arg VERSION=$(VERSION) -t runmeet:$(VERSION) .
