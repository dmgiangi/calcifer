#!/usr/bin/env bash
set -euo pipefail

image=${1:?usage: bash smoke-image.sh IMAGE}
fixture=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/smoke-jwks.json
expected='linux/amd64 10001:10001'
[[ $(docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Config.User}}' "$image") == "$expected" ]]

container=$(docker run --detach --pull=never --platform linux/amd64 --read-only \
  --cap-drop=ALL --security-opt=no-new-privileges:true --pids-limit=64 --memory=64m --cpus=1 \
  --env TOKIO_WORKER_THREADS=2 --env HIBI_ISSUER=https://issuer.example.test \
  --env HIBI_JWKS_FILE=/jwks.json --env HIBI_BIND_ADDR=0.0.0.0 \
  --mount "type=bind,source=$fixture,target=/jwks.json,readonly" \
  --publish 127.0.0.1::8081 "$image")
trap 'docker rm -f "$container" >/dev/null' EXIT
address=$(docker port "$container" 8081/tcp)
[[ "$address" =~ ^127\.0\.0\.1:[0-9]+$ ]]

status() {
  curl -q --noproxy '*' --silent --connect-timeout 1 --max-time 2 \
    --output /dev/null --write-out '%{http_code}' "http://$address$1"
}

for ((attempt=0; attempt<30; attempt++)); do
  if [[ $(status /healthz) == 204 ]]; then
    [[ $(status /api/v1/time) == 401 ]] || { echo 'Unauthenticated time request did not return 401.' >&2; exit 1; }
    echo 'Smoke passed: internal health returned 204; unauthenticated time returned 401.'
    exit 0
  fi
  sleep 1
done
echo 'Hibi image did not become ready.' >&2
exit 1
