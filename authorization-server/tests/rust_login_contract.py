"""Browser login contract with a loopback OIDC provider fixture.

Run: python3 tests/rust_login_contract.py <rust-preview-binary>
"""

import argparse
import base64
import hashlib
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
from threading import Thread
import time
from urllib.parse import parse_qs, urlencode, urlsplit
from urllib.request import HTTPCookieProcessor, ProxyHandler, build_opener

from http_contract import (
    CALLBACK as APP_CALLBACK, ContractError, EMAIL, SCOPES, SUBJECT, NoRedirect,
    audiences, check_contract, document, jwt_segment, local_port, redirect, request, require, running_fixture,
)

GOOGLE_START = "/oauth2/authorization/google"
CALLBACK = "/login/oauth2/code/google"
CLIENT_PROFILES = {
    "home-assistant": ("https://home.example.test/auth/oidc/callback", ("client_secret_post",)),
    "homepage": ("https://homepage.example.test/api/auth/callback/homepage-oidc", ("client_secret_basic", "client_secret_post")),
}


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def generate_key(path):
    subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", path],
                   check=True, capture_output=True, timeout=15)


class FixtureProvider(HTTPServer):
    def __init__(self, key, client_id, client_secret, callback):
        super().__init__(("127.0.0.1", 0), ProviderHandler)
        self.origin = f"http://127.0.0.1:{self.server_port}"
        self.key = key
        self.client_id = client_id
        self.client_secret = client_secret
        self.callback = callback
        self.online = False
        self.codes = {}
        modulus = subprocess.run(["openssl", "rsa", "-in", key, "-modulus", "-noout"], check=True,
                                 capture_output=True, timeout=5).stdout.strip().split(b"=", 1)[1]
        self.jwk = {"kty": "RSA", "kid": "stub-google-key", "alg": "RS256", "use": "sig",
                    "n": b64url(bytes.fromhex(modulus.decode())), "e": "AQAB"}

    def mint_code(self, params, claim_overrides):
        now = int(time.time())
        claims = {"iss": self.origin, "aud": self.client_id, "sub": "upstream-not-canonical",
                  "iat": now, "exp": now + 120, "email": EMAIL, "email_verified": True,
                  "nonce": params["nonce"][0], **claim_overrides}
        header = {"alg": "RS256", "kid": self.jwk["kid"], "typ": "JWT"}
        data = ".".join(b64url(json.dumps(part).encode()) for part in (header, claims))
        signature = subprocess.run(["openssl", "dgst", "-sha256", "-sign", self.key], input=data.encode(),
                                   check=True, capture_output=True, timeout=5).stdout
        code = secrets.token_urlsafe(16)
        self.codes[code] = (params["code_challenge"][0], f"{data}.{b64url(signature)}")
        return code


class ProviderHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body):
        output = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(output)))
        self.end_headers()
        self.wfile.write(output)

    def do_GET(self):
        provider = self.server
        if self.path == "/.well-known/openid-configuration" and provider.online:
            self.reply(200, {"issuer": provider.origin, "authorization_endpoint": provider.origin + "/authorize",
                             "token_endpoint": provider.origin + "/token", "jwks_uri": provider.origin + "/jwks",
                             "response_types_supported": ["code"], "subject_types_supported": ["public"],
                             "id_token_signing_alg_values_supported": ["RS256"]})
        elif self.path == "/jwks" and provider.online:
            self.reply(200, {"keys": [provider.jwk]})
        else:
            self.reply(503, {})

    def do_POST(self):
        provider = self.server
        if self.path != "/token" or not provider.online:
            self.reply(503, {})
            return
        form = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
        code = form.get("code", [""])[0]
        record = provider.codes.pop(code, None)
        verifier = form.get("code_verifier", [""])[0]
        if (record is None or form.get("grant_type") != ["authorization_code"]
                or form.get("client_id") != [provider.client_id] or form.get("client_secret") != [provider.client_secret]
                or form.get("redirect_uri") != [provider.callback]
                or b64url(hashlib.sha256(verifier.encode()).digest()) != record[0]):
            self.reply(400, {"error": "invalid_grant"})
            return
        self.reply(200, {"access_token": "fixture-access-token", "token_type": "Bearer", "id_token": record[1]})


