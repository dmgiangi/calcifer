#!/usr/bin/env python3
"""Rehearse Hibi 6 -> 8 recovery with a cached Docker fixture and two local binaries.

Pass a schema-6 backend as --previous and a backend built offline with
--features android-test-fixture as --candidate. Requires Docker, OpenSSL and socat.
"""

import argparse
import contextlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import tempfile
import time
from http.client import HTTPConnection
from uuid import UUID

from hibi_shopping_catalog_integration import (
    DOCKER, ISSUER, POSTGRES, base64url, check, command, encode_json,
    fixture_auth, terminated, wait_for,
)

DB = "hibi_google_fixture"
ACCOUNT = "/api/v1/account"
GOOGLE = "/api/v1/auth/google"
REFRESH = "/api/v1/auth/session/refresh"
SUBJECT = "recovery-subject"
SHOPPING = ("accounts", "spaces", "space_memberships", "space_invitations",
            "shopping_carts", "shopping_items", "shopping_item_archive", "shopping_cart_positions")
AUTH = ("login_identities", "hibi_google_admissions", "hibi_sessions", "hibi_session_refreshes")


def loopback_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@contextlib.contextmanager
def fixture(tmp):
    tmp.mkdir(mode=0o700)
    sockdir = tmp / "pg"
    sockdir.mkdir()
    sockdir.chmod(0o777)
    ident = command([*DOCKER, "create", "--pull=never", "--network=none",
                     "--tmpfs", "/var/lib/postgresql/data",
                     "--mount", f"type=bind,src={sockdir},dst=/fixture-socket",
                     "--env", "POSTGRES_HOST_AUTH_METHOD=trust", "--env", f"POSTGRES_DB={DB}",
                     POSTGRES, "postgres", "-c", "listen_addresses=",
                     "-c", "unix_socket_directories=/var/run/postgresql,/fixture-socket"],
                    "Create disposable PostgreSQL").stdout.decode().strip()
    check(re.fullmatch(r"[0-9a-f]{64}", ident), "Invalid fixture container ID")
    try:
        command([*DOCKER, "start", ident], "Start disposable PostgreSQL")
        prefix = [*DOCKER, "exec", "-i", ident]
        options = ["-h", "/fixture-socket", "-U", "postgres", "-d", DB]
        wait_for(lambda: subprocess.run(
            [*prefix, "sh", "-c", 'test "$(cat /proc/1/comm)" = postgres && '
             f"pg_isready -q -h /fixture-socket -U postgres -d {DB} -t 1"],
            capture_output=True, timeout=4).returncode == 0, "Disposable PostgreSQL")

        def sql(query):
            return command([*prefix, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", *options],
                           "Fixture SQL", data=query.encode()).stdout

        def backup(data=None):
            operation = ["pg_dump", "-Fc"] if data is None else ["pg_restore", "--single-transaction"]
            return command([*prefix, *operation, *options], "Fixture backup/restore", data=data).stdout

        # Fixture auth requires TCP on loopback. Relay only to this container's Unix socket.
        port = loopback_port()
        with subprocess.Popen(["socat", f"TCP4-LISTEN:{port},bind=127.0.0.1,fork",
                               f"UNIX-CONNECT:{sockdir}/.s.PGSQL.5432"],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as relay:
            try:
                def ready():
                    check(relay.poll() is None, "Fixture relay exited")
                    with socket.socket() as connection:
                        return connection.connect_ex(("127.0.0.1", port)) == 0

                wait_for(ready, "Local PostgreSQL relay")
                yield f"postgresql://postgres@127.0.0.1:{port}/{DB}", sql, backup
            finally:
                relay.terminate()
    finally:
        command([*DOCKER, "rm", "--force", "--volumes", ident], "Remove disposable PostgreSQL")


@contextlib.contextmanager
def backend(binary, url, jwks, *, google=False, incompatible=False):
    port = loopback_port()
    env = {"PATH": os.defpath, "TOKIO_WORKER_THREADS": "2", "HIBI_BIND_ADDR": "127.0.0.1",
           "HIBI_PORT": str(port), "HIBI_DATABASE_URL": url, "HIBI_ISSUER": ISSUER,
           "HIBI_JWKS_FILE": str(jwks)}
    if google:
        env.update(HIBI_AUTH_MODE="google-fixture", HIBI_GOOGLE_FIXTURE_JWKS_FILE=str(jwks))
    if incompatible:
        result = command([binary], "Reject schema 8 with schema-6 executable", env=env, expected=1)
        check(b"could not migrate Hibi PostgreSQL schema" in result.stderr,
              "Predecessor did not reject the migration ledger")
        yield
        return

    def request(method, path, expected, bearer=None, body=None):
        headers = {} if bearer is None else {"Authorization": f"Bearer {bearer}"}
        if body is not None:
            headers["Content-Type"] = "application/json"
        conn = HTTPConnection("127.0.0.1", port, timeout=3)
        try:
            conn.request(method, path, None if body is None else encode_json(body), headers)
            reply = conn.getresponse()
            check(reply.status == expected, f"{method} fixture API: expected {expected}, got {reply.status}")
            data = reply.read()
            return json.loads(data) if data else None
        finally:
            conn.close()

    with subprocess.Popen([binary], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as server:
        try:
            def ready():
                check(server.poll() is None, "Fixture backend exited before readiness")
                try:
                    return request("GET", "/healthz", 204) is None
                except ConnectionRefusedError:
                    return False

            wait_for(ready, "Fixture backend")
            yield request
        finally:
            server.terminate()
            try:
                server.wait(timeout=5)
            except subprocess.TimeoutExpired:
                server.kill()


def rows(sql, *tables):
    return tuple(sql(f"SELECT to_jsonb(t)::text FROM {table} t ORDER BY 1;") for table in tables)


def ledger(sql, version):
    entries = tuple(map(json.loads, sql("SELECT to_jsonb(m) FROM _sqlx_migrations m ORDER BY version;").splitlines()))
    check([entry["version"] for entry in entries] == list(range(1, version + 1))
          and all(entry["success"] for entry in entries), f"Expected schema ledger 1 through {version}")
    return entries


def sign_in(request, key):
    nonce = request("POST", f"{GOOGLE}/challenge", 200)["nonce"]
    now = int(time.time())
    header = {"alg": "RS256", "kid": "fixture"}
    claims = {"iss": "https://accounts.google.com", "aud": "123456789-fixture-server.apps.googleusercontent.com",
              "azp": "123456789-fixture-android.apps.googleusercontent.com", "sub": SUBJECT,
              "nonce": nonce, "iat": now, "exp": now + 60}
    message = b".".join(base64url(encode_json(obj)) for obj in (header, claims))
    signature = command(["openssl", "dgst", "-sha256", "-sign", key],
                        "Sign synthetic assertion", data=message).stdout
    assertion = b".".join((message, base64url(signature))).decode()
    return request("POST", f"{GOOGLE}/session", 200, body={"id_token": assertion})


def rehearse(previous, candidate, tmp):
    jwks, legacy, _ = fixture_auth(tmp)
    key = tmp / "fixture-key.pem"
    with fixture(tmp / "source") as (url, sql, backup):
        with backend(previous, url, jwks) as api:
            account = str(UUID(api("POST", ACCOUNT, 200, legacy)["account_id"]))
            space = api("POST", "/api/v1/spaces", 201, legacy, {"name": "Fixture space"})["id"]
            carts = f"/api/v1/spaces/{space}/shopping/carts"
            first = api("POST", carts, 201, legacy, {"name": "First"})["id"]
            second = api("POST", carts, 201, legacy, {"name": "Second"})["id"]
            api("PUT", f"{carts}/{second}/position", 204, legacy, {"afterCartId": None})
            items = f"{carts}/{first}/items"
            for name in ("Kept item", "Archived item"):
                item = api("POST", items, 201, legacy, {"name": name, "note": "Fixture note"})["id"]
            api("DELETE", f"{items}/{item}", 204, legacy)
            shopping_api = api("GET", carts, 200, legacy)
            check([cart["id"] for cart in shopping_api["carts"]] == [second, first], "Fixture order was not set")
        sql(f"INSERT INTO space_memberships (space_id, account_id, joined_at, left_at) "
            f"VALUES ('{UUID(space)}', '{account}', now() - interval '2 days', now() - interval '1 day');"
            f"INSERT INTO space_invitations (space_id, created_by, code_digest, issued_at, expires_at) "
            f"VALUES ('{UUID(space)}', '{account}', decode(repeat('01', 32), 'hex'), now(), now() + interval '1 hour');")
        shopping = rows(sql, *SHOPPING)
        schema6 = ledger(sql, 6)
        before = backup()

        def check_api(api, bearer):
            check(api("POST", ACCOUNT, 200, bearer) == {"account_id": account}, "Durable account changed")
            check(api("GET", carts, 200, bearer) == shopping_api, "Protected Shopping response changed")

        with backend(candidate, url, jwks) as api:
            check_api(api, legacy)
        schema8 = ledger(sql, 8)
        check(schema8[:6] == schema6, "Upgrade rewrote schema-6 migration records")
        check(rows(sql, *SHOPPING) == shopping, "6 -> 8 changed earlier account or Shopping rows")
        print("PASS: schema 6 -> 8 preserved account, memberships, invitation, cart order, item and archive rows")

        # Model an already accepted link. The separate Rust linking contract exercises both proofs.
        sql(f"INSERT INTO hibi_google_admissions (subject, existing_account_id) VALUES ('{SUBJECT}', '{account}');"
            f"INSERT INTO login_identities (issuer, subject, account_id) VALUES "
            f"('https://accounts.google.com', '{SUBJECT}', '{account}');")
        with backend(candidate, url, jwks, google=True) as api:
            credentials = sign_in(api, key)
            check_api(api, credentials["access_token"])
        auth_state = rows(sql, *AUTH)
        after = backup()

    with fixture(tmp / "before") as (url, sql, backup):
        backup(before)
        with backend(previous, url, jwks) as api:
            check_api(api, legacy)
        check(ledger(sql, 6) == schema6 and rows(sql, *SHOPPING) == shopping,
              "Restored schema 6 or Shopping rows differ")
        print("PASS: pre-upgrade dump restored into empty PostgreSQL and served by schema-6 backend")

    with fixture(tmp / "after") as (url, sql, backup):
        backup(after)
        with backend(previous, url, jwks, incompatible=True):
            pass
        with backend(candidate, url, jwks) as api:
            check_api(api, legacy)
            api("POST", f"{GOOGLE}/link/challenge", 404, legacy)
        check(ledger(sql, 8) == schema8 and rows(sql, *SHOPPING) == shopping and rows(sql, *AUTH) == auth_state,
              "Schema-8 restore or compatible legacy restart changed persisted rows")
        print("PASS: schema-6 backend refused the upgraded restore; compatible legacy mode served unchanged data")
        with backend(candidate, url, jwks, google=True) as api:
            check_api(api, credentials["access_token"])
            renewed = api("POST", REFRESH, 200, body={"refresh_token": credentials["refresh_token"]})
            check(renewed["refresh_token"] != credentials["refresh_token"], "Restored refresh did not rotate")
            check_api(api, renewed["access_token"])
            check_api(api, sign_in(api, key)["access_token"])
        check(ledger(sql, 8) == schema8 and rows(sql, *SHOPPING) == shopping,
              "Restored session use changed the ledger or Shopping data")
        print("PASS: restored link signs in to the original account; restored session works and rotates refresh")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--previous", required=True, type=Path)
    parser.add_argument("--candidate", required=True, type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="hibi-auth-", dir="/tmp") as directory:
        tmp = Path(directory)
        # Keep the tested binaries stable across restarts, even during a parallel build.
        previous = shutil.copy2(args.previous, tmp / "schema-6")
        candidate = shutil.copy2(args.candidate, tmp / "schema-8")
        rehearse(previous, candidate, tmp)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminated)
    main()
