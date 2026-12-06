"""Black-box authorization server contract, with a local Java fixture launcher.

Run after packaging Java: python3 tests/http_contract.py target/<boot-jar>
Pass --rust <binary> to verify machine credentials and cross-issuer signatures
using the same temporary RSA key.
"""

import argparse
import base64
from contextlib import contextmanager
import hashlib
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlencode, urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPCookieProcessor, ProxyHandler, Request, build_opener


EMAIL = "admin@example.test"
SUBJECT = "user:admin"
CALLBACK = "https://app.example.test/callback"
SCOPES = {"openid", "profile", "email"}
FORWARD_AUTH = "/internal/traefik/forward-auth"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class ContractError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise ContractError(message)


def request(client, base, path, *, form=None, headers=None):
    data = urlencode(form).encode() if form is not None else None
    req = Request(base + path, data=data, headers=headers or {})
    try:
        response = client.open(req, timeout=5)
    except HTTPError as error:
        response = error
    with response:
        return response.code, response.headers, response.read()


def document(response, expected, case):
    require(response[0] == expected, f"{case}: expected status {expected}, got {response[0]}")
    try:
        return json.loads(response[2])
    except (ValueError, UnicodeError):
        raise ContractError(f"{case}: invalid JSON response") from None


def redirect(response, base, path, case):
    require(response[0] == 302, f"{case}: expected redirect, got {response[0]}")
    require(urljoin(base, response[1].get("Location", "")) == base + path, f"{case}: wrong destination")


def b64url_decode(value):
    return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))


def jwt_segment(token, index):
    return json.loads(b64url_decode(token.split(".")[index]))


def audiences(claims):
    value = claims["aud"]
    return {value} if isinstance(value, str) else set(value)


