"""Rehearse switching just Home and restoring Java with a disposable Redis."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
from urllib.parse import parse_qs, urlencode, urlsplit

from http_contract import (CALLBACK, EMAIL, FORWARD_AUTH, SCOPES, SUBJECT, ContractError,
                           document, local_port, redirect, request, require, running_fixture)
from rust_login_contract import b64url, browser, generate_key
from rust_redis_contract import RedisError, disposable_redis, redis_command


def rehearse(jar, rust, path, redis_port):
    key, catalog = path / "issuer.pem", path / "clients.yaml"
    generate_key(key)
    password, client_secret, machine_secret, grafana_secret, google_secret, java_redis, rust_redis = (
        secrets.token_urlsafe(24) for _ in range(7))
    password_hash = subprocess.run(["htpasswd", "-niBC", "4", EMAIL], input=password + "\n", text=True,
                                   check=True, capture_output=True, timeout=10).stdout.strip().split(":", 1)[1]
    app = {"id": "fixture-app", "secret": "${FIXTURE_APP_SECRET}", "redirect-uris": [CALLBACK],
           "scopes": sorted(SCOPES), "grant-types": ["authorization_code"],
           "authentication-methods": ["client_secret_post"], "require-proof-key": True, "audience": "fixture-resource"}
    identity = {"groups": ["admin"], "users": {"fixture": {"email": EMAIL, "canonical-subject": SUBJECT,
                "groups": ["admin"], "authentication-methods": ["password", "google"]}}, "clients": {"app": app}}
    catalog.write_text(json.dumps({"identity": identity}))

    def admin(*parts):
        return redis_command(redis_port, *parts)

    require(admin("ACL", "SETUSER", "fixture-java", "on", ">" + java_redis, "~auth:*", "+@read", "+@write",
                  "+@connection", "+@transaction", "+@scripting", "+info", "+scan", "+unlink", "+pttl", "+ttl", "+del") == b"OK",
            "install isolated Java ACL")
    require(admin("ACL", "SETUSER", "fixture-rust", "on", ">" + rust_redis, "~auth-rust:*",
                  "+auth", "+get", "+eval", "+set", "+exists", "+del") == b"OK", "install isolated Rust ACL")
    cloud_port, home_port = local_port(), local_port()
    require(cloud_port != home_port, "fixture edges need different ports")
    cloud, home = (f"http://127.0.0.1:{port}" for port in (cloud_port, home_port))
    env = {k: os.environ[k] for k in ("PATH", "LANG") if k in os.environ}
    env.update(AUTH_ISSUER=cloud, AUTH_LOCAL_LOGIN_ENABLED="true", AUTH_LOCAL_LOGIN_USERNAME=EMAIL,
               AUTH_LOCAL_LOGIN_PASSWORD_HASH=password_hash, GOOGLE_CLIENT_ID="fixture-google",
               GOOGLE_CLIENT_SECRET=google_secret, GRAFANA_OIDC_CLIENT_SECRET=grafana_secret,
               GRAFANA_API_CLIENT_SECRET=machine_secret, FIXTURE_APP_SECRET=client_secret,
               AUTH_STATE_ENABLED="true", AUTH_STATE_REDIS_HOST="127.0.0.1", AUTH_STATE_REDIS_PORT=str(redis_port),
               MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED="false")
    require(not Path("/etc/calcifer/identity/clients.yaml").exists(), "do not run the Java fixture with a deployed catalog")

    def java_role(port, role, base):
        java_identity = {**identity, "signing-key-location": key.as_uri(), "issuer": cloud,
                         "clients": {"app": {**app, "secret": client_secret}}}
        java_env = dict(env, AUTH_STATE_ROLE=role, AUTH_STATE_REDIS_NAMESPACE="auth",
                        AUTH_STATE_REDIS_USERNAME="fixture-java", AUTH_STATE_REDIS_PASSWORD=java_redis,
                        SPRING_APPLICATION_JSON=json.dumps({"identity": java_identity,
                                                            "server": {"address": "127.0.0.1", "port": port}}))
        return running_fixture(["java", "-jar", str(jar.resolve())], path, java_env, browser(), base,
                               "/actuator/health/readiness", "Java " + role)

    def rust_home():
        rust_env = dict(env, AUTH_STATE_ROLE="HOME", AUTH_STATE_REDIS_NAMESPACE="auth-rust",
                        AUTH_STATE_REDIS_USERNAME="fixture-rust", AUTH_STATE_REDIS_PASSWORD=rust_redis,
                        AUTH_SIGNING_KEY_LOCATION=str(key), AUTH_CLIENT_CATALOG=str(catalog))
        return running_fixture([str(rust.resolve()), "--serve-connected-preview", str(home_port)],
                               path, rust_env, browser(), home, "/actuator/health/readiness", "Rust HOME")

    def sign_in(base):
        client = browser()
        csrf = document(request(client, base, "/login/csrf"), 200, "edge CSRF")
        redirect(request(client, base, "/login", form={"username": EMAIL, "password": password,
                                                       csrf["parameterName"]: csrf["token"]}), base, "/", "edge login")
        return client

    verifier = secrets.token_urlsafe(32)
    auth_path = "/oauth2/authorize?" + urlencode({"client_id": "fixture-app", "response_type": "code", "redirect_uri": CALLBACK,
        "scope": "openid", "code_challenge_method": "S256", "code_challenge": b64url(hashlib.sha256(verifier.encode()).digest())})

    def new_code(session, base):
        result = request(session, base, auth_path)
        require(result[0] == 302, "edge authorization redirects")
        code = parse_qs(urlsplit(result[1]["Location"]).query).get("code", [""])[0]
        require(bool(code), "edge authorization issues a code")
        return code

    def redeem(base, code):
        return request(browser(), base, "/oauth2/token", form={"grant_type": "authorization_code", "redirect_uri": CALLBACK,
            "client_id": "fixture-app", "client_secret": client_secret, "code_verifier": verifier, "code": code})

    def machine_token(base):
        basic = "Basic " + base64.b64encode(f"grafana-api:{machine_secret}".encode()).decode()
        return document(request(browser(), base, "/oauth2/token", form={"grant_type": "client_credentials", "scope": "grafana.api"},
                                headers={"Authorization": basic}), 200, "edge machine token")["access_token"]

    def accepts_machine(base, token):
        response = request(browser(), base, FORWARD_AUTH, headers={"Authorization": "Bearer " + token})
        require(response[0] == 204 and response[1].get("X-WEBAUTH-USER") == "service:grafana-api", "other edge accepts machine token")

    def must_sign_in(session, base):
        response = request(session, base, "/session", headers={"Accept": "text/html"})
        if response[0] != 401:
            redirect(response, base, "/login", "foreign cookie requires a new login")

    def rejects_code(base, code):
        require(document(redeem(base, code), 400, "foreign authorization code")["error"] == "invalid_grant",
                "foreign grant is not consumed")

    with java_role(cloud_port, "CLOUD", cloud):
        with java_role(home_port, "HOME", home):
            legacy_session = sign_in(home)
            require(request(legacy_session, cloud, "/session")[0] == 200, "legacy Home session is stored in shared Redis")
            legacy_code = new_code(legacy_session, home)
            legacy_machine = machine_token(home)
        with rust_home():
            must_sign_in(legacy_session, home)
            rejects_code(home, legacy_code)
            accepts_machine(home, legacy_machine)
            rust_session = sign_in(home)
            rust_code = new_code(rust_session, home)
            rust_machine = machine_token(home)
            must_sign_in(rust_session, cloud)
            rejects_code(cloud, rust_code)
            accepts_machine(cloud, rust_machine)
            require(request(legacy_session, cloud, "/session")[0] == 200, "Cloud was never switched")
        with java_role(home_port, "HOME", home):
            require(request(legacy_session, home, "/session")[0] == 200, "restored Java Home uses its legacy Redis session")
            document(redeem(home, legacy_code), 200, "restored Java Home can redeem its original code")
            must_sign_in(rust_session, home)
            rejects_code(home, rust_code)
            accepts_machine(home, rust_machine)
    require(bool(admin("KEYS", "auth:*")) and bool(admin("KEYS", "auth-rust:*")), "both state namespaces remain intact after rollback")
    require(admin("ACL", "LOG") == [], "neither implementation attempted an unauthorized Redis operation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("java_jar", type=Path)
    parser.add_argument("rust_binary", type=Path)
    parser.add_argument("--redis-image", default="redis:7.4.2", help="preloaded Redis image (no pull)")
    args = parser.parse_args()
    try:
        with disposable_redis(args.redis_image) as port, tempfile.TemporaryDirectory(prefix="auth-mixed-fixture-") as root:
            rehearse(args.java_jar, args.rust_binary, Path(root), port)
    except (ContractError, RedisError, OSError, subprocess.SubprocessError) as exc:
        parser.exit(1, f"One-edge rollback rehearsal failed: {exc if isinstance(exc, ContractError) else type(exc).__name__}\n")
    print("One-edge rollback passed: Cloud retained Java; Home switched Java → Rust → Java with Redis state and JWT checks")