def browser():
    return build_opener(NoRedirect(), ProxyHandler({}), HTTPCookieProcessor(CookieJar()))


def csrf(client, base):
    response = request(client, base, "/login/csrf")
    require(response[1].get("Cache-Control") == "no-store", "CSRF response is not cacheable")
    payload = document(response, 200, "CSRF token")
    return {payload["parameterName"]: payload["token"]}, response[1].get("Set-Cookie", "").split(";", 1)[0]


def check_password_offline(base, password):
    client = browser()
    redirect(request(client, base, "/"), base, "/login", "anonymous root")
    require(request(client, base, "/login")[0] == 200, "static login page")
    require(request(client, base, "/login.js")[0] == 200, "static login script")
    require(request(client, base, "/google-mark.svg")[0] == 200, "local Google icon")
    require(document(request(client, base, "/login/config"), 200, "login config")["passwordEnabled"], "password enabled")
    require(request(client, base, GOOGLE_START)[0] == 503, "upstream failure exposed only on Google path")
    credentials = {"username": EMAIL, "password": password}
    fields, anonymous = csrf(client, base)
    require(request(client, base, "/login", form=credentials)[0] == 403, "login requires CSRF")
    redirect(request(client, base, "/login", form={**credentials, **fields}), base, "/", "offline password login")
    redirect(request(client, base, "/"), base, "/session", "authenticated root")
    require(request(client, base, "/session")[0] == 200, "static authenticated session page")
    bare = build_opener(NoRedirect(), ProxyHandler({}))
    redirect(request(bare, base, "/session", headers={"Cookie": anonymous}), base, "/login", "old session was revoked")
    require(request(client, base, "/logout", form=fields)[0] == 403, "old CSRF cannot end new session")
    fresh, _ = csrf(client, base)
    redirect(request(client, base, "/logout", form=fresh), base, "/login?logout", "logout")
    redirect(request(client, base, "/session"), base, "/login", "session unavailable after logout")


def check_google(base, provider):
    for overrides, expected in [({}, 302), ({"email_verified": False}, 403),
                                ({"email": "not-in-catalog@example.test"}, 403), ({"nonce": "wrong-nonce"}, 403)]:
        client = browser()
        response = request(client, base, GOOGLE_START)
        require(response[0] == 302, "Google activation redirects to provider")
        target = urlsplit(response[1]["Location"])
        require(target._replace(query="").geturl() == provider.origin + "/authorize", "trusted provider destination")
        params = parse_qs(target.query)
        require(params["redirect_uri"] == [base + CALLBACK] and params["code_challenge_method"] == ["S256"],
                "Google request uses the canonical callback and PKCE")
        code = provider.mint_code(params, overrides)
        wrong = CALLBACK + "?" + urlencode({"code": code, "state": "wrong"})
        require(request(client, base, wrong)[0] == 403, "Google callback rejects wrong state")
        callback = CALLBACK + "?" + urlencode({"code": code, "state": params["state"][0]})
        require(request(browser(), base, callback)[0] == 403, "another browser cannot use the callback")
        response = request(client, base, callback)
        require(response[0] == expected, "Google verifies nonce and only allows verified catalog emails")
        require(request(client, base, callback)[0] == 403, "Google callback cannot be replayed")
        if expected == 302:
            redirect(request(client, base, "/"), base, "/session", "Google establishes an authenticated session")


