FROM node:22.23.3-alpine@sha256:0a7108bf6c7bf5de370ffb1a3ed6be93d405b43ff159f681a8d18c0e2bc2e402 AS build
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci
COPY haproxy.cfg vite.config.ts tsconfig.json hibi.html support.html privacy.html delete-account.html site.css ./
COPY src/ src/
RUN npm run build \
    && npm exec -- vite build --mode inactive --outDir dist/inactive \
    && set -- dist/assets/*.js && test "$#" = 1 && test -f "$1" && js=${1##*/} \
    && set -- dist/assets/*.css && test "$#" = 1 && test -f "$1" && css=${1##*/} \
    && sed -e "s/@PORTAL_SCRIPT@/$js/g" -e "s/@PORTAL_STYLE@/$css/g" haproxy.cfg > dist/haproxy.cfg

FROM haproxy:3.4-alpine@sha256:8aa6458a9d22a8364a2d2ee9ce93de0cc4a2789e3cf63f0b44adc972863724d7
COPY site.css /site/
COPY --from=build /build/dist/ /site/
EXPOSE 8080
USER 99:99
CMD ["-W", "-db", "-f", "/site/haproxy.cfg"]
