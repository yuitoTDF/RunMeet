FROM golang:1.24-alpine AS build
WORKDIR /src
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X runmeet/ui.Version=${VERSION:-0.1.0}" -o /runmeet-server ./cmd/server
FROM alpine:3.21
RUN adduser -D -u 10001 runmeet
COPY --from=build /runmeet-server /usr/local/bin/runmeet-server
COPY ui /ui
USER runmeet
EXPOSE 8090 8443 3478/udp 3478/tcp 50000-50100/udp
ENTRYPOINT ["/usr/local/bin/runmeet-server"]
CMD ["-public", "127.0.0.1:8443"]
