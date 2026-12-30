FROM --platform=$BUILDPLATFORM alpine:3.23 AS setup
RUN mkdir -p /data/runmeet-data && chmod 700 /data/runmeet-data

FROM alpine:3.23
ARG TARGETARCH
ARG VERSION
LABEL org.opencontainers.image.source="https://github.com/yuitoTDF/RunMeet" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.version="${VERSION}"
COPY --from=setup --chown=10001:10001 /data /data
COPY --chmod=755 dist/server/runmeet-server-${VERSION}-linux-${TARGETARCH} /usr/local/bin/runmeet-server
COPY LICENSE /usr/share/licenses/runmeet/LICENSE
WORKDIR /data
USER 10001:10001
EXPOSE 8443/tcp 3478/udp 3478/tcp 50000-50100/udp
ENTRYPOINT ["/usr/local/bin/runmeet-server"]
