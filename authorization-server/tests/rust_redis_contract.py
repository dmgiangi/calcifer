"""Connected Rust HTTP contract against a disposable loopback Redis container."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import secrets
import socket
from socketserver import StreamRequestHandler, ThreadingTCPServer
import subprocess
import tempfile
from threading import Event, Thread
import time
from urllib.parse import parse_qs, urlencode, urlsplit

from http_contract import (
    CALLBACK, EMAIL, SCOPES, SUBJECT, ContractError, document, local_port, redirect,
    request, require, running_fixture,
)
from rust_login_contract import b64url, browser, csrf, generate_key


class RedisError(Exception):
    pass


def read_reply(stream):
    line = stream.readline().removesuffix(b"\r\n")
    kind, body = line[:1], line[1:]
    if kind == b"+":
        return body
    if kind == b":":
        return int(body)
    if kind == b"$":
        length = int(body)
        if length == -1:
            return None
        value = stream.read(length)
        if stream.read(2) != b"\r\n":
            raise RedisError("truncated fixture reply")
        return value
    if kind == b"*":
        return [read_reply(stream) for _ in range(int(body))]
    raise RedisError("fixture Redis command failed")


def redis_command(port, *parts, identity=None):
    with socket.create_connection(("127.0.0.1", port), timeout=2) as conn, conn.makefile("rb") as stream:
        def send(*args):
            fields = [str(arg).encode() for arg in args]
            conn.sendall(f"*{len(fields)}\r\n".encode() + b"".join(
                f"${len(field)}\r\n".encode() + field + b"\r\n" for field in fields))
            return read_reply(stream)

        if identity is not None:
            require(send("AUTH", *identity) == b"OK", "authenticate with fixture Redis ACL")
        return send(*parts)


@contextmanager
def disposable_redis(image):
    port = local_port()
    container = subprocess.run([
        "docker", "run", "--rm", "--detach", "--pull=never", "--publish", f"127.0.0.1:{port}:6379",
        image, "redis-server", "--protected-mode", "no", "--save", "", "--appendonly", "no",
        "--maxmemory-policy", "noeviction",
    ], check=True, capture_output=True, text=True, timeout=20).stdout.strip()
    try:
        deadline = time.monotonic() + 8
        while True:
            try:
                if redis_command(port, "PING") == b"PONG":
                    break
            except (OSError, RedisError):
                pass
            if time.monotonic() >= deadline:
                raise ContractError("fixture Redis did not become ready")
            time.sleep(0.1)
        yield port
    finally:
        subprocess.run(["docker", "stop", "--time", "2", container], check=True,
                       capture_output=True, timeout=10)


def read_frame(stream):
    head = stream.readline()
    if head.startswith(b"*"):
        return head + b"".join(read_frame(stream) for _ in range(int(head[1:])))
    if head.startswith(b"$") and int(head[1:]) >= 0:
        return head + stream.read(int(head[1:]) + 2)
    return head


class FaultRelay(ThreadingTCPServer):
    daemon_threads = True

    def __init__(self, upstream_port):
        super().__init__(("127.0.0.1", 0), RelayHandler)
        self.upstream_port = upstream_port
        self.partitioned = Event()
        self.lose_write_reply = Event()
        self.reply_lost = Event()
        self.lose_advance_reply = Event()
        self.advance_reply_lost = Event()


class RelayHandler(StreamRequestHandler):
    def handle(self):
        relay = self.server
        if relay.partitioned.is_set():
            return
        try:
            with socket.create_connection(("127.0.0.1", relay.upstream_port), timeout=2) as upstream, upstream.makefile("rb") as replies:
                while frame := read_frame(self.rfile):
                    upstream.sendall(frame)
                    reply = read_frame(replies)
                    if relay.lose_write_reply.is_set() and b"STATE_COLLISION" in frame and reply == b":1\r\n":
                        # Redis confirmed the mutation to the relay, but the service never receives it.
                        relay.lose_write_reply.clear()
                        relay.reply_lost.set()
                        return
                    if relay.lose_advance_reply.is_set() and b"SET', KEYS[4], ARGV[2]" in frame and reply == b":1\r\n":
                        relay.lose_advance_reply.clear()
                        relay.advance_reply_lost.set()
                        return
                    self.wfile.write(reply)
        except OSError:
            return  # Request or fixture teardown closed its socket.


@contextmanager
def fault_relay(redis_port):
    with FaultRelay(redis_port) as relay:
        task = Thread(target=relay.serve_forever, daemon=True)
        task.start()
        try:
            yield relay
        finally:
            relay.shutdown()
            task.join()


def check_connected(binary, path, redis_port, relay):
    key = path / "issuer.pem"
    generate_key(key)
    catalog = path / "clients.yaml"
    catalog.write_text(json.dumps({"identity": {"groups": ["admin"], "users": {"fixture": {
        "email": EMAIL, "canonical-subject": SUBJECT, "authentication-methods": ["password"], "groups": ["admin"]
    }}, "clients": {"fixture": {"id": "fixture-app", "secret": "${FIXTURE_APP_SECRET}", "redirect-uris": [CALLBACK],
        "scopes": sorted(SCOPES), "grant-types": ["authorization_code"], "audience": "fixture-resource",
        "authentication-methods": ["client_secret_post"], "require-proof-key": True}}}}))
    password, app_secret, redis_password, java_password = (secrets.token_urlsafe(20) for _ in range(4))
    password_hash = subprocess.run(["htpasswd", "-niBC", "4", EMAIL], input=password + "\n", text=True,
                                   check=True, capture_output=True, timeout=10).stdout.strip().split(":", 1)[1]
    def admin(*parts):
        return redis_command(redis_port, *parts)

    require(admin("ACL", "SETUSER", "rust-fixture", "on", ">" + redis_password, "~auth-rust:*",
                  "+auth", "+eval", "+get", "+set", "+exists", "+del") == b"OK", "install fixture ACL")
    require(admin("ACL", "SETUSER", "java-fixture", "on", ">" + java_password, "~auth:*", "+auth", "+get", "+eval") == b"OK",
            "install fixture for the legacy key pattern")
    read_script = "return redis.call('GET', KEYS[1])"
    for identity, own, other in ((("java-fixture", java_password), "auth:java-fixture", "auth-rust:control:generation"),
                                 (("rust-fixture", redis_password), "auth-rust:control:generation", "auth:java-fixture")):
        # An ACL dry-run does not execute the commands inside a script, so check both
        # the direct and script-mediated reads on this disposable Redis instance.
        redis_command(redis_port, "GET", own, identity=identity)
        redis_command(redis_port, "EVAL", read_script, 1, own, identity=identity)
        for operation in (("GET", other), ("EVAL", read_script, 1, other)):
            try:
                redis_command(redis_port, *operation, identity=identity)
            except RedisError:
                continue
            raise ContractError("Redis credentials could address the other implementation's namespace")
    require(bool(admin("ACL", "LOG")), "Redis logged the intentionally denied fixture checks")
    admin("ACL", "LOG", "RESET")
    require(admin("SET", "auth:java-fixture", "untouched") == b"OK", "install Java namespace fixture")
    ports = (local_port(), local_port())
    require(ports[0] != ports[1], "fixture ports must differ")
    cloud, home = (f"http://127.0.0.1:{port}" for port in ports)
    env = {k: os.environ[k] for k in ("PATH", "LANG") if k in os.environ}
    env.update(AUTH_ISSUER=cloud, AUTH_CLIENT_CATALOG=str(catalog), AUTH_SIGNING_KEY_LOCATION=str(key),
               AUTH_LOCAL_LOGIN_ENABLED="true", AUTH_LOCAL_LOGIN_PASSWORD_HASH=password_hash,
               GOOGLE_CLIENT_ID="fixture-google", GOOGLE_CLIENT_SECRET=secrets.token_urlsafe(20),
               GRAFANA_OIDC_CLIENT_SECRET=secrets.token_urlsafe(20), GRAFANA_API_CLIENT_SECRET=secrets.token_urlsafe(20),
               FIXTURE_APP_SECRET=app_secret, AUTH_STATE_ENABLED="true", AUTH_STATE_REDIS_HOST="127.0.0.1",
               AUTH_STATE_REDIS_PORT=str(relay.server_address[1]), AUTH_STATE_REDIS_USERNAME="rust-fixture",
               AUTH_STATE_REDIS_PASSWORD=redis_password, AUTH_STATE_FAILURE_THRESHOLD="2", AUTH_STATE_PROBE="1h")

    @contextmanager
    def run_role(index, **overrides):
        with (path / "diagnostics.jsonl").open("ab", buffering=0) as diagnostics:
            with running_fixture([str(binary.resolve()), "--serve-connected-preview", str(ports[index])], path,
                                 dict(env, AUTH_STATE_ROLE=("CLOUD", "HOME")[index], **overrides), browser(), (cloud, home)[index],
                                 "/oauth2/jwks", ("Cloud", "Home")[index], diagnostics=diagnostics):
                yield

    verifier = secrets.token_urlsafe(32)
    auth_path = "/oauth2/authorize?" + urlencode({"client_id": "fixture-app", "redirect_uri": CALLBACK,
        "response_type": "code", "scope": "openid email", "code_challenge_method": "S256",
        "code_challenge": b64url(hashlib.sha256(verifier.encode()).digest())})
    client = browser()

    def code_at(base):
        response = request(client, base, auth_path)
        require(response[0] == 302, "authorize through existing session")
        code = parse_qs(urlsplit(response[1]["Location"]).query).get("code", [""])[0]
        require(code.startswith("r.1."), "code belongs to connected generation")
        return code

    def exchange(base, code):
        return request(browser(), base, "/oauth2/token", form={"grant_type": "authorization_code",
            "client_id": "fixture-app", "client_secret": app_secret, "redirect_uri": CALLBACK,
            "code": code, "code_verifier": verifier})

    def userinfo(base, token):
        return request(browser(), base, "/userinfo", headers={"Authorization": "Bearer " + token})

    with run_role(1):
        with run_role(0):
            fields, _ = csrf(client, cloud)
            login = request(client, home, "/login", form={"username": EMAIL, "password": password, **fields})
            redirect(login, home, "/", "Home accepts CSRF issued by Cloud")
            require(request(client, cloud, "/session")[0] == 200, "Cloud reads authenticated Home session")
            code = code_at(cloud)
            require(0 < admin("PTTL", "auth-rust:g:1:code:" + code) <= 300_000, "authorization code has bounded Redis TTL")
        with run_role(0):
            require(request(client, cloud, "/session")[0] == 200, "session survives process restart")
            with ThreadPoolExecutor(max_workers=8) as pool:
                attempts = list(pool.map(lambda i: exchange((cloud, home)[i % 2], code), range(8)))
            require(sorted(attempt[0] for attempt in attempts) == [200] + [400] * 7,
                    "only one redemption across Cloud and Home succeeds")
            tokens = document(next(attempt for attempt in attempts if attempt[0] == 200), 200, "code exchange")
            token = tokens["access_token"]
            for base in (cloud, home):
                require(document(userinfo(base, token), 200, "shared UserInfo")["sub"] == SUBJECT,
                        "both roles read the persisted authorization")
            expired = code_at(home)
            admin("PEXPIRE", "auth-rust:g:1:code:" + expired, 1)
            time.sleep(0.025)
            require(document(exchange(cloud, expired), 400, "expired code")["error"] == "invalid_grant", "reject expired record")
            old = code_at(home)
            admin("SET", "auth-rust:control:generation", 2)
            require(document(exchange(cloud, old), 400, "obsolete code")["error"] == "invalid_grant", "reject old generation")
            require(userinfo(cloud, token)[0] == 401, "UserInfo rejects authorization bound to an old generation")
            redirect(request(client, home, "/session"), home, "/login", "old browser session is not accepted")
            csrf(client, home)
            session = next(c.value for handler in client.handlers if hasattr(handler, "cookiejar") for c in handler.cookiejar
                           if c.name == "CALCIFER_AUTH_RUST")
            require(session.startswith("r.2."), "replacement cookie uses new generation")
            session_key = "auth-rust:g:2:session:" + session
            envelope = json.loads(admin("GET", session_key))
            require(envelope["version"] == 1, "records explicitly identify the Rust format version")
            admin("SET", session_key, json.dumps({**envelope, "version": 99}), "EX", 10)
            require(document(request(client, cloud, "/login/csrf"), 503, "unknown state format")["error"] == "temporarily_unavailable",
                    "unknown format fails closed")
            require(admin("GET", "auth:java-fixture") == b"untouched" and admin("KEYS", "auth:*") == [b"auth:java-fixture"],
                    "Java keyspace is unchanged")
            require(admin("ACL", "LOG") == [], "Rust never attempted a command outside its Redis ACL")
            isolated = check_outage(cloud, home, password, admin, relay)
            connected_keys = set(admin("KEYS", "auth-rust:g:2:*"))
            authorized = request(isolated, home, auth_path)
            require(authorized[0] == 302, "isolated Home authorizes the local session")
            local_code = parse_qs(urlsplit(authorized[1]["Location"]).query).get("code", [""])[0]
            require(local_code.startswith("l."), "isolated code is owned by the local epoch")
            local_tokens = document(exchange(home, local_code), 200, "local code exchange")
            require(document(userinfo(home, local_tokens["access_token"]), 200, "local UserInfo")["sub"] == SUBJECT,
                    "Home stores the authorization locally")
            require(set(admin("KEYS", "auth-rust:g:2:*")) == connected_keys, "local OAuth flow left Redis unchanged")
    with run_role(1):
        for _ in range(2):
            require(request(isolated, home, "/session")[0] == 503, "restarted Home must cross the threshold again")
        redirect(request(isolated, home, "/session"), home, "/login", "restart cannot restore old isolated session")
    marker = secrets.token_urlsafe(24)
    with run_role(0):
        check_recovery(cloud, home, password, admin, relay, run_role, auth_path, exchange)
        require(request(browser(), cloud, "/internal/traefik/forward-auth", headers={"Authorization": "Bearer " + marker})[0] == 401,
                "ForwardAuth rejects unknown bearer")
    diagnostics = (path / "diagnostics.jsonl").read_text()
    for event in ("authorization_state_transition", "authorization_state_recovery", "authentication_success", "forward_auth_outcome"):
        require(event in diagnostics, "structured operational event is recorded")
    for sensitive in (marker, EMAIL, password, app_secret, redis_password, java_password, old, token, session, local_code):
        require(sensitive not in diagnostics, "diagnostics do not disclose identity or authorization values")


def wait_until(check, case, timeout=8):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(0.03)
    raise ContractError(case)


def health(base):
    response = request(browser(), base, "/actuator/health/readiness")
    require(response[0] in (200, 503), "readiness endpoint answers")
    return response[0], document(response, response[0], "readiness")["components"]["authorizationState"]["details"]


def check_recovery(cloud, home, password, admin, relay, run_role, auth_path, exchange):
    settings = {"AUTH_STATE_PROBE": "50ms", "AUTH_STATE_MINIMUM_ISOLATION": "150ms", "AUTH_STATE_STABLE_SUCCESS": "350ms",
                "AUTH_STATE_DRAIN": "1200ms", "AUTH_STATE_LEASE_TTL": "1800ms", "AUTH_STATE_GATE_TTL": "1600ms"}
    generation = "auth-rust:control:generation"
    lease = "auth-rust:control:lease"
    gate = "auth-rust:control:gate"
    # Kill only the disposable Home process while its lease and gate are live.
    with run_role(1, **settings):
        wait_until(lambda: health(home)[1]["mode"] == "ISOLATED", "background probes must detect a Home outage")
        relay.partitioned.clear()
        wait_until(lambda: admin("EXISTS", gate) == 1, "Home must create a recovery gate")
        require(admin("EXISTS", lease) == 1 and admin("GET", generation) == b"2", "gate is established before advancing")
        require(request(browser(), cloud, "/login/csrf")[0] == 503 and health(cloud)[0] == 503,
                "Cloud refuses new requests while draining")
        require(health(home)[0] == 503 and request(browser(), home, "/actuator/health/liveness")[0] == 200,
                "draining affects readiness, not liveness")
    wait_until(lambda: admin("EXISTS", lease, gate) == 0, "crashed recovery owner must not leave a permanent gate")
    require(admin("GET", generation) == b"2", "expired gate does not advance the old generation")
    client = browser()
    fields, _ = csrf(client, cloud)
    redirect(request(client, cloud, "/login", form={"username": EMAIL, "password": password, **fields}),
             cloud, "/", "Cloud resumes unchanged state after gate expiry")
    require(health(cloud)[0] == 200, "Cloud is ready after gate expiry")
    authorization = request(client, cloud, auth_path)
    require(authorization[0] == 302, "connected authorization before automatic recovery")
    old_code = parse_qs(urlsplit(authorization[1]["Location"]).query).get("code", [""])[0]
    require(old_code.startswith("r.2."), "connected code belongs to old generation")

    relay.partitioned.set()
    with run_role(1, **settings):
        wait_until(lambda: health(home)[0] == 200 and health(home)[1]["mode"] == "ISOLATED", "Home is ready in isolation")
        isolated = browser()
        fields, _ = csrf(isolated, home)
        redirect(request(isolated, home, "/login", form={"username": EMAIL, "password": password, **fields}),
                 home, "/", "local login before recovery")
        authorized = request(isolated, home, auth_path)
        require(authorized[0] == 302, "isolated authorization before recovery")
        local_code = parse_qs(urlsplit(authorized[1]["Location"]).query).get("code", [""])[0]
        require(local_code.startswith("l."), "local grant belongs to the isolated epoch")
        relay.lose_advance_reply.set()
        relay.partitioned.clear()
        time.sleep(0.12)
        require(admin("EXISTS", gate) == 0, "a brief Redis success is insufficient to start recovery")
        wait_until(lambda: admin("EXISTS", gate) == 1, "stable Redis connectivity must start recovery")
        require(admin("GET", generation) == b"2" and health(home)[1]["mode"] == "RECOVERING", "generation cannot advance early")
        require(request(client, cloud, "/session")[0] == 503, "gate refuses connected sessions while draining")
        require(relay.advance_reply_lost.wait(5), "Redis must commit an advance whose response the service does not see")
        wait_until(lambda: health(home)[0] == 200 and health(home)[1]["generation"] == 3,
                   "Home must confirm the committed generation without retrying the advance")
        require(admin("GET", generation) == b"3" and admin("EXISTS", gate, lease) == 0, "advance commits once and releases the gate")
        redirect(request(isolated, home, "/session"), home, "/login", "isolated session was discarded")
        redirect(request(client, cloud, "/session"), cloud, "/login", "old connected session was fenced off")
        for code in (local_code, old_code):
            require(document(exchange(home, code), 400, "obsolete code")["error"] == "invalid_grant", "reject obsolete authorization code")
        fields, _ = csrf(client, home)
        redirect(request(client, home, "/login", form={"username": EMAIL, "password": password, **fields}),
                 home, "/", "fresh login works after reconnecting")
        require(request(client, cloud, "/session")[0] == 200, "fresh generation is shared between both roles")
        text = request(browser(), home, "/actuator/prometheus")[2].decode()
        require('http_server_requests_seconds_count{application="authorization-server",role="HOME",status="503"}' in text,
                "existing authorization alerts can see transient HTTP 503s")
        for suffix in ('generation{application="authorization-server",role="HOME"} 3',
                       'mode{application="authorization-server",role="HOME",mode="CONNECTED"} 1',
                       'recovery_total{application="authorization-server",role="HOME",outcome="success"} 1'):
            require(f"authorization_state_{suffix}\n" in text, "Prometheus reports connected mode and exactly one successful recovery")
        old_key = "auth-rust:g:2:code:" + old_code
        require(admin("PTTL", old_key) > 0, "fenced record remains bounded by a Redis TTL")
        admin("PEXPIRE", old_key, 50)
        wait_until(lambda: admin("EXISTS", old_key) == 0, "TTL cleanup removes obsolete data")
        require(admin("GET", generation) == b"3" and admin("GET", "auth:java-fixture") == b"untouched"
                and admin("ACL", "LOG") == [], "recovery and cleanup do not advance twice or access the Java namespace")


def check_outage(cloud, home, password, admin, relay):
    connected = browser()
    fields, _ = csrf(connected, cloud)
    redirect(request(connected, cloud, "/login", form={"username": EMAIL, "password": password, **fields}),
             cloud, "/", "connected fixture signs in")
    require(request(connected, home, "/session")[0] == 200, "Home accepts the connected session before partition")

    admin("SET", "auth-rust:control:gate", "fixture-owner", "PX", 10_000)
    for _ in range(3):
        require(request(connected, home, "/session")[0] == 503, "recovery gate must not trigger Home fallback")
    admin("DEL", "auth-rust:control:gate")
    require(request(connected, home, "/session")[0] == 200, "Home stays connected after the gate is removed")

    pattern = "auth-rust:g:2:session:*"
    before = set(admin("KEYS", pattern))
    relay.lose_write_reply.set()
    ambiguous = request(browser(), home, "/login/csrf")
    require(relay.reply_lost.is_set() and ambiguous[0] == 503 and "Set-Cookie" not in ambiguous[1],
            "a completed mutation with a lost reply fails without returning a cookie")
    after = set(admin("KEYS", pattern))
    require(len(after - before) == 1, "Redis applied the mutation exactly once even though the response was lost")

    relay.partitioned.set()
    failed = request(connected, home, "/login/csrf")
    require(failed[0] == 503 and "Set-Cookie" not in failed[1], "request crossing the threshold also fails")
    redirect(request(connected, home, "/session"), home, "/login", "isolated Home rejects the connected cookie")
    require(request(connected, home, "/oauth2/authorization/google")[0] == 503, "Google redirect is disabled in isolation")
    require(request(connected, home, "/login/oauth2/code/google")[0] == 503, "Google callback is disabled in isolation")
    isolated = browser()
    fields, cookie = csrf(isolated, home)
    require("CALCIFER_AUTH_RUST=l." in cookie, "isolated Home selects a local epoch")
    redirect(request(isolated, home, "/login", form={"username": EMAIL, "password": password, **fields}),
             home, "/", "Home can log in by password without Redis")
    require(request(isolated, home, "/session")[0] == 200, "isolated Home session is usable")
    for _ in range(3):
        unavailable = request(isolated, cloud, "/login/csrf")
        require(unavailable[0] == 503 and "Set-Cookie" not in unavailable[1], "Cloud never selects a local route")
    require(request(browser(), cloud, "/oauth2/token", form={"grant_type": "client_credentials"})[0] == 503,
            "Cloud token endpoint respects unavailable state")
    require(request(browser(), cloud, "/oauth2/jwks")[0] == 200, "Cloud still serves public signing keys")
    require(set(admin("KEYS", pattern)) == after, "isolated Home did not write back to Redis")
    return isolated


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--redis-image", default="redis:7.4.2", help="preloaded local Redis image (no pull)")
    args = parser.parse_args()
    try:
        with disposable_redis(args.redis_image) as redis_port, tempfile.TemporaryDirectory(prefix="auth-redis-fixture-") as tmp:
            with fault_relay(redis_port) as relay:
                check_connected(args.binary, Path(tmp), redis_port, relay)
    except (ContractError, RedisError, OSError, subprocess.SubprocessError) as exc:
        parser.exit(1, f"Rust Redis contract failed: {exc if isinstance(exc, ContractError) else type(exc).__name__}\n")
    print("Rust Redis contract passed: shared state, restart, one-time redemption, outage routing, fenced recovery and telemetry")
