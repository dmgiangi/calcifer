FROM debian:13.8-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
ARG TARGETARCH
RUN test "$TARGETARCH" = amd64 \
    && apt-get update \
    && apt-get install --no-install-recommends -y \
        ca-certificates \
        libgcc-s1 \
        libstdc++6 \
        zlib1g=1:1.3.dfsg+really1.3.1-1+deb13u1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 nonroot \
    && useradd --uid 10001 --gid nonroot --no-create-home --no-log-init \
        --home-dir /nonexistent --shell /usr/sbin/nologin nonroot

WORKDIR /app
COPY --chown=nonroot:nonroot target/authorization-server /app/authorization-server
EXPOSE 8080
USER nonroot:nonroot
ENTRYPOINT ["/app/authorization-server"]