def check_contract(base, password, app_secret, machine_secret):
    # Never follow the fixture's application redirect or use an ambient HTTP proxy.
    client = build_opener(NoRedirect(), ProxyHandler({}), HTTPCookieProcessor(CookieJar()))

    def http(path, **kwargs):
        return request(client, base, path, **kwargs)

    metadata = document(http("/.well-known/openid-configuration"), 200, "OIDC discovery")
    require(metadata["issuer"] == base, "discovery: issuer")
    for name, path in {
        "authorization_endpoint": "/oauth2/authorize",
        "token_endpoint": "/oauth2/token",
        "userinfo_endpoint": "/userinfo",
        "jwks_uri": "/oauth2/jwks",
    }.items():
        require(metadata[name] == base + path, f"discovery: {name}")
    require(set(metadata["grant_types_supported"]) == {"authorization_code", "client_credentials"},
            "discovery: advertised grants")
    keys = document(http("/oauth2/jwks"), 200, "JWKS")["keys"]
    require(len(keys) == 1, "JWKS: expected one signing key")
    key = keys[0]
    require(key["kid"] == "calcifer-auth" and key["kty"] == "RSA" and key.get("n") and key.get("e"),
            "JWKS: RSA key identity")
    require(not set(key).intersection({"d", "p", "q", "dp", "dq", "qi", "oth"}), "JWKS: public material only")

    redirect(http("/"), base, "/login", "anonymous root")
    login_config = document(http("/login/config"), 200, "login config")
    require(login_config["passwordEnabled"] is True, "local login enabled")
    credentials = {"username": EMAIL, "password": password}
    require(http("/login", form=credentials)[0] == 403, "password login requires CSRF")

    def with_csrf(fields):
        csrf = document(http("/login/csrf"), 200, "login CSRF")
        return {**fields, csrf["parameterName"]: csrf["token"]}

    redirect(http("/login", form=with_csrf(credentials)), base, "/", "password login")
    redirect(http("/"), base, "/session", "authenticated root")
    require(http("/session")[0] == 200, "authenticated session page")

    verifier = secrets.token_urlsafe(32)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    params = {
        "response_type": "code", "client_id": "fixture-app", "redirect_uri": CALLBACK,
        "scope": "openid profile email", "code_challenge": challenge, "code_challenge_method": "S256",
        "state": "contract-state", "nonce": "contract-nonce",
    }

    def authorize(fields):
        return http("/oauth2/authorize?" + urlencode(fields), headers={"Accept": "text/html"})

    invalid_redirect = authorize({**params, "redirect_uri": "https://unregistered.example.test/callback"})
    require(invalid_redirect[0] == 400, "authorization rejects an unregistered redirect URI")
    missing_pkce = authorize({key: value for key, value in params.items() if not key.startswith("code_challenge")})
    require(missing_pkce[0] == 302 and "error" in parse_qs(urlsplit(missing_pkce[1]["Location"]).query),
            "authorization rejects missing required PKCE")

    def authorize_code():
        authorized = authorize(params)
        require(authorized[0] == 302, "authorization: expected redirect from existing SSO")
        location = urlsplit(authorized[1].get("Location", ""))
        require(location._replace(query="").geturl() == CALLBACK, "SSO: redirect to registered callback")
        query = parse_qs(location.query)
        require(query.get("state") == [params["state"]] and "code" in query, "authorization: code and state")
        return query["code"][0]

    def exchange(code, code_verifier):
        return http("/oauth2/token", form={
            "grant_type": "authorization_code", "client_id": "fixture-app", "client_secret": app_secret,
            "redirect_uri": CALLBACK, "code": code, "code_verifier": code_verifier,
        })

    code = authorize_code()
    tokens = document(exchange(code, verifier), 200, "authorization code exchange")
    require("refresh_token" not in tokens and set(tokens["scope"].split()) == SCOPES, "interactive token response")
    access = jwt_segment(tokens["access_token"], 1)
    identity = jwt_segment(tokens["id_token"], 1)
    for claims in (access, identity):
        require(claims["iss"] == base and claims["sub"] == SUBJECT, "JWT: canonical issuer and subject")
        require(claims["roles"] == ["admin"] and claims["email"] == EMAIL and claims["email_verified"] is True,
                "JWT: scoped identity claims")
    require(audiences(access) == {"fixture-resource"} and audiences(identity) == {"fixture-app"}, "JWT: token audiences")
    require(identity["nonce"] == params["nonce"], "ID token nonce")
    userinfo = document(http("/userinfo", headers={"Authorization": "Bearer " + tokens["access_token"]}), 200, "UserInfo")
    require(userinfo["sub"] == SUBJECT and userinfo["email"] == EMAIL and userinfo["email_verified"] is True,
            "UserInfo: canonical identity")
    require(userinfo["groups"] == ["admin"] and userinfo["roles"] == ["admin"], "UserInfo: catalog groups and roles")
    require(document(exchange(code, verifier), 400, "single-use code")["error"] == "invalid_grant", "code reuse denied")
    require(document(exchange(authorize_code(), secrets.token_urlsafe(32)), 400, "wrong PKCE")["error"] == "invalid_grant",
            "wrong PKCE verifier denied")

    basic = base64.b64encode(f"grafana-api:{machine_secret}".encode()).decode()

    def machine(scope):
        return http("/oauth2/token", form={"grant_type": "client_credentials", "scope": scope},
                    headers={"Authorization": "Basic " + basic})

    denied = document(machine("openid"), 400, "machine scope denial")
    require(denied["error"] == "invalid_scope", "unregistered machine scope denied")
    token = document(machine("grafana.api"), 200, "machine token")["access_token"]
    require(jwt_segment(token, 0)["kid"] == key["kid"], "machine token uses published key")
    claims = jwt_segment(token, 1)
    require(claims["iss"] == base and claims["sub"] == "grafana-api" and audiences(claims) == {"grafana"},
            "machine JWT: issuer, subject, audience")
    require(claims["roles"] == ["service"], "machine JWT: service role")
    browser = http(FORWARD_AUTH)
    require(browser[0] == 204 and "X-WEBAUTH-USER" not in browser[1], "ForwardAuth browser handoff")
    forwarded = http(FORWARD_AUTH, headers={"Authorization": "Bearer " + token})
    require(forwarded[0] == 204 and forwarded[1].get("X-WEBAUTH-USER") == "service:grafana-api"
            and forwarded[1].get("X-WEBAUTH-ROLE") == "Admin", "ForwardAuth machine headers")
    require(http(FORWARD_AUTH, headers={"Authorization": "Bearer " + tokens["access_token"]})[0] == 403,
            "ForwardAuth rejects an interactive token outside the machine audience")

    require(http("/logout", form=with_csrf({}))[0] == 302, "CSRF-protected logout")
    redirect(http("/"), base, "/login", "anonymous root after logout")