def check_resume_and_step_up(base, password, provider):
    client = browser()
    verifier = secrets.token_urlsafe(32)
    params = {"client_id": "fixture-app", "redirect_uri": APP_CALLBACK, "response_type": "code", "scope": "openid",
              "code_challenge": b64url(hashlib.sha256(verifier.encode()).digest()), "code_challenge_method": "S256",
              "state": "app-state", "nonce": "app-nonce"}
    authorize = "/oauth2/authorize?" + urlencode(params)
    redirect(request(client, base, authorize), base, "/login", "anonymous authorization starts login")
    fields, _ = csrf(client, base)
    login = request(client, base, "/login", form={"username": EMAIL, "password": password, **fields})
    redirect(login, base, authorize, "login resumes the exact authorization request")
    result = request(client, base, authorize)
    require(result[0] == 302 and "code" in parse_qs(urlsplit(result[1]["Location"]).query), "resumed authorization succeeds")

    bad_scope = "/oauth2/authorize?" + urlencode({**params, "scope": "openid offline_access"})
    result = request(client, base, bad_scope)
    require(result[0] == 302 and parse_qs(urlsplit(result[1]["Location"]).query).get("error") == ["invalid_scope"],
            "interactive clients cannot request offline_access")
    denied = "/oauth2/authorize?" + urlencode({**params, "client_id": "fixture-denied"})
    result = request(client, base, denied)
    require(result[0] == 302 and parse_qs(urlsplit(result[1]["Location"]).query).get("error") == ["access_denied"],
            "client group restrictions deny an otherwise valid session")

    restricted = {**params, "client_id": "fixture-google-only"}
    path = "/oauth2/authorize?" + urlencode(restricted)
    silent = "/oauth2/authorize?" + urlencode({**restricted, "prompt": "none"})
    require(request(client, base, silent)[0] == 401, "silent request cannot step up or receive a code")
    redirect(request(client, base, path), base, GOOGLE_START, "client requires a fresh Google login")
    start = request(client, base, GOOGLE_START)
    require(start[0] == 302, "Google step-up starts")
    upstream = parse_qs(urlsplit(start[1]["Location"]).query)
    code = provider.mint_code(upstream, {})
    completed = request(client, base, CALLBACK + "?" + urlencode({"state": upstream["state"][0], "code": code}))
    redirect(completed, base, path, "Google step-up resumes the bound authorization request")
    result = request(client, base, path)
    require(result[0] == 302 and "code" in parse_qs(urlsplit(result[1]["Location"]).query), "Google session meets client policy")


def check_client_profiles(base, password, app_secret):
    """Exercise the application registrations; no application process runs here."""
    client = browser()
    fields, _ = csrf(client, base)
    redirect(request(client, base, "/login", form={"username": EMAIL, "password": password, **fields}),
             base, "/", "application fixtures share an SSO session")
    for name, (callback, methods) in CLIENT_PROFILES.items():
        for method in methods:
            verifier = secrets.token_urlsafe(32)
            params = {"client_id": name, "redirect_uri": callback, "response_type": "code", "scope": "openid profile email",
                      "code_challenge": b64url(hashlib.sha256(verifier.encode()).digest()), "code_challenge_method": "S256"}
            response = request(client, base, "/oauth2/authorize?" + urlencode(params))
            require(response[0] == 302, "registered application can use SSO")
            location = urlsplit(response[1]["Location"])
            code = parse_qs(location.query).get("code", [""])[0]
            require(location._replace(query="").geturl() == callback and bool(code), "registered callback receives a code")
            form = {"grant_type": "authorization_code", "redirect_uri": callback, "code": code, "code_verifier": verifier}
            headers = {}
            if method == "client_secret_basic":
                headers["Authorization"] = "Basic " + base64.b64encode(f"{name}:{app_secret}".encode()).decode()
            else:
                form.update(client_id=name, client_secret=app_secret)
            tokens = document(request(client, base, "/oauth2/token", form=form, headers=headers), 200, "application code exchange")
            claims = jwt_segment(tokens["id_token"], 1)
            require(claims["iss"] == base and claims["sub"] == SUBJECT and audiences(claims) == {name},
                    "application sees the stable identity and expected audience")
            profile = document(request(client, base, "/userinfo", headers={"Authorization": "Bearer " + tokens["access_token"]}),
                               200, "application UserInfo")
            require(profile["sub"] == SUBJECT and profile["email_verified"] and profile["email"] == EMAIL,
                    "application can map the canonical user and verified email")


