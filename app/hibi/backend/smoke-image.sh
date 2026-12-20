#!/usr/bin/env bash
set -euo pipefail

image=${1:?usage: bash smoke-image.sh IMAGE}
backend_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
fixture=$backend_dir/smoke-jwks.json
expected='linux/amd64 10001:10001'
docker_local=(docker --host unix:///var/run/docker.sock)
[[ $("${docker_local[@]}" image inspect --format '{{.Os}}/{{.Architecture}} {{.Config.User}}' -- "$image") == "$expected" ]]
postgres_image=postgres:16.8@sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae

database= container= google_container= fenced_container=
cleanup() {
  local failed=0
  if [[ -n $fenced_container ]]; then "${docker_local[@]}" rm -fv "$fenced_container" >/dev/null || failed=1; fi
  if [[ -n $google_container ]]; then "${docker_local[@]}" rm -fv "$google_container" >/dev/null || failed=1; fi
  if [[ -n $container ]]; then "${docker_local[@]}" rm -fv "$container" >/dev/null || failed=1; fi
  if [[ -n $database ]]; then "${docker_local[@]}" rm -fv "$database" >/dev/null || failed=1; fi
  return "$failed"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Only the two Hibi processes share this network namespace. PostgreSQL trusts
# container-local loopback; the published host ports forward only Hibi HTTP.
# A fresh CI runner may fetch this pinned fixture image; never pull Hibi itself.
database=$("${docker_local[@]}" create --pull=missing --platform linux/amd64 \
  --env POSTGRES_HOST_AUTH_METHOD=trust --tmpfs /var/lib/postgresql/data \
  --publish 127.0.0.1::8081 --publish 127.0.0.1::8082 \
  "$postgres_image" postgres -c listen_addresses=127.0.0.1)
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
  --env HIBI_DELETION_JOURNAL_MODE=unmanaged \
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
    break
  fi
  sleep 1
done
if ((attempt == 30)); then
  echo 'Legacy Hibi image did not become ready.' >&2
  exit 1
fi

# Run the same release image in Google mode against the same disposable schema.
# The closed loopback proxy guarantees the check never calls Google.
create_google() {
  HIBI_DATABASE_URL=postgresql://postgres@127.0.0.1/postgres \
    "${docker_local[@]}" create --pull=never --platform linux/amd64 --read-only \
    --network "container:$database" \
    --cap-drop=ALL --security-opt=no-new-privileges:true --pids-limit=64 --memory=64m --cpus=1 \
    --env TOKIO_WORKER_THREADS=2 --env HIBI_AUTH_MODE=google \
    --env HIBI_GOOGLE_SERVER_CLIENT_ID=123456789-smoke-server.apps.googleusercontent.com \
    --env HIBI_GOOGLE_ANDROID_CLIENT_ID=123456789-smoke-android.apps.googleusercontent.com \
    --env HIBI_GOOGLE_KEYS_PROXY=http://127.0.0.1:9 --env HIBI_BIND_ADDR=0.0.0.0 --env HIBI_DATABASE_URL \
    "$@" -- "$image"
}

expect_fenced() {
  local expected=$1
  shift
  fenced_container=$(create_google --env HIBI_PORT=8083 "$@")
  "${docker_local[@]}" start "$fenced_container" >/dev/null
  [[ $(timeout 10 "${docker_local[@]}" wait "$fenced_container") == 1 ]]
  "${docker_local[@]}" logs "$fenced_container" 2>&1 | grep -Fq "$expected"
  "${docker_local[@]}" rm -fv "$fenced_container" >/dev/null
  fenced_container=
}
# The database has no enrollment checkpoint, as in a pre-enrollment backup.
expect_fenced 'HIBI_DELETION_JOURNAL_MODE must be required, database-only or unmanaged'
expect_fenced 'missing deletion journal configuration' --env HIBI_DELETION_JOURNAL_MODE=required

google_container=$(create_google --env HIBI_PORT=8082 --env HIBI_DELETION_JOURNAL_MODE=database-only)
"${docker_local[@]}" start "$google_container" >/dev/null
canonical=$("${docker_local[@]}" port "$database" 8082/tcp)
[[ "$canonical" =~ ^127\.0\.0\.1:[0-9]+$ ]]
python3 -B - "$address" "$canonical" <<'PY'
import http.client
import json
import re
import sys
import time

legacy, google = sys.argv[1:]

def request(address, path, method='GET', body=None):
    connection = http.client.HTTPConnection(address, timeout=2)
    try:
        headers = {} if body is None else {'Content-Type': 'application/json'}
        connection.request(method, path, body=body, headers=headers)
        response = connection.getresponse()
        return response.status, dict(response.getheaders()), response.read(4096)
    finally:
        connection.close()

for _ in range(30):
    try:
        if request(google, '/healthz')[0] == 204:
            break
    except OSError:
        pass
    time.sleep(0.5)
else:
    raise SystemExit('Google Hibi image did not become ready.')

challenge = '/api/v1/auth/google/challenge'
assert request(legacy, challenge, 'POST')[0] == 404, 'Google challenge exposed by legacy process'
status, headers, raw = request(google, challenge, 'POST')
assert status == 200 and headers.get('cache-control') == 'no-store', 'Google challenge is unavailable or cacheable'
body = json.loads(raw)
assert re.fullmatch(r'[a-f0-9]{64}', body.get('nonce', '')) and body.get('expires_in', 0) > 0, 'Invalid Google challenge'
assert request(google, '/api/v1/auth/google/session', 'POST', b'{"id_token":"fixture-invalid"}')[0] == 401, 'Invalid assertion was not refused'
for path in ('/api/v1/auth/google/link/challenge', '/api/v1/auth/google/link'):
    assert request(google, path, 'POST')[0] == 404, 'Legacy linking exposed by Google process'
for address in (legacy, google):
    assert request(address, '/api/v1/spaces')[0] == 401, 'Protected route accepted an unauthenticated request'
assert request(legacy, '/api/v1/account', 'DELETE')[0] == 405, 'Legacy process enabled deletion'
assert request(google, '/api/v1/account', 'DELETE')[0] == 401, 'Database-only deletion did not require a session'
assert request(google, '/api/v1/account-deletion/web/session')[0] == 404, 'Web deletion exposed without OAuth configuration'
for path in ('/api/v1/i18n/android?locale=en', '/api/v1/shopping/catalog/manifest?schemaVersion=1'):
    old_status, old_headers, _ = request(legacy, path)
    new_status, new_headers, _ = request(google, path)
    assert old_status == new_status == 200 and old_headers['etag'] == new_headers['etag'], 'Catalog differs across modes'
PY
migrated=$("${docker_local[@]}" exec "$database" psql -XAt -U postgres -d postgres -c \
  "SELECT string_agg(version::text, ',' ORDER BY version) FROM _sqlx_migrations WHERE success")
expected_migrations=$(
  for migration in "$backend_dir"/migrations/*.sql; do
    name=${migration##*/}
    if [[ "$name" == *.down.sql ]]; then continue; fi
    version=${name%%_*}
    [[ "$version" =~ ^[1-9][0-9]*$ ]] || exit 1
    printf '%s\n' "$version"
  done | sort -n | paste -sd, -
)
[[ -n "$expected_migrations" && "$migrated" == "$expected_migrations" ]] || {
  echo 'Hibi services started without the expected migration ledger.' >&2; exit 1;
}
"${docker_local[@]}" exec "$database" psql -Xq -U postgres -d postgres -v ON_ERROR_STOP=1 -c \
  'INSERT INTO hibi_deletion_checkpoint (journal_id, applied) VALUES (gen_random_uuid(), 0)'
for mode in unmanaged database-only; do
  expect_fenced 'missing deletion journal configuration' --env "HIBI_DELETION_JOURNAL_MODE=$mode"
done
echo 'Smoke passed: expected migrations, Google routing, database-only deletion, journal enrollment fence and matching public catalogs.'