def local_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@contextmanager
def running_fixture(args, path, env, client, base, ready_path, name, *, diagnostics=subprocess.DEVNULL):
    with subprocess.Popen(args, cwd=path, env=env, stdout=subprocess.DEVNULL, stderr=diagnostics) as service:
        try:
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline:
                require(service.poll() is None, f"{name} fixture exited before becoming ready")
                try:
                    if request(client, base, ready_path)[0] == 200:
                        break
                except URLError:
                    pass
                time.sleep(0.2)
            else:
                raise ContractError(f"{name} fixture did not become ready")
            yield
        finally:
            if service.poll() is None:
                service.terminate()
                try:
                    service.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    service.kill()


def verify_peer_signature(token, jwk, path):
    def der(tag, value):
        length = len(value)
        if length < 128:
            return bytes([tag, length]) + value
        full_length = length.to_bytes((length.bit_length() + 7) // 8, "big")
        return bytes([tag, 128 + len(full_length)]) + full_length + value

    def positive_integer(value):
        return der(2, b"\0" + value if value[0] >= 128 else value)

    # Construct a PKCS#1 RSA public key from the peer's JWK, not from the private fixture.
    public = der(0x30, positive_integer(b64url_decode(jwk["n"])) + positive_integer(b64url_decode(jwk["e"])))
    public_file = path / "peer-rsa-public.pem"
    public_file.write_bytes(b"-----BEGIN RSA PUBLIC KEY-----\n" + base64.encodebytes(public)
                            + b"-----END RSA PUBLIC KEY-----\n")
    header, payload, signature = token.split(".")
    signature_file = path / "machine-signature.bin"
    signature_file.write_bytes(b64url_decode(signature))
    verify = subprocess.run(["openssl", "dgst", "-sha256", "-verify", public_file, "-signature", signature_file],
                            input=f"{header}.{payload}".encode(), capture_output=True, timeout=5)
    require(verify.returncode == 0, "machine JWT verifies with peer's public JWK")


def check_machine_interop(rust, java, path, env, key, identity, machine_secret, client, password, app_secret):
    # The same issuer URL and PEM are deliberately shared across the two local listeners.
    catalog = path / "clients.yaml"
    app = {**identity["clients"]["fixture-app"], "secret": "${FIXTURE_APP_SECRET}"}
    catalog.write_text(json.dumps({"identity": {"groups": identity["groups"], "users": identity["users"],
                                                "clients": {"fixture-app": app}}}))
    port = local_port()
    preview = f"http://127.0.0.1:{port}"
    rust_env = {name: value for name, value in env.items() if name != "SPRING_APPLICATION_JSON"}
    rust_env.update(AUTH_ISSUER=java, AUTH_CLIENT_CATALOG=str(catalog), AUTH_SIGNING_KEY_LOCATION=str(key),
                    AUTH_LOCAL_LOGIN_ENABLED="true", AUTH_LOCAL_LOGIN_USERNAME=EMAIL,
                    AUTH_LOCAL_LOGIN_PASSWORD_HASH=identity["local-login"]["password-hash"], FIXTURE_APP_SECRET=app_secret)
    basic = {"Authorization": "Basic " + base64.b64encode(f"grafana-api:{machine_secret}".encode()).decode()}
    token_request = {"grant_type": "client_credentials", "scope": "grafana.api"}

    verifier = secrets.token_urlsafe(32)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
    authorize = "/oauth2/authorize?" + urlencode({"client_id": "fixture-app", "redirect_uri": CALLBACK,
        "response_type": "code", "scope": "openid", "code_challenge_method": "S256", "code_challenge": challenge})

    def launch_session(peer):
        session = build_opener(NoRedirect(), ProxyHandler({}), HTTPCookieProcessor(CookieJar()))
        csrf = document(request(session, peer, "/login/csrf"), 200, "mixed-version CSRF")
        login = request(session, peer, "/login", form={"username": EMAIL, "password": password,
                                                       csrf["parameterName"]: csrf["token"]})
        redirect(login, peer, "/", "mixed-version password login")
        require(request(session, peer, "/session")[0] == 200, "mixed-version own session is active")
        issued = request(session, peer, authorize)
        require(issued[0] == 302, "mixed-version fixture authorizes correctly")
        code = parse_qs(urlsplit(issued[1]["Location"]).query).get("code", [""])[0]
        require(bool(code), "mixed-version fixture issued a code")
        return session, code

    def redeem(peer, code):
        return request(client, peer, "/oauth2/token", form={"grant_type": "authorization_code", "client_id": "fixture-app",
            "client_secret": app_secret, "redirect_uri": CALLBACK, "code": code, "code_verifier": verifier})

    old_session, old_code = launch_session(java)
    with running_fixture([str(rust.resolve()), "--serve-interactive-preview", str(port)], path, rust_env,
                         client, preview, "/oauth2/jwks", "Rust"):
        metadata = document(request(client, preview, "/.well-known/openid-configuration"), 200, "Rust discovery")
        require(metadata["issuer"] == java and metadata["jwks_uri"] == java + "/oauth2/jwks", "Rust canonical metadata")
        require("client_credentials" in metadata["grant_types_supported"], "Rust discovery machine grant")
        java_key = document(request(client, java, "/oauth2/jwks"), 200, "Java public JWKS")["keys"][0]
        rust_key = document(request(client, preview, "/oauth2/jwks"), 200, "Rust public JWKS")["keys"][0]
        require(all(java_key[name] == rust_key[name] for name in ("kid", "n", "e")), "matching issuer keys")
        require(not set(rust_key).intersection({"d", "p", "q", "dp", "dq", "qi", "oth"}), "Rust JWKS is public-only")

        java_token = document(request(client, java, "/oauth2/token", form=token_request, headers=basic),
                              200, "Java machine token")["access_token"]
        response = request(client, preview, "/oauth2/token", form=token_request, headers=basic)
        rust_reply = document(response, 200, "Rust machine token")
        require(response[1].get("Cache-Control") == "no-store" and "refresh_token" not in rust_reply,
                "Rust machine token response prevents caching and refresh")
        rust_token = rust_reply["access_token"]
        verify_peer_signature(java_token, rust_key, path)
        verify_peer_signature(rust_token, java_key, path)
        for token in (java_token, rust_token):
            claims = jwt_segment(token, 1)
            require(claims["iss"] == java and claims["sub"] == "grafana-api"
                    and audiences(claims) == {"grafana"} and claims["roles"] == ["service"], "machine claims remain equivalent")
        for peer, token in ((java, rust_token), (preview, java_token)):
            forwarded = request(client, peer, FORWARD_AUTH, headers={"Authorization": "Bearer " + token})
            require(forwarded[0] == 204 and forwarded[1].get("X-WEBAUTH-USER") == "service:grafana-api",
                    "peer ForwardAuth accepts the machine JWT")
        denied = request(client, preview, "/oauth2/token", form={**token_request, "scope": "openid"}, headers=basic)
        require(document(denied, 400, "Rust machine scope denial")["error"] == "invalid_scope", "Rust rejects unauthorized scope")
        denied = request(client, preview, "/oauth2/token", form=token_request, headers={"Authorization": "Basic invalid"})
        require(document(denied, 401, "Rust invalid credentials")["error"] == "invalid_client", "Rust rejects invalid credentials")
        redirect(request(old_session, preview, "/session"), preview, "/login", "Rust does not restore a Java cookie")
        require(document(redeem(preview, old_code), 400, "Java grant sent to Rust")["error"] == "invalid_grant",
                "Rust does not consume a Java grant")
        candidate_session, candidate_code = launch_session(preview)
        foreign_session = request(candidate_session, java, "/session", headers={"Accept": "text/html"})
        if foreign_session[0] != 401:
            redirect(foreign_session, java, "/login", "Java does not restore a Rust cookie")
        require(document(redeem(java, candidate_code), 400, "Rust grant sent to Java")["error"] == "invalid_grant",
                "Java does not consume a Rust grant")
        document(redeem(preview, candidate_code), 200, "Rust grant survives going to the wrong edge")
    # Simulate reverting only the changed edge. Legacy state stays with the Java implementation.
    require(request(old_session, java, "/session")[0] == 200, "Java session survives rollback from mixed versions")
    document(redeem(java, old_code), 200, "Java grant survives rollback from mixed versions")


def java_fixture(jar, rust=None):
    with tempfile.TemporaryDirectory(prefix="auth-http-contract-") as temp:
        key = Path(temp) / "rsa.pem"
        subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", key],
                       check=True, capture_output=True, timeout=15)
        password, app_secret, machine_secret, browser_secret = (secrets.token_urlsafe(24) for _ in range(4))
        password_hash = subprocess.run(["htpasswd", "-niBC", "4", EMAIL], input=password + "\n", text=True,
                                       check=True, capture_output=True, timeout=10).stdout.strip().split(":", 1)[1]
        port = local_port()
        base = f"http://127.0.0.1:{port}"
        config = {
            "server": {"address": "127.0.0.1", "port": port},
            "identity": {
                "issuer": base, "signing-key-location": key.as_uri(),
                "groups": ["admin"], "users": {"admin": {
                    "email": EMAIL, "canonical-subject": SUBJECT, "groups": ["admin"],
                    "authentication-methods": ["google", "password"],
                }},
                "clients": {"fixture-app": {
                    "id": "fixture-app", "secret": app_secret, "redirect-uris": [CALLBACK], "scopes": sorted(SCOPES),
                    "authentication-methods": ["client_secret_post"], "grant-types": ["authorization_code"],
                    "require-proof-key": True, "audience": "fixture-resource",
                }},
                "local-login": {"username": EMAIL, "password-hash": password_hash, "enabled": True},
            },
        }
        # Do not inherit integration settings, real credentials or debug options.
        env = {key: os.environ[key] for key in ("PATH", "LANG") if key in os.environ}
        env.update(SPRING_APPLICATION_JSON=json.dumps(config), AUTH_STATE_ENABLED="false",
                   GOOGLE_CLIENT_ID="fixture-google", GOOGLE_CLIENT_SECRET=secrets.token_urlsafe(24),
                   GRAFANA_OIDC_CLIENT_SECRET=browser_secret, GRAFANA_API_CLIENT_SECRET=machine_secret,
                   MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE="readinessState",
                   MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED="false")
        require(not Path("/etc/calcifer/identity/clients.yaml").exists(), "run away from deployed client configuration")
        client = build_opener(NoRedirect(), ProxyHandler({}))
        with running_fixture(["java", "-jar", str(jar.resolve())], temp, env, client, base,
                             "/actuator/health/readiness", "Java"):
            check_contract(base, password, app_secret, machine_secret)
            if rust is not None:
                check_machine_interop(rust, base, Path(temp), env, key, config["identity"], machine_secret, client, password, app_secret)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path, help="path to the packaged Java authorization server")
    parser.add_argument("--rust", type=Path, help="run the Rust preview alongside Java, including a mixed-version rollback rehearsal")
    args = parser.parse_args()
    try:
        java_fixture(args.jar, args.rust)
    except ContractError as exc:
        parser.exit(1, f"HTTP contract failed: {exc}\n")
    print("Java HTTP contract passed: discovery, JWKS, login, OIDC tokens, UserInfo, ForwardAuth and logout")
    if args.rust is not None:
        print("Java/Rust interoperability passed: JWTs, ForwardAuth and mixed-version session/code rollback")
