FROM debian:13.8-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
ARG TARGETARCH
RUN test "$TARGETARCH" = amd64 \
    && apt-get update \
    && apt-get install --no-install-recommends -y libgcc-s1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 nonroot \
    && useradd --uid 10001 --gid nonroot --no-create-home --no-log-init \
        --home-dir /nonexistent --shell /usr/sbin/nologin nonroot

COPY --chmod=0555 target/x86_64-unknown-linux-gnu/release/hibi-backend /usr/local/bin/hibi-backend
COPY target/shopping-catalog-image/ /usr/share/hibi/shopping-catalog/
ENV HIBI_CATALOG_IMAGE_DIR=/usr/share/hibi/shopping-catalog
EXPOSE 8081
USER 10001:10001
ENTRYPOINT ["/usr/local/bin/hibi-backend"]
