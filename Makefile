VERSION ?= 0.1.0
LDFLAGS=-s -w -X runmeet/ui.Version=$(VERSION)
.PHONY: build test release docker
build:
	mkdir -p dist
	go build -trimpath -ldflags '$(LDFLAGS)' -o dist/runmeet-server ./cmd/server
	cp -r ui dist/ui

test:
	go test ./...

release: build
	docker build --build-arg VERSION=$(VERSION) -t runmeet:$(VERSION) .

docker:
	docker build --build-arg VERSION=$(VERSION) -t runmeet:$(VERSION) .
