#!/usr/bin/env python3
"""Android browser acceptance and manual design sessions using local Rust services."""

import argparse
from contextlib import ExitStack, contextmanager
from getpass import getpass
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import urlsplit
from urllib.request import HTTPSHandler, ProxyHandler, build_opener

ANDROID = Path(__file__).resolve().parents[1]
ROOT = ANDROID.parents[1]
APP = "io.calcifer.hibi.demo.fixture"
FIXTURE_CALLBACK = "io.calcifer.hibi.fixture:/oauth2/callback"
DESIGN_CALLBACK = "io.calcifer.hibi.design:/oauth2/callback"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
BROWSER = "com.android.chrome"
PORT = 18443
ORIGIN = f"https://localhost:{PORT}"
SPACE_ID = r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
SPACE_PATH = rf"/api/v1/spaces/{SPACE_ID}"
SHOPPING_PATH = rf"{SPACE_PATH}/shopping/carts"
SPACE_ROUTES = {
    "account": r"/api/v1/account",
    "spaces": r"/api/v1/spaces",
    "detail": SPACE_PATH,
    "leave": rf"{SPACE_PATH}/leave",
    "invitations": rf"{SPACE_PATH}/invitations",
    "revoke": rf"{SPACE_PATH}/invitations/{SPACE_ID}",
    "accept": r"/api/v1/invitations/accept",
    "shopping_carts": SHOPPING_PATH,
    "shopping_cart": rf"{SHOPPING_PATH}/{SPACE_ID}",
    "shopping_items": rf"{SHOPPING_PATH}/{SPACE_ID}/items",
    "shopping_item": rf"{SHOPPING_PATH}/{SPACE_ID}/items/{SPACE_ID}",
}
ISSUER_JWKS = "/oauth2/jwks"
REDIS_IMAGE = "redis@sha256:5af80107c1eeecb484a2269b80a26d12bfa6521787da4663bd9f19f60a163483"
REDIS_NAMESPACE = "hibi-android-fixture"
POSTGRES_IMAGE = "postgres:16.8@sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae"
ACCESS_SECONDS = 15  # Leave time for space creation before the deliberate expiry check.
PROFILES = {
    "emulator-5560": ("hibi-api36", "36", "BE2A.250530.026.F3", "13894323"),
    "emulator-5562": ("hibi-api37", "37", "CE2A.260420.051.A3", "16571990"),
}
IGNORED_HEADERS = {"connection", "content-length", "transfer-encoding"}


def run(command, *, data=None, quiet=True, cwd=None, env=None, check=True, timeout=90):
    result = subprocess.run(command, input=data, cwd=cwd, env=env, timeout=timeout,
                            capture_output=quiet, check=False)
    if check and result.returncode:
        # Do not print subprocess stdout/stderr. Some are transport and test inputs.
        raise RuntimeError(f"command {Path(command[0]).name} failed (exit {result.returncode})")
    return result.stdout if quiet else b""