def run(binary):
    with tempfile.TemporaryDirectory(prefix="auth-login-fixture-") as tmp:
        path = Path(tmp)
        key, google_key = path / "issuer.pem", path / "google.pem"
        generate_key(key)
        generate_key(google_key)
        catalog = path / "clients.yaml"
        app = {"id": "fixture-app", "secret": "${FIXTURE_APP_SECRET}", "redirect-uris": [APP_CALLBACK],
               "scopes": sorted(SCOPES), "grant-types": ["authorization_code"], "audience": "fixture-resource",
               "authentication-methods": ["client_secret_post"], "require-proof-key": True}
        application_clients = {name: {**app, "id": name, "redirect-uris": [callback], "audience": name,
                                      "authentication-methods": list(methods)}
                               for name, (callback, methods) in CLIENT_PROFILES.items()}
        catalog.write_text(json.dumps({"identity": {"groups": ["admin", "guest"], "users": {"administrator": {
            "email": EMAIL, "canonical-subject": SUBJECT, "authentication-methods": ["google", "password"], "groups": ["admin"]
        }}, "clients": {"app": app, "step-up": {**app, "id": "fixture-google-only", "required-authentication-method": "google"},
                        "denied": {**app, "id": "fixture-denied", "allowed-groups": ["guest"]}, **application_clients}}}))
        password, google_secret, app_secret, machine_secret = (secrets.token_urlsafe(20) for _ in range(4))
        password_hash = subprocess.run(["htpasswd", "-niBC", "4", EMAIL], input=password + "\n", text=True,
                                       check=True, capture_output=True, timeout=10).stdout.strip().split(":", 1)[1]
        port = local_port()
        base = f"http://127.0.0.1:{port}"
        env = {k: os.environ[k] for k in ("PATH", "LANG") if k in os.environ}
        env.update(AUTH_ISSUER=base, AUTH_CLIENT_CATALOG=str(catalog), AUTH_SIGNING_KEY_LOCATION=str(key),
                   AUTH_LOCAL_LOGIN_ENABLED="true", AUTH_LOCAL_LOGIN_PASSWORD_HASH=password_hash,
                   GOOGLE_CLIENT_ID="fixture-google", GOOGLE_CLIENT_SECRET=google_secret,
                   GRAFANA_OIDC_CLIENT_SECRET=secrets.token_urlsafe(20), GRAFANA_API_CLIENT_SECRET=machine_secret,
                   FIXTURE_APP_SECRET=app_secret)
        with FixtureProvider(google_key, env["GOOGLE_CLIENT_ID"], google_secret, base + CALLBACK) as provider:
            thread = Thread(target=provider.serve_forever, daemon=True)
            thread.start()
            try:
                with running_fixture([str(binary.resolve()), "--serve-interactive-preview", str(port),
                                      "--google-fixture-port", str(provider.server_port)], path, env, browser(),
                                     base, "/oauth2/jwks", "Rust"):
                    check_password_offline(base, password)
                    provider.online = True
                    check_google(base, provider)
                    check_resume_and_step_up(base, password, provider)
                    check_contract(base, password, app_secret, machine_secret)
                    check_client_profiles(base, password, app_secret)
                    refresh = request(browser(), base, "/oauth2/token", form={"grant_type": "refresh_token",
                                      "client_id": "fixture-app", "client_secret": app_secret, "refresh_token": "fixture"})
                    require(document(refresh, 400, "unsupported refresh grant")["error"] == "unsupported_grant_type",
                            "Rust does not accept the refresh grant")
            finally:
                provider.shutdown()
                thread.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    args = parser.parse_args()
    try:
        run(args.binary)
    except ContractError as exc:
        parser.exit(1, f"Rust browser contract failed: {exc}\n")
    print("Rust browser contract passed: password and Google, SSO, PKCE, UserInfo and application client profiles")
