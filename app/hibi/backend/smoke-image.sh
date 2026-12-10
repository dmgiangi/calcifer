#!/usr/bin/env bash
set -euo pipefail

image=${1:?usage: bash smoke-image.sh IMAGE}
backend_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
fixture=$backend_dir/smoke-jwks.json
expected='linux/amd64 10001:10001'
docker_local=(docker --host unix:///var/run/docker.sock)
[[ $("${docker_local[@]}" image inspect --format '{{.Os}}/{{.Architecture}} {{.Config.User}}' -- "$image") == "$expected" ]]
postgres_image=postgres:16.8@sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae

database= container=
cleanup() {
  local failed=0
  if [[ -n $container ]]; then "${docker_local[@]}" rm -fv "$container" >/dev/null || failed=1; fi
  if [[ -n $database ]]; then "${docker_local[@]}" rm -fv "$database" >/dev/null || failed=1; fi
  return "$failed"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Only Hibi shares this network namespace. PostgreSQL trusts connections on
# container-local loopback; the published host port forwards only Hibi HTTP.
# A fresh CI runner may fetch this pinned fixture image; never pull Hibi itself.
database=$("${docker_local[@]}" create --pull=missing --platform linux/amd64 \
  --env POSTGRES_HOST_AUTH_METHOD=trust --tmpfs /var/lib/postgresql/data \
  --publish 127.0.0.1::8081 "$postgres_image" postgres -c listen_addresses=127.0.0.1)
"${docker_local[@]}" start "$database" >/dev/null
for ((attempt=0; attempt<40; attempt++)); do
  if "${docker_local[@]}" exec "$database" pg_isready --quiet --host 127.0.0.1 --timeout 1; then
    break
  fi
  sleep 0.25
done
if ((attempt == 40)); then
  echo 'Disposable PostgreSQL did not become ready.' >&2
  exit 1
fi

container=$(HIBI_DATABASE_URL=postgresql://postgres@127.0.0.1/postgres \
  "${docker_local[@]}" create --pull=never --platform linux/amd64 --read-only \
  --network "container:$database" \
  --cap-drop=ALL --security-opt=no-new-privileges:true --pids-limit=64 --memory=64m --cpus=1 \
  --env TOKIO_WORKER_THREADS=2 --env HIBI_ISSUER=https://issuer.example.test \
  --env HIBI_JWKS_FILE=/jwks.json --env HIBI_BIND_ADDR=0.0.0.0 --env HIBI_DATABASE_URL \
  --mount "type=bind,source=$fixture,target=/jwks.json,readonly" -- "$image")
"${docker_local[@]}" start "$container" >/dev/null
address=$("${docker_local[@]}" port "$database" 8081/tcp)
[[ "$address" =~ ^127\.0\.0\.1:[0-9]+$ ]]

status() {
  curl -q --noproxy '*' --silent --connect-timeout 1 --max-time 2 \
    --output /dev/null --write-out '%{http_code}' "http://$address$1"
}

for ((attempt=0; attempt<30; attempt++)); do
  if [[ $(status /healthz) == 204 ]]; then
    [[ $(status /api/v1/time) == 401 ]] || { echo 'Unauthenticated time request did not return 401.' >&2; exit 1; }
    [[ $(status /api/v1/spaces) == 401 ]] || { echo 'Unauthenticated spaces request did not return 401.' >&2; exit 1; }
    for locale in en it; do
      path="/api/v1/i18n/android?locale=$locale"
      [[ $(status "$path") == 200 ]] &&
        curl -q --noproxy '*' --fail --silent --connect-timeout 1 --max-time 2 "http://$address$path" |
          cmp -s "$backend_dir/../localization/$locale.json" - || {
        echo "Public $locale catalog response did not match the source bytes." >&2; exit 1;
      }
    done
    python3 -B - "$address" "$backend_dir/target/shopping-catalog-image" <<'PY'
import hashlib
import http.client
import json
from pathlib import Path
import sys

address, package = sys.argv[1], Path(sys.argv[2])
root = '/api/v1/shopping/catalog'


def request(path, headers=None):
    connection = http.client.HTTPConnection(address, timeout=3)
    try:
        connection.request('GET', root + path, headers=headers or {})
        response = connection.getresponse()
        return response.status, response.getheaders(), response.read()
    finally:
        connection.close()


manifests = sorted((package / 'manifests').glob('*.json'), key=lambda path: int(path.stem))
assert manifests, 'Missing packaged manifest'
latest = {}
for path in manifests:
    body = path.read_bytes()
    manifest = json.loads(body)
    latest[manifest['schemaVersion']] = body
    for entry in manifest['files']:
        digest = entry['sha256']
        status, headers, served = request('/files/' + digest)
        assert status == 200 and served == (package / 'objects' / digest).read_bytes()
        assert hashlib.sha256(served).hexdigest() == digest
        assert dict(headers)['cache-control'] == 'public, max-age=31536000, immutable'
for version, body in latest.items():
    path = '/manifest?schemaVersion=' + str(version)
    etag = '"sha256-' + hashlib.sha256(body).hexdigest() + '"'
    status, headers, served = request(path)
    assert status == 200 and served == body and dict(headers)['etag'] == etag
    status, headers, served = request(path, {'If-None-Match': etag})
    assert status == 304 and served == b'' and dict(headers)['etag'] == etag
PY
    migrated=$("${docker_local[@]}" exec "$database" psql -XAt -U postgres -d postgres -c "SELECT to_regclass('public.space_memberships') IS NOT NULL")
    [[ "$migrated" == t ]] || { echo 'Hibi became ready without its PostgreSQL schema.' >&2; exit 1; }
    echo 'Smoke passed: PostgreSQL schema installed, public catalogs match, health returned 204, and protected endpoints returned 401.'
    exit 0
  fi
  sleep 1
done
echo 'Hibi image did not become ready.' >&2
exit 1