def adb(serial, *args, **kwargs):
    return run([str(Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"), "-s", serial, *args], **kwargs)


def assert_target(serial, *, design=False):
    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise RuntimeError("Select an emulator by its explicit adb serial")
    if not design and serial not in PROFILES:
        raise RuntimeError("The acceptance suite requires a pinned emulator serial")
    name = adb(serial, "emu", "avd", "name").decode().splitlines()[:1]
    if design:
        selected = next((entry for entry in PROFILES.values() if [entry[0]] == name), None)
        if selected is None:
            raise RuntimeError("Design requires the dedicated hibi-api36 or hibi-api37 AVD")
        profile, sdk, build, revision = selected
    else:
        profile, sdk, build, revision = PROFILES[serial]
        if name != [profile]:
            raise RuntimeError(f"{serial} is not the dedicated {profile} AVD")
    for cmd, expected in [(['getprop', 'sys.boot_completed'], '1'),
                          (['getprop', 'ro.build.version.sdk'], sdk),
                          (['getprop', 'ro.build.id'], build),
                          (['getprop', 'ro.build.version.incremental'], revision),
                          (['settings', 'get', 'global', 'airplane_mode_on'], '1'),
                          (['settings', 'get', 'global', 'wifi_on'], '0')]:
        if adb(serial, "shell", *cmd).decode().strip() != expected:
            raise RuntimeError(f"{serial} must be booted on the pinned image and offline (airplane on, Wi-Fi off)")
    if any(line.split()[-2:-1] == [f"tcp:{PORT}"] for line in adb(serial, "reverse", "--list").decode().splitlines()):
        raise RuntimeError(f"{serial} already has the fixture reverse port")
    if not design:
        packages = adb(serial, "shell", "pm", "list", "packages", APP).decode().splitlines()
        if any(entry.strip() in {f"package:{APP}", f"package:{APP}.test"} for entry in packages):
            raise RuntimeError(f"{serial} already has fixture packages; check teardown before rerunning")


def tls_files(directory):
    def openssl(*args):
        return run(["openssl", *args], cwd=directory)
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-sha256",
            "-subj", "/CN=Hibi disposable AVD fixture CA", "-keyout", "ca.key", "-out", "ca.pem",
            "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign")
    openssl("req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost",
            "-keyout", "tls.key", "-out", "tls.csr")
    (directory / "tls.ext").write_text("subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\n")
    openssl("x509", "-req", "-in", "tls.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial",
            "-out", "tls.pem", "-days", "1", "-sha256", "-extfile", "tls.ext")
    openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", "issuer.key")
    return openssl("x509", "-in", "ca.pem", "-subject_hash_old", "-noout").decode().strip() + ".0"


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def api_route(path):
    return next((name for name, pattern in SPACE_ROUTES.items() if re.fullmatch(pattern, path)), None)


class Proxy(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):  # noqa: N802
        self.forward()

    def do_POST(self):  # noqa: N802
        self.forward()

    def do_DELETE(self):  # noqa: N802
        self.forward()

    def forward(self):
        # One fixture origin; all upstreams are loopback and selected by a fixed path.
        path = urlsplit(self.path).path
        space_route = api_route(path)
        target = self.server.api if space_route else self.server.issuer
        upstream = HTTPConnection("127.0.0.1", target, timeout=5)
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 <= size <= 16_384:
                self.send_error(413)
                return
            body = self.rfile.read(size) if size else None
            headers = {key: value for key, value in self.headers.items() if key.lower() not in IGNORED_HEADERS}
            upstream.request(self.command, self.path, body=body, headers=headers)
            response = upstream.getresponse()
            data = response.read(262_145)
            if len(data) > 262_144:
                self.send_error(502)
                return
            if path == "/oauth2/authorize":
                self.server.authorizations.append((self.command, response.status, b"Allow offline access" in data))
            if path == "/oauth2/token":
                counts = (self.server.refreshes if b"grant_type=refresh_token" in (body or b"").split(b"&")
                          else self.server.exchanges)
                counts.append(response.status)
            if space_route:
                # Keep only fixed route names and status metadata; never IDs, bodies or headers.
                self.server.space_events.append((self.command, space_route, response.status))
            self.send_response(response.status)
            for name, value in response.getheaders():
                if name.lower() not in IGNORED_HEADERS:
                    self.send_header(name, value)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except Exception:
            # Never record request content, headers, or browser callback URLs.
            self.close_connection = True
        finally:
            upstream.close()


class Listener(ThreadingHTTPServer):
    def handle_error(self, *_):
        pass


def redis_integer(port_number, credential, *command):
    def resp(parts):
        return f"*{len(parts)}\r\n".encode() + b"".join(
            f"${len(part)}\r\n{part}\r\n".encode() for part in parts)

    with socket.create_connection(("127.0.0.1", port_number), timeout=1) as connection:
        with connection.makefile("rb") as replies:
            connection.sendall(resp(("AUTH", "hibi-fixture", credential)))
            if replies.readline(128) != b"+OK\r\n":
                raise RuntimeError("Redis fixture authentication failed")
            connection.sendall(resp(command))
            value = replies.readline(128)
            if not re.fullmatch(rb":[0-9]+\r\n", value):
                raise RuntimeError("unexpected Redis fixture response")
            return int(value[1:])


@contextmanager
def redis_fixture(directory):
    # Use the same cached Redis image as the issuer contract suite; never pull an image.
    docker = ["docker", "--host", "unix:///var/run/docker.sock"]
    credential = secrets.token_hex(24)
    acl = directory / "redis.acl"
    acl.write_text(f"user default off\nuser hibi-fixture on >{credential} ~* +@all\n")
    try:
        container = run([*docker, "run", "--pull=never", "--rm", "--detach",
                         "--user", f"{os.getuid()}:{os.getgid()}", "--publish", "127.0.0.1::6379",
                         "--mount", f"type=bind,source={acl},target=/fixture.acl,readonly", REDIS_IMAGE,
                         "redis-server", "--aclfile", "/fixture.acl", "--protected-mode", "no",
                         "--save", "", "--appendonly", "no", "--maxmemory-policy", "noeviction"]).decode().strip()
    except RuntimeError as error:
        raise RuntimeError("could not start local disposable Redis; check Docker and the cached Redis image") from error
    if not re.fullmatch(r"[0-9a-f]{64}", container):
        raise RuntimeError("invalid disposable Redis container ID")
    try:
        address = run([*docker, "port", container, "6379/tcp"]).decode().strip()
        match = re.fullmatch(r"127\.0\.0\.1:(\d+)", address)
        if not match:
            raise RuntimeError("disposable Redis is not bound to loopback")
        port_number = int(match[1])
        for _ in range(40):
            try:
                redis_integer(port_number, credential, "EXISTS", f"{REDIS_NAMESPACE}:control:generation")
                break
            except OSError:
                time.sleep(0.1)
        else:
            raise RuntimeError("disposable Redis did not become ready")
        yield port_number, credential
    finally:
        run([*docker, "stop", "--timeout", "2", container], timeout=10)


@contextmanager
def postgres_fixture(directory):
    docker = ["docker", "--host", "unix:///var/run/docker.sock"]
    password = secrets.token_hex(32)
    password_file = directory / "postgres-password"
    password_file.touch(mode=0o600, exist_ok=False)
    password_file.write_text(password + "\n")
    try:
        container = run([*docker, "create", "--pull=never", "--platform", "linux/amd64",
                         "--log-driver=none", "--publish", "127.0.0.1::5432",
                         "--tmpfs", "/var/lib/postgresql/data",
                         "--env", "POSTGRES_PASSWORD_FILE=/run/hibi-postgres-password",
                         "--mount", f"type=bind,source={password_file},target=/run/hibi-postgres-password,readonly",
                         POSTGRES_IMAGE]).decode().strip()
    except RuntimeError as error:
        raise RuntimeError("could not create local disposable PostgreSQL; check Docker and the cached PostgreSQL image") from error
    if not re.fullmatch(r"[0-9a-f]{64}", container):
        raise RuntimeError("invalid disposable PostgreSQL container ID")
    try:
        run([*docker, "start", container])
        address = run([*docker, "port", container, "5432/tcp"]).decode().strip()
        match = re.fullmatch(r"127\.0\.0\.1:(\d+)", address)
        if not match:
            raise RuntimeError("disposable PostgreSQL is not bound to loopback")
        # TCP readiness excludes the image's temporary Unix-socket-only init server.
        for _ in range(40):
            try:
                run([*docker, "exec", container, "pg_isready", "--quiet", "--host", "127.0.0.1", "--timeout", "1"],
                    timeout=3)
                break
            except RuntimeError:
                time.sleep(0.25)
        else:
            raise RuntimeError("disposable PostgreSQL did not become ready")
        yield f"postgresql://postgres:{password}@127.0.0.1:{match[1]}/postgres"
    finally:
        run([*docker, "rm", "--force", "--volumes", container], timeout=10)


@contextmanager
def services(directory, redis_port, redis_credential, issuer_binary, enable_refresh, *, postgres_url, short_access,
             design_password=None):
    ca = tls_files(directory)
    group = {"member": "hibi-users", "creator": "hibi-users", "recipient": "hibi-users", "nonmember": "other-users"}
    login_inputs = {name: secrets.token_hex(18) for name in group}
    callback = FIXTURE_CALLBACK
    if design_password is not None:
        login_inputs["member"] = design_password
        callback = DESIGN_CALLBACK
    hashes = {}
    users = {}
    for name, password in login_inputs.items():
        ref = f"HIBI_{name.upper()}_HASH"
        line = run(["htpasswd", "-nBiC", "6", name], data=(password + "\n").encode())
        hashes[ref] = line.decode().rstrip().split(":", 1)[1]
        users[name] = {"local-username": name, "password-hash-env": ref, "canonical-subject": "user:" + name,
                       "groups": [group[name]], "authentication-methods": ["password"]}
    issuer_port, api_port = port(), port()
    while api_port == issuer_port:
        api_port = port()
    catalog = directory / "catalog.json"
    hibi = {"id": "hibi-android", "audience": "hibi-api", "allowed-groups": ["hibi-users"],
            "redirect-uris": [callback], "scopes": ["openid", "hibi.time.read"],
            "authentication-methods": ["none"], "grant-types": ["authorization_code"], "require-proof-key": True}
    if enable_refresh:
        hibi["scopes"].append("offline_access")
        hibi["grant-types"].append("refresh_token")
    if short_access:
        hibi["access-token-ttl"] = f"{ACCESS_SECONDS}s"
    catalog.write_text(json.dumps({"identity": {"groups": ["admin", *dict.fromkeys(group.values())], "users": users,
                                                "clients": {"hibi": hibi}}}))
    # Allowlist environment instead of inheriting credentials, issuer config, or proxies.
    env = {"PATH": os.defpath, "AUTH_ISSUER": ORIGIN, "AUTH_LOCAL_LOGIN_ENABLED": "true",
           "AUTH_STATE_ENABLED": "true", "AUTH_STATE_ROLE": "CLOUD", "AUTH_STATE_REDIS_HOST": "127.0.0.1",
           "AUTH_STATE_REDIS_PORT": str(redis_port), "AUTH_STATE_REDIS_NAMESPACE": REDIS_NAMESPACE,
           "AUTH_STATE_REDIS_USERNAME": "hibi-fixture", "AUTH_STATE_REDIS_PASSWORD": redis_credential,
           "AUTH_CLIENT_CATALOG": str(catalog), "AUTH_SIGNING_KEY_LOCATION": str(directory / "issuer.key"), **hashes}
    for name in ("GOOGLE_CLIENT_ID", "GOOGLE_CLIENT_SECRET", "GRAFANA_OIDC_CLIENT_SECRET", "GRAFANA_API_CLIENT_SECRET"):
        env[name] = secrets.token_hex(24)  # required startup placeholders, not valid anywhere
    programs = []
    server = Listener(("127.0.0.1", PORT), Proxy)
    serving = None
    def start(binary, args, settings):
        program = subprocess.Popen([str(binary), *args], cwd=directory, env=settings,
                                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        programs.append(program)
        return program
    try:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.minimum_version = ssl.TLSVersion.TLSv1_2
        tls.load_cert_chain(directory / "tls.pem", directory / "tls.key")
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        server.api, server.issuer = api_port, issuer_port
        server.exchanges, server.refreshes, server.authorizations, server.space_events = [], [], [], []
        serving = threading.Thread(target=server.serve_forever, daemon=True)
        serving.start()
        issuer = start(issuer_binary, ["--serve-connected-preview", str(issuer_port)], env)
        client = build_opener(ProxyHandler({}), HTTPSHandler(context=ssl.create_default_context(cafile=str(directory / "ca.pem"))))
        jwks = directory / "issuer-jwks.json"
        for _ in range(50):
            if issuer.poll() is not None:
                raise RuntimeError("isolated issuer exited at startup")
            try:
                with client.open(ORIGIN + ISSUER_JWKS, timeout=1) as reply:
                    jwks.write_bytes(reply.read(65_537))
                break
            except OSError:
                time.sleep(0.1)
        else:
            raise RuntimeError("isolated issuer JWKS unavailable over validated TLS")
        api = start(ROOT / "app/hibi-backend/target/debug/hibi-backend", [],
                    {"HIBI_ISSUER": ORIGIN, "HIBI_JWKS_FILE": str(jwks), "HIBI_PORT": str(api_port),
                     "HIBI_DATABASE_URL": postgres_url})
        for _ in range(50):
            if api.poll() is not None:
                raise RuntimeError("isolated Hibi API exited at startup")
            try:
                with socket.create_connection(("127.0.0.1", api_port), timeout=1):
                    break
            except OSError:
                time.sleep(0.1)
        else:
            raise RuntimeError("isolated Hibi API unavailable")
        yield ca, login_inputs, server.exchanges, server.refreshes, server.authorizations, server.space_events
    finally:
        for process in programs:
            if process.poll() is None:
                process.terminate()
        for process in programs:
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        if serving is not None:
            server.shutdown()
            serving.join(timeout=5)
        server.server_close()


@contextmanager
def emulator(serial, directory, ca_name, *, design=False):
    assert_target(serial, design=design)
    ca_dir = "/data/misc/user/0/cacerts-added"
    if not re.fullmatch(r"[a-f0-9]{8}\.0", ca_name):
        raise RuntimeError("unexpected fixture CA filename")
    with ExitStack() as cleanup:
        if adb(serial, "shell", "id", "-u").strip() != b"0":
            adb(serial, "root")
            cleanup.callback(adb, serial, "wait-for-device")
            cleanup.callback(adb, serial, "unroot")
            adb(serial, "wait-for-device")
        if adb(serial, "shell", "id", "-u").strip() != b"0":
            raise RuntimeError("dedicated userdebug AVD must support adb root")
        # Refuse to alter an AVD that already has user trust configured. Chrome
        # consults the user CA store; fixture APKs opt into it, other builds do not.
        adb(serial, "shell", f"test ! -e {ca_dir} && mkdir {ca_dir}")
        cleanup.callback(adb, serial, "shell", f"rm -f {ca_dir}/{ca_name} && rmdir {ca_dir}")
        adb(serial, "shell", "am", "force-stop", BROWSER)
        adb(serial, "push", str(directory / "ca.pem"), f"{ca_dir}/{ca_name}")
        adb(serial, "shell", f"chown system:system {ca_dir} {ca_dir}/{ca_name} && "
            f"chmod 755 {ca_dir} && chmod 644 {ca_dir}/{ca_name} && restorecon -R {ca_dir}")
        adb(serial, "reverse", "--no-rebind", f"tcp:{PORT}", f"tcp:{PORT}")
        cleanup.callback(adb, serial, "reverse", "--remove", f"tcp:{PORT}")
        yield


def clear(serial, package):
    if adb(serial, "shell", "pm", "clear", package).strip() != b"Success":
        raise RuntimeError("unable to clear isolated app/browser data")


def browser_test(serial, test, expected, *, access_seconds=None, timeout=120):
    extra = [] if access_seconds is None else ["-e", "hibiAccessSeconds", str(access_seconds)]
    raw = adb(serial, "shell", "am", "instrument", "-w", "-r", "-e", "hibiIsolatedFixture", "true",
              *extra, "-e", "class", f"io.calcifer.hibi.demo.HibiBrowserTest#{test}", RUNNER, timeout=timeout).decode()
    if "OK (1 test)" not in raw or f"INSTRUMENTATION_STATUS: hibiResult={expected}" not in raw.splitlines():
        stage = re.search(r"Hibi browser flow failed at: ([a-zA-Z ]+)", raw)
        raise RuntimeError(stage[0] if stage else f"instrumentation failed in {test}")


def stage_logins(serial, inputs):
    clear(serial, BROWSER)
    clear(serial, APP)
    script = shlex.quote("umask 077; mkdir -p files; cat >files/hibi-login")
    adb(serial, "shell", "-T", f"run-as {APP} sh -c {script}",
        data="".join(f"{name}\n{password}\n" for name, password in inputs).encode())


def membership_calls(events):
    # Detail and invitation reads may follow automatic space selection. Keep every write.
    return [event for event in events if event[0] != "GET" or event[1] in {"account", "spaces"}]


def scenario(serial, name, password, space_events, exchanges, refreshes, authorizations, output, *, require_approval=False):
    stage_logins(serial, [(name, password)])
    before = len(space_events)
    before_exchange, before_refresh, before_auth = len(exchanges), len(refreshes), len(authorizations)
    allowed = name == "member"
    test = "member" if allowed else "nonMember"
    expected = "authorized" if allowed else "denied"
    try:
        browser_test(serial, test, expected)
    except RuntimeError as error:
        raise RuntimeError(f"{error}; authorization statuses: {authorizations[before_auth:]}; "
                           f"code exchange statuses: {exchanges[before_exchange:]}; "
                           f"protected API statuses: {space_events[before:]}") from None
    calls = space_events[before:]
    if allowed and membership_calls(calls) != [
        ("POST", "account", 200), ("GET", "spaces", 200), ("POST", "spaces", 201),
    ]:
        raise RuntimeError(f"authorized sign-in did not list and create a protected space through the real API: {calls}")
    if exchanges[before_exchange:] != ([200] if allowed else []) or refreshes[before_refresh:]:
        raise RuntimeError("unexpected issuer code exchange or refresh in initial sign-in")
    approvals = [status for method, status, _ in authorizations[before_auth:] if method == "POST"]
    if require_approval and approvals != [302]:
        raise RuntimeError("refresh-enabled sign-in did not complete exactly one offline approval")
    if not allowed and (calls or approvals):
        raise RuntimeError("denied sign-in reached the protected API or offline approval")
    png = adb(serial, "exec-out", "run-as", APP, "cat", "cache/hibi-result.png")
    if not png.startswith(b"\x89PNG\r\n\x1a\n"):
        raise RuntimeError("result screenshot missing")
    (output / f"{serial}-{expected}.png").write_bytes(png)
    return {"serial": serial, "scenario": expected, "result": "pass", "api": calls,
            "offlineApprovalCount": len(approvals)}


def renewal_scenario(serial, space_events, exchanges, refreshes, redis_port, redis_credential):
    before = len(space_events)
    exchange_start = len(exchanges)

    def phase(test, result, refresh_statuses, reads):
        adb(serial, "shell", "am", "force-stop", APP)
        refresh_start, calls_start = len(refreshes), len(space_events)
        browser_test(serial, test, result, access_seconds=ACCESS_SECONDS)
        calls = space_events[calls_start:]
        expected = [("POST", "account", 200)] + [("GET", "spaces", 200)] * reads if reads else []
        if (membership_calls(calls) if reads else calls) != expected:
            raise RuntimeError(f"{test}: unexpected protected API statuses: {calls}")
        if refreshes[refresh_start:] != refresh_statuses or exchanges[exchange_start:]:
            raise RuntimeError(f"{test}: unexpected issuer refresh or code exchange count")

    # One list read on restoration, then two more after expiry sharing one refresh.
    phase("restoreAndRenewConcurrently", "concurrent", [200, 200], 3)
    phase("restoreAgain", "restored", [200], 1)
    if redis_integer(redis_port, redis_credential, "INCR", f"{REDIS_NAMESPACE}:control:generation") < 2:
        raise RuntimeError("expected a live issuer generation before invalidating fixture state")
    phase("restoreRejected", "reauthenticate", [400], 0)
    return {"serial": serial, "scenario": "renewal", "result": "pass", "refreshStatuses": [200, 200, 200, 400],
            "api": space_events[before:]}


def shared_spaces_scenario(serial, inputs, exchanges, authorizations, space_events):
    # Use a different creator so this scenario still starts with an empty account.
    stage_logins(serial, [(name, inputs[name]) for name in ("creator", "recipient", "nonmember")])
    before_exchange, before_auth, before_spaces = len(exchanges), len(authorizations), len(space_events)
    try:
        browser_test(serial, "sharedSpaces", "shared-spaces", timeout=300)
    except RuntimeError as error:
        # Report only the allowlisted endpoint names and HTTP statuses, never the inputs.
        raise RuntimeError(f"{error}; shared-space API statuses: {space_events[before_spaces:]}") from None
    approvals = [status for method, status, _ in authorizations[before_auth:] if method == "POST"]
    if exchanges[before_exchange:] != [200, 200, 200] or approvals != [302, 302, 302]:
        raise RuntimeError("expected three eligible logins and no code exchange or approval for the denied recipient")
    # A near-expiry credential may be rejected before mutation and retried once.
    writes = [event for event in space_events[before_spaces:] if event[0] != "GET" and event[2] != 401]
    if writes != [
        ("POST", "account", 200), ("POST", "spaces", 201), ("POST", "invitations", 201),
        ("POST", "account", 200), ("POST", "accept", 200), ("POST", "spaces", 201), ("POST", "leave", 204),
        ("POST", "account", 200), ("POST", "leave", 204),
    ]:
        raise RuntimeError("unexpected shared-space API writes")
    return {"serial": serial, "scenario": "shared-spaces", "result": "pass", "apiWrites": writes,
            "offlineApprovalCount": len(approvals)}


def serve_design(serial, issuer_binary):
    if not sys.stdin.isatty():
        raise RuntimeError("Start design mode from an interactive terminal to enter a local-only password")
    password = getpass("Temporary password for local member (12–72 UTF-8 bytes): ")
    if not 12 <= len(password.encode()) <= 72:
        raise RuntimeError("Expected a local-only password of 12–72 UTF-8 bytes")
    try:
        with tempfile.TemporaryDirectory(prefix="hibi-design.") as temporary:
            directory = Path(temporary)
            with (
                postgres_fixture(directory) as postgres_url,
                redis_fixture(directory) as (redis_port, redis_credential),
                services(directory, redis_port, redis_credential, issuer_binary, True,
                         postgres_url=postgres_url, short_access=False, design_password=password) as session,
                emulator(serial, directory, session[0], design=True),
            ):
                print("Hibi Design is ready. Run the design build in Android Studio and sign in as member.", flush=True)
                print("Keep this terminal open. Ctrl+C stops the local services and discards their database.", flush=True)
                threading.Event().wait()
    except KeyboardInterrupt:
        return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--design", action="store_true", help="serve one dedicated AVD without installing or clearing apps")
    parser.add_argument("--serial", action="append", help="explicit adb serial; acceptance defaults to both pinned serials")
    parser.add_argument("--skip-build", action="store_true", help="reuse locally built fixture APK and Rust binaries")
    parser.add_argument("--sign-in-only", action="store_true", help="skip renewal and shared spaces for compatibility rehearsals")
    parser.add_argument("--code-only", action="store_true", help="use the legacy code-only catalog (implies --sign-in-only)")
    parser.add_argument("--issuer-binary", type=Path, default=ROOT / "authorization-server/target/debug/calcifer-authorization-server",
                        help="override with a locally built issuer binary for compatibility rehearsals")
    parser.add_argument("--apk-dir", type=Path, default=ANDROID / "app/build/outputs/apk",
                        help="override with locally built fixture APKs for compatibility rehearsals")
    args = parser.parse_args()
    sign_in_only = args.sign_in_only or args.code_only
    if args.design and (len(args.serial or []) != 1 or sign_in_only):
        parser.error("--design requires exactly one --serial and cannot run acceptance scenarios")
    if not args.design and args.serial and any(serial not in PROFILES for serial in args.serial):
        parser.error("acceptance requires emulator-5560 or emulator-5562")
    os.umask(0o077)
    serials = args.serial or list(PROFILES)
    for serial in serials:
        assert_target(serial, design=args.design)
    if not args.skip_build:
        for crate in (ROOT / "authorization-server", ROOT / "app/hibi-backend"):
            run(["cargo", "build", "--locked", "--offline", "--target-dir", str(crate / "target")], cwd=crate, quiet=False, timeout=240)
    if args.design:
        return serve_design(serials[0], args.issuer_binary.resolve())
    if not args.skip_build:
        run(["./gradlew", "--offline", "--console=plain", "-PhibiTestBuildType=fixture", "assembleFixture", "assembleFixtureAndroidTest"],
            cwd=ANDROID, quiet=False, timeout=150)
    reports = ANDROID / "build" / "hibi-authenticated"
    reports.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="run.", dir=reports))
    print(f"Hibi evidence: {output}", flush=True)
    results = []
    for serial in serials:
        # Each profile gets a first-time recipient and an empty PostgreSQL database.
        try:
            with tempfile.TemporaryDirectory(prefix="hibi-auth.") as temporary:
                directory = Path(temporary)
                with (
                    postgres_fixture(directory) as postgres_url,
                    redis_fixture(directory) as (redis_port, redis_credential),
                    services(directory, redis_port, redis_credential, args.issuer_binary.resolve(), not args.code_only,
                             postgres_url=postgres_url, short_access=not sign_in_only)
                    as (ca, inputs, exchanges, refreshes, authorizations, space_events),
                    emulator(serial, directory, ca),
                    ExitStack() as cleanup,
                ):
                    cleanup.callback(clear, serial, BROWSER)
                    for package, apk in (
                        (APP, "fixture/app-fixture.apk"),
                        (APP + ".test", "androidTest/fixture/app-fixture-androidTest.apk"),
                    ):
                        adb(serial, "install", str(args.apk_dir.resolve() / apk))
                        cleanup.callback(adb, serial, "uninstall", package)

                    def record(label, check):
                        try:
                            results.append(check())
                        except (RuntimeError, subprocess.TimeoutExpired) as error:
                            results.append({"serial": serial, "scenario": label, "result": "fail",
                                            "reason": str(error) if isinstance(error, RuntimeError) else "instrumentation timed out"})
                        print(json.dumps(results[-1]), flush=True)
                        return results[-1]["result"] == "pass"

                    allowed = record("authorized", lambda: scenario(
                        serial, "member", inputs["member"], space_events, exchanges, refreshes, authorizations, output,
                        require_approval=not sign_in_only))
                    if allowed and not sign_in_only:
                        record("renewal", lambda: renewal_scenario(
                            serial, space_events, exchanges, refreshes, redis_port, redis_credential))
                    record("denied", lambda: scenario(
                        serial, "nonmember", inputs["nonmember"], space_events, exchanges, refreshes, authorizations, output))
                    if not sign_in_only:
                        record("shared-spaces", lambda: shared_spaces_scenario(
                            serial, inputs, exchanges, authorizations, space_events))
        except RuntimeError as error:
            results.append({"serial": serial, "result": "fail", "reason": str(error)})
            print(json.dumps(results[-1]), flush=True)
    (output / "results.json").write_text(json.dumps(results, indent=2) + "\n")
    count = (2 if sign_in_only else 4) * len(serials)
    return 0 if len(results) == count and all(row["result"] == "pass" for row in results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
