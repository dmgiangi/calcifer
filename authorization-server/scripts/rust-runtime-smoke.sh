#!/usr/bin/env bash
set -euo pipefail

image=${1:?Usage: bash rust-runtime-smoke.sh LOCAL_IMAGE}
platform=linux/amd64
runtime_user=10001:10001
issuer=https://smoke.example.invalid
for tool in docker curl openssl python3; do
    command -v "$tool" >/dev/null || {
        printf 'Required tool is missing: %s\n' "$tool" >&2
        exit 2
    }
done

image_id=$(docker image inspect --format '{{.Id}}' "$image")
[[ $(docker image inspect --format '{{.Os}}/{{.Architecture}} {{.Config.User}}' "$image_id") == "$platform $runtime_user" ]] || {
    printf 'Expected a %s image configured to run as %s\n' "$platform" "$runtime_user" >&2
    exit 1
}

umask 077
scratch=$(mktemp -d)
container=
cleanup() {
    if [[ -n "$container" ]]; then
        docker stop --time 2 "$container" >/dev/null 2>&1 || true
    fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$scratch/issuer.pem" >/dev/null 2>&1
cat > "$scratch/clients.yaml" <<'YAML'
identity:
  groups: [admin]
  users:
    smoke:
      email: smoke@example.invalid
      canonical-subject: user:smoke
      authentication-methods: [google]
      groups: [admin]
YAML
# Only the disposable fixtures are readable to the container UID; the host
# scratch directory remains private. No cluster configuration is used.
chmod 0444 "$scratch/issuer.pem" "$scratch/clients.yaml"
cat > "$scratch/env" <<EOF
AUTH_ISSUER=$issuer
AUTH_STATE_ENABLED=false
AUTH_LOCAL_LOGIN_ENABLED=false
GOOGLE_CLIENT_ID=runtime-smoke
GOOGLE_CLIENT_SECRET=synthetic-smoke-fixture
GRAFANA_OIDC_CLIENT_SECRET=synthetic-smoke-fixture
GRAFANA_API_CLIENT_SECRET=synthetic-smoke-fixture
EOF

container=$(docker run --platform "$platform" --pull=never --detach --rm \
    --read-only --cap-drop ALL --security-opt no-new-privileges \
    --tmpfs /tmp:rw,noexec,nosuid,size=64m --publish 127.0.0.1::8080 \
    --mount "type=bind,src=$scratch/issuer.pem,dst=/var/run/secrets/authorization-server/jwt-private-key.pem,readonly" \
    --mount "type=bind,src=$scratch/clients.yaml,dst=/etc/calcifer/identity/clients.yaml,readonly" \
    --env-file "$scratch/env" "$image_id")
[[ $(docker inspect --format '{{.Image}} {{.HostConfig.ReadonlyRootfs}}' "$container" 2>/dev/null) == "$image_id true" ]] || {
    printf 'Runtime did not start with the expected image and read-only root filesystem\n' >&2
    exit 1
}
port=$(docker port "$container" 8080/tcp)
[[ "$port" =~ ^127\.0\.0\.1:([0-9]+)$ ]] || {
    printf 'Could not determine the loopback health-check port\n' >&2
    exit 1
}
base="http://$port"
fetch() {
    curl --fail --silent --noproxy '*' --connect-timeout 1 --max-time 2 "$base$1"
}
healthy=false
for _ in {1..45}; do
    if ! docker inspect --format '{{.State.Running}}' "$container" 2>/dev/null | grep -qx true; then
        break
    fi
    if fetch /actuator/health/liveness > "$scratch/liveness" &&
       fetch /actuator/health/readiness > "$scratch/readiness" &&
       grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$scratch/liveness" &&
       grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' "$scratch/readiness"; then
        healthy=true
        break
    fi
    sleep 1
done
[[ "$healthy" == true ]] || {
    printf 'Runtime did not reach liveness and readiness using its default --serve entrypoint\n' >&2
    exit 1
}
[[ $(docker exec "$container" /bin/sh -c 'printf "%s:%s" "$(id -u)" "$(id -g)"') == "$runtime_user" ]]
docker exec "$container" grep -q 'BEGIN CERTIFICATE' /etc/ssl/certs/ca-certificates.crt

fetch /.well-known/openid-configuration > "$scratch/discovery.json"
fetch /oauth2/jwks > "$scratch/jwks.json"
fetch /actuator/prometheus > "$scratch/metrics"
grep -Eq '^[a-zA-Z_:][a-zA-Z0-9_:]*(\{|[[:blank:]])' "$scratch/metrics" || {
    printf 'Prometheus endpoint returned no metric samples\n' >&2
    exit 1
}
python3 - "$scratch" "$issuer" <<'PY'
import base64
import json
from pathlib import Path
import subprocess
import sys

path = Path(sys.argv[1])
issuer = sys.argv[2]
try:
    discovery = json.loads((path / "discovery.json").read_text())
    jwks = json.loads((path / "jwks.json").read_text())
    modulus = subprocess.check_output(
        ["openssl", "rsa", "-in", path / "issuer.pem", "-noout", "-modulus"], stderr=subprocess.DEVNULL
    ).strip().split(b"=", 1)[1]
    expected_n = base64.urlsafe_b64encode(bytes.fromhex(modulus.decode())).decode().rstrip("=")
    if discovery["issuer"] != issuer or discovery["jwks_uri"] != issuer + "/oauth2/jwks":
        raise SystemExit("Discovery does not advertise the configured issuer and JWKS URI")
    (key,) = jwks["keys"]
    expected = {"kty": "RSA", "kid": "calcifer-auth", "use": "sig", "alg": "RS256", "n": expected_n, "e": "AQAB"}
    if any(key.get(name) != value for name, value in expected.items()) or key.keys() & {"d", "p", "q", "dp", "dq", "qi", "oth", "k"}:
        raise SystemExit("JWKS does not contain only the expected public signing key")
except (AttributeError, IndexError, KeyError, TypeError, ValueError, subprocess.CalledProcessError):
    raise SystemExit("Runtime returned invalid discovery or JWKS data") from None
PY

printf 'Rust runtime smoke passed: %s %s user=%s rootfs=read-only probes=UP discovery=ok jwks=public metrics=present\n' \
    "$image_id" "$platform" "$runtime_user"
