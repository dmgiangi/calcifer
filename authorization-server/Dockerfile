FROM debian:13.8-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
ARG TARGETARCH
RUN test "$TARGETARCH" = amd64 \
    && apt-get update \
    && apt-get install --no-install-recommends -y ca-certificates libgcc-s1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 nonroot \
    && useradd --uid 10001 --gid nonroot --no-create-home --no-log-init \
        --home-dir /nonexistent --shell /usr/sbin/nologin nonroot

COPY --chmod=0555 target/x86_64-unknown-linux-gnu/release/calcifer-authorization-server /usr/local/bin/calcifer-authorization-server
EXPOSE 8080
USER 10001:10001
ENTRYPOINT ["/usr/local/bin/calcifer-authorization-server", "--serve"]
