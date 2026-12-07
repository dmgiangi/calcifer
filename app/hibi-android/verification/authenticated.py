#!/usr/bin/env python3
"""Disposable Android 16/17 browser acceptance; loopback TLS and real Rust services."""

import argparse
from contextlib import ExitStack, contextmanager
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
import tempfile
import threading
import time
from urllib.parse import urlsplit
from urllib.request import HTTPSHandler, ProxyHandler, build_opener

ANDROID = Path(__file__).resolve().parents[1]
ROOT = ANDROID.parents[1]
APP = "io.calcifer.hibi.demo.fixture"
RUNNER = APP + ".test/androidx.test.runner.AndroidJUnitRunner"
BROWSER = "com.android.chrome"
PORT = 18443
ORIGIN = f"https://localhost:{PORT}"
TIME_PATH = "/api/v1/time"
ISSUER_JWKS = "/oauth2/jwks"
PROFILES = {
    "emulator-5560": ("hibi-api36", "36", "BE2A.250530.026.F3", "13894323"),
    "emulator-5562": ("hibi-api37", "37", "CE2A.260420.051.A3", "16571990"),
}
IGNORED_HEADERS = {"connection", "content-length", "transfer-encoding"}
UTC = r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z"


def run(command, *, data=None, quiet=True, cwd=None, env=None, check=True, timeout=90):
    result = subprocess.run(command, input=data, cwd=cwd, env=env, timeout=timeout,
                            capture_output=quiet, check=False)
    if check and result.returncode:
        # Do not print subprocess stdout/stderr. Some are transport and test inputs.
        raise RuntimeError(f"command {Path(command[0]).name} failed (exit {result.returncode})")
    return result.stdout if quiet else b""


def adb(serial, *args, **kwargs):
    return run([str(Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"), "-s", serial, *args], **kwargs)


def assert_target(serial):
    profile, sdk, build, revision = PROFILES[serial]
    if adb(serial, "emu", "avd", "name").decode().splitlines()[:1] != [profile]:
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


class Proxy(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):  # noqa: N802
        self.forward()

    def do_POST(self):  # noqa: N802
        self.forward()

    def forward(self):
        # One fixture origin; all upstreams are loopback and selected by a fixed path.
        path = urlsplit(self.path).path
        target = self.server.api if path == TIME_PATH else self.server.issuer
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
            if path == "/oauth2/token":
                self.server.exchanges.append(response.status)
            if path == TIME_PATH and response.status == 200:
                stamp = json.loads(data)["timestamp"]
                if not re.fullmatch(UTC, stamp):
                    self.send_error(502)
                    return
                self.server.events.append({"request": secrets.token_hex(8), "timestamp": stamp})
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


@contextmanager
def services(directory):
    ca = tls_files(directory)
    group = {"member": "hibi-users", "nonmember": "other-users"}
    login_inputs = {name: secrets.token_hex(18) for name in group}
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
    catalog.write_text(json.dumps({"identity": {"groups": ["admin", *group.values()], "users": users,
        "clients": {"hibi": {"id": "hibi-android", "audience": "hibi-api", "allowed-groups": ["hibi-users"],
            "redirect-uris": ["io.calcifer.hibi.fixture:/oauth2/callback"], "scopes": ["openid", "hibi.time.read"],
            "authentication-methods": ["none"], "grant-types": ["authorization_code"], "require-proof-key": True}}}}))
    # Allowlist environment instead of inheriting credentials, issuer config, or proxies.
    env = {"PATH": os.defpath, "AUTH_ISSUER": ORIGIN, "AUTH_LOCAL_LOGIN_ENABLED": "true",
           "AUTH_STATE_ENABLED": "false", "AUTH_CLIENT_CATALOG": str(catalog),
           "AUTH_SIGNING_KEY_LOCATION": str(directory / "issuer.key"), **hashes}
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
        server.api, server.issuer, server.events, server.exchanges = api_port, issuer_port, [], []
        serving = threading.Thread(target=server.serve_forever, daemon=True)
        serving.start()
        issuer = start(ROOT / "authorization-server/target/debug/calcifer-authorization-server",
                       ["--serve-interactive-preview", str(issuer_port)], env)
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
                    {"HIBI_ISSUER": ORIGIN, "HIBI_JWKS_FILE": str(jwks), "HIBI_PORT": str(api_port)})
        for _ in range(50):
            if api.poll() is not None:
                raise RuntimeError("isolated time API exited at startup")
            try:
                with socket.create_connection(("127.0.0.1", api_port), timeout=1):
                    break
            except OSError:
                time.sleep(0.1)
        else:
            raise RuntimeError("isolated time API unavailable")
        yield ca, login_inputs, server.events, server.exchanges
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
def emulator(serial, directory, ca_name):
    assert_target(serial)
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
        adb(serial, "reverse", f"tcp:{PORT}", f"tcp:{PORT}")
        cleanup.callback(adb, serial, "reverse", "--remove", f"tcp:{PORT}")
        yield


def clear(serial, package):
    if adb(serial, "shell", "pm", "clear", package).strip() != b"Success":
        raise RuntimeError("unable to clear isolated app/browser data")


def scenario(serial, name, password, events, exchanges, output):
    clear(serial, BROWSER)
    clear(serial, APP)
    before = len(events)
    before_exchange = len(exchanges)
    script = shlex.quote("umask 077; mkdir -p files; cat >files/hibi-login")
    adb(serial, "shell", "-T", f"run-as {APP} sh -c {script}", data=f"{name}\n{password}\n".encode())
    allowed = name == "member"
    test = "member" if allowed else "nonMember"
    raw = adb(serial, "shell", "am", "instrument", "-w", "-r", "-e", "hibiIsolatedFixture", "true",
              "-e", "class", f"io.calcifer.hibi.demo.HibiBrowserTest#{test}", RUNNER, timeout=105).decode()
    expected = "authorized" if allowed else "denied"
    if "OK (1 test)" not in raw or f"INSTRUMENTATION_STATUS: hibiResult={expected}" not in raw:
        stage = re.search(r"Hibi browser flow failed at: ([a-zA-Z ]+)", raw)
        reason = stage[0] if stage else "instrumentation did not report a successful scenario"
        raise RuntimeError(f"{reason}; issuer exchange statuses: {exchanges[before_exchange:]}")
    observed = re.findall(rf"^INSTRUMENTATION_STATUS: hibiObservedUtc=({UTC})\r?$", raw, re.M)
    calls = events[before:]
    if allowed and (len(observed) != 1 or len(calls) != 1 or calls[0]["timestamp"] != observed[0]):
        raise RuntimeError("Hibi and the real API did not report the same single UTC timestamp")
    if exchanges[before_exchange:] != ([200] if allowed else []):
        raise RuntimeError("unexpected issuer code exchange count or status")
    if not allowed and (observed or calls):
        raise RuntimeError("denied scenario produced protected time")
    png = adb(serial, "exec-out", "run-as", APP, "cat", "cache/hibi-result.png")
    if not png.startswith(b"\x89PNG\r\n\x1a\n"):
        raise RuntimeError("result screenshot missing")
    (output / f"{serial}-{expected}.png").write_bytes(png)
    return {"serial": serial, "scenario": expected, "result": "pass", "api": calls}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", action="append", choices=PROFILES, help="default: run both dedicated AVDs")
    parser.add_argument("--skip-build", action="store_true", help="reuse locally built fixture APK and Rust binaries")
    args = parser.parse_args()
    os.umask(0o077)
    serials = args.serial or list(PROFILES)
    for serial in serials:
        assert_target(serial)
    if not args.skip_build:
        for crate in (ROOT / "authorization-server", ROOT / "app/hibi-backend"):
            run(["cargo", "build", "--locked", "--offline", "--target-dir", str(crate / "target")], cwd=crate, quiet=False, timeout=240)
        run(["./gradlew", "--offline", "--console=plain", "-PhibiTestBuildType=fixture", "assembleFixture", "assembleFixtureAndroidTest"],
            cwd=ANDROID, quiet=False, timeout=150)
    reports = ANDROID / "build" / "hibi-authenticated"
    reports.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="run.", dir=reports))
    print(f"Hibi evidence: {output}", flush=True)
    results = []
    with tempfile.TemporaryDirectory(prefix="hibi-auth.") as temporary:
        directory = Path(temporary)
        with services(directory) as (ca, inputs, events, exchanges):
            for serial in serials:
                try:
                    with emulator(serial, directory, ca), ExitStack() as cleanup:
                        cleanup.callback(clear, serial, BROWSER)
                        for package, apk in (
                            (APP, "fixture/app-fixture.apk"),
                            (APP + ".test", "androidTest/fixture/app-fixture-androidTest.apk"),
                        ):
                            adb(serial, "install", str(ANDROID / "app/build/outputs/apk" / apk))
                            cleanup.callback(adb, serial, "uninstall", package)
                        for name, password in inputs.items():
                            expected = "authorized" if name == "member" else "denied"
                            try:
                                results.append(scenario(serial, name, password, events, exchanges, output))
                            except (RuntimeError, subprocess.TimeoutExpired) as error:
                                results.append({"serial": serial, "scenario": expected, "result": "fail",
                                                "reason": str(error) if isinstance(error, RuntimeError) else "instrumentation timed out"})
                            print(json.dumps(results[-1]), flush=True)
                except RuntimeError as error:
                    results.append({"serial": serial, "result": "fail", "reason": str(error)})
                    print(json.dumps(results[-1]), flush=True)
    (output / "results.json").write_text(json.dumps(results, indent=2) + "\n")
    return 0 if len(results) == 2 * len(serials) and all(row["result"] == "pass" for row in results) else 1


if __name__ == "__main__":
    raise SystemExit(main())
