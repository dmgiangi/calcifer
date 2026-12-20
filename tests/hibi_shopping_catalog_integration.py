#!/usr/bin/env python3
"""Exercise the checked-in Hibi catalog against a disposable local backend."""

import base64
import contextlib
import datetime
import hashlib
from http.client import HTTPConnection, HTTPException
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from urllib.parse import urlencode
from uuid import UUID


ROOT = Path(__file__).resolve().parents[1]
BACKEND = ROOT / "app/hibi/backend"
MODULE = ROOT / "app/hibi/shopping-catalog"
DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
POSTGRES = "postgres:16.8@sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae"
ISSUER = "https://issuer.example.test"
CATALOG = "/api/v1/shopping/catalog"
MANIFEST = f"{CATALOG}/manifest?schemaVersion=1"
LOCALES = ("locales/en.json", "locales/it.json")
JSON_FILES = ("products.json", *LOCALES)
ICON = "icons/bread-loaf.svg"
UNKNOWN = ("unknown",) * 4
PRESENT = ("present",) * 4


def check(condition, message):
    if not condition:
        raise SystemExit(message)


def command(args, label, *, data=None, cwd=ROOT, env=None, expected=0, timeout=30):
    result = subprocess.run(args, input=data, capture_output=True, cwd=cwd, env=env, timeout=timeout)
    check(result.returncode == expected, f"{label}: unexpected exit status {result.returncode}")
    return result


def sha(data):
    return hashlib.sha256(data).hexdigest()


def encode_json(data):
    return json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def source_fingerprints():
    def git(*args):
        return command(["git", *args], "Read source identity").stdout

    scope = ["app/hibi/backend/src", "app/hibi/backend/migrations"]
    paths = set(git("ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", *scope).decode().split("\0")) - {""}
    paths.update(str((BACKEND / name).relative_to(ROOT)) for name in (
        "Cargo.toml", "Cargo.lock", "build.rs", "rust-toolchain.toml",
    ))
    paths.update(f"app/hibi/localization/{locale}.json" for locale in ("en", "it"))
    paths.add(str((BACKEND / "pack-shopping-catalog.py").relative_to(ROOT)))
    paths.update(str((MODULE / name).relative_to(ROOT)) for name in (*JSON_FILES, ICON, "validate.py", "revision.txt"))
    paths.update(str(path.relative_to(ROOT)) for path in (MODULE / "icons").glob("*.svg"))
    paths.update(str(path.relative_to(ROOT)) for path in (MODULE / "history").rglob("*") if path.is_file())
    head = git("rev-parse", "HEAD").decode().strip()
    changed = set(git("diff", "--name-only", "-z", head, "--", "app/hibi").decode().split("\0"))
    tracked = set(git("ls-files", "--cached", "-z", "--", "app/hibi").decode().split("\0"))
    inputs = {name: sha((ROOT / name).read_bytes()) for name in sorted(paths)}
    delta = {name: ("modified" if name in tracked else "untracked") for name in inputs
             if name in changed or name not in tracked}
    return head, inputs, delta, sha(Path(__file__).read_bytes())


def wait_for(ready, label):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if ready():
            return
        time.sleep(0.25)
    raise SystemExit(f"{label} did not become ready")


@contextlib.contextmanager
def postgres(tmp):
    # No Docker network or published port. The world-writable mount is inside the
    # harness's mode-0700 directory so the container's postgres UID can bind a socket.
    sock = tmp / "pg"
    sock.mkdir()
    sock.chmod(0o777)
    ident = command([*DOCKER, "create", "--pull=never", "--network=none",
                     "--tmpfs", "/var/lib/postgresql/data",
                     "--mount", f"type=bind,src={sock},dst=/fixture-socket",
                     "--env", "POSTGRES_HOST_AUTH_METHOD=trust", POSTGRES, "postgres",
                     "-c", "listen_addresses=", "-c", "unix_socket_directories=/var/run/postgresql,/fixture-socket"],
                    "Create network-disabled PostgreSQL from cached image").stdout.decode().strip()
    check(re.fullmatch(r"[0-9a-f]{64}", ident), "Docker did not return a container ID")
    try:
        command([*DOCKER, "start", ident], "Start disposable PostgreSQL")

        def ready():
            # Don't mistake the postgres image's temporary initialization server for the final one.
            return subprocess.run([*DOCKER, "exec", ident, "sh", "-c",
                                   'test "$(cat /proc/1/comm)" = postgres && '
                                   "pg_isready -q -h /fixture-socket -U postgres -d postgres -t 1"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=4).returncode == 0

        wait_for(ready, "Disposable PostgreSQL")

        def sql(query):
            return command([*DOCKER, "exec", "-i", ident, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                            "-h", "/fixture-socket", "-U", "postgres", "-d", "postgres"],
                           "Fixture SQL", data=query.encode()).stdout

        url = "postgresql://postgres@localhost/postgres?" + urlencode({"host": sock, "sslmode": "disable"})
        def snapshot(data=None):
            action = ["pg_dump", "-Fc"] if data is None else ["pg_restore", "--exit-on-error"]
            return command([*DOCKER, "exec", "-i", ident, *action, "-h", "/fixture-socket", "-U", "postgres", "-d", "postgres"],
                           "Dump or restore disposable PostgreSQL", data=data).stdout

        yield url, sql, snapshot
    finally:
        command([*DOCKER, "rm", "--force", "--volumes", ident], "Remove only the disposable PostgreSQL fixture")


def base64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=")


def fixture_auth(tmp):
    # Disposable keypair; no external credentials, token arguments, or auth output.
    key = tmp / "fixture-key.pem"
    pem = command(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048"],
                  "Generate ephemeral RSA key").stdout
    fd = os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as file:
        file.write(pem)
    modulus = command(["openssl", "rsa", "-noout", "-modulus"], "Derive public RSA modulus", data=pem).stdout
    jwks = tmp / "jwks.json"
    jwks.write_bytes(encode_json({"keys": [{"kty": "RSA", "alg": "RS256", "use": "sig", "kid": "fixture",
                                           "n": base64url(bytes.fromhex(modulus.decode().strip().split("=", 1)[1])).decode(),
                                           "e": "AQAB"}]}))
    now = int(time.time())

    def token(subject):
        header = {"alg": "RS256", "typ": "at+jwt", "kid": "fixture"}
        claims = {"iss": ISSUER, "aud": ["hibi-api"], "sub": subject, "client_id": "hibi-android",
                  "iat": now, "nbf": now, "exp": now + 300}
        message = base64url(encode_json(header)) + b"." + base64url(encode_json(claims))
        signature = command(["openssl", "dgst", "-sha256", "-sign", key], "Sign fixture token", data=message).stdout
        return (message + b"." + base64url(signature)).decode()

    return jwks, token("fixture-creator"), token("fixture-remover")


@contextlib.contextmanager
def backend(binary, tmp, db_url, jwks, package=None, *, valid=True):
    # The server can only bind by port number; reserve a free loopback port until launch.
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    env = {"PATH": os.defpath, "TMPDIR": str(tmp), "TOKIO_WORKER_THREADS": "2",
           "HIBI_DATABASE_URL": db_url, "HIBI_ISSUER": ISSUER, "HIBI_JWKS_FILE": str(jwks),
           "HIBI_BIND_ADDR": "127.0.0.1", "HIBI_PORT": str(port),
           "HIBI_DELETION_JOURNAL_MODE": "unmanaged"}
    if package is not None:
        env["HIBI_CATALOG_IMAGE_DIR"] = str(package)
    if not valid:
        command([binary], "Reject stale or corrupt packaged catalog at startup", env=env, expected=1)
        yield None
        return

    def http(method, path, *, status, label, token=None, payload=None, etag=None):
        headers = {}
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        if payload is not None:
            headers["Content-Type"] = "application/json"
        if etag is not None:
            headers["If-None-Match"] = etag
        conn = HTTPConnection("127.0.0.1", port, timeout=3)
        try:
            conn.request(method, path, headers=headers, body=None if payload is None else encode_json(payload))
            response = conn.getresponse()
            check(response.status == status, f"{label}: expected HTTP {status}, got {response.status}")
            return {key.lower(): value for key, value in response.getheaders()}, response.read()
        finally:
            conn.close()

    with subprocess.Popen([binary], env=env, cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as server:
        try:
            def ready():
                check(server.poll() is None, "Backend exited during startup")
                try:
                    return http("GET", "/healthz", status=204, label="Startup probe")[1] == b""
                except (OSError, HTTPException):
                    return False

            wait_for(ready, "Backend router")
            yield http
        finally:
            if server.poll() is None:
                server.terminate()
                try:
                    server.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    server.kill()


def payloads(bundle):
    paths = [*JSON_FILES, *(p.relative_to(bundle).as_posix() for p in (bundle / "icons").glob("*.svg"))]
    return {name: (bundle / name).read_bytes() for name in paths}


def variants(tmp, reference):
    def write(bundle, path, data):
        dest = bundle / path
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)

    base = payloads(reference)
    banane, iconless, invalid = (tmp / name for name in ("banane", "iconless", "invalid"))
    for path, data in base.items():
        if path == ICON:
            write(banane, path, data)
            continue
        doc = json.loads(data)
        if path == "products.json":
            doc["products"].append({"id": "banana", "quickQuantities": [{"amount": 1.5, "unit": "piece"}]})
        else:
            doc["banana"] = {"name": "Banane" if path == "locales/it.json" else "Bananas"}
        write(banane, path, encode_json(doc) + b"\n")
        if path == "products.json":
            for product in doc["products"]:
                product.pop("iconId", None)
        write(iconless, path, encode_json(doc) + b"\n")
    check(not (iconless / "icons").exists(), "Iconless fixture unexpectedly contains an icons directory")
    shutil.copytree(banane, invalid)
    it = json.loads((invalid / "locales/it.json").read_bytes())
    del it["banana"]
    write(invalid, "locales/it.json", encode_json(it) + b"\n")
    return banane, iconless, invalid


def verify_publications(binary, tmp, database):
    db_url, sql, snapshot = database
    jwks, creator, remover = fixture_auth(tmp)
    # Historical audit scenarios use the published bread-only catalog as their seed.
    reference = MODULE / "history/1"
    if not reference.is_dir():
        reference = MODULE
    banane, iconless, invalid = variants(tmp, reference)
    results = {}
    packed = []

    def pack(bundle, number, label, retained=(), previous=None, *, valid=True):
        # Keep fixture history separate from the canonical source and earlier packages.
        def copy(source, target):
            for path, data in payloads(source).items():
                dest = target / path
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(data)

        source, output = tmp / f"{label}-source", tmp / f"{label}-package"
        copy(bundle, source)
        (source / "revision.txt").write_text(f"{number}\n")
        for revision, earlier in retained:
            copy(earlier, source / "history" / str(revision))
        options = [] if previous is None else ["--previous-manifests", previous / "manifests"]
        result = command(["python3", "-B", BACKEND / "pack-shopping-catalog.py", "--bundle", source,
                          "--output", output, *options], f"{label} package", expected=0 if valid else 1)
        return output, result.stderr

    def read(bundle, package, http, revision, label, stale=None):
        headers, body = http("GET", MANIFEST, status=200, label=f"{label} manifest", etag=stale)
        check(body == (package / "manifests" / f"{revision}.json").read_bytes(),
              f"{label}: served manifest bytes differ from the package")
        digest = sha(body)
        tag = headers.get("etag")
        check(tag == f'"sha256-{digest}"' and tag != stale, f"{label}: manifest ETag was not current and byte-derived")
        current, empty = http("GET", MANIFEST, status=304, label=f"{label} current ETag", etag=tag)
        check(empty == b"" and current.get("etag") == tag and
              current.get("cache-control") == headers.get("cache-control") == "public, no-cache",
              f"{label}: current ETag did not return empty, revalidatable 304")
        expected = {path: sha(data) for path, data in payloads(bundle).items()}
        manifest = json.loads(body)
        check(manifest["schemaVersion"] == 1 and manifest["revision"] == revision, f"{label}: unexpected format or revision")
        check(len(manifest["files"]) == len(expected) and
              {entry["path"]: entry["sha256"] for entry in manifest["files"]} == expected,
              f"{label}: manifest paths/digests do not match source bytes")
        for path, data in payloads(bundle).items():
            _, served = http("GET", f"{CATALOG}/files/{expected[path]}", status=200, label=f"{label} asset")
            check(served == data == (package / "objects" / expected[path]).read_bytes(), f"{label}: bytes differ for {path}")
        results[label] = {"revision": revision, "manifest_sha256": digest,
                          "bundle_sha256": sha(encode_json(expected)), "files": expected}
        return revision, tag, body, expected

    def verify_partial_registry_recovery(package):
        publication = "SELECT revision, published_at, lookup FROM shopping_catalog_publications ORDER BY revision;"
        files = "SELECT revision, path, sha256, media_type FROM shopping_catalog_files ORDER BY revision, path;"
        healthy = (sql(publication), sql(files))
        sql("UPDATE shopping_catalog_publications SET lookup = NULL WHERE revision = 1; "
            "DELETE FROM shopping_catalog_files WHERE revision = 1 AND path = 'products.json';")
        # A conflicting registration must not activate or leave any partial repairs.
        sql("UPDATE shopping_catalog_files SET media_type = 'image/svg+xml' "
            "WHERE revision = 1 AND path = 'locales/en.json';")
        damaged = (sql(publication), sql(files))
        with backend(binary, tmp, db_url, jwks, package, valid=False):
            pass
        check((sql(publication), sql(files)) == damaged, "A startup conflict partially repaired the registry")
        sql("UPDATE shopping_catalog_files SET media_type = 'application/json' "
            "WHERE revision = 1 AND path = 'locales/en.json';")
        with backend(binary, tmp, db_url, jwks, package) as http:
            read(reference, package, http, 1, "Partially restored registry")
        check((sql(publication), sql(files)) == healthy, "Startup did not reconstruct exact missing registrations and lookup")

    retained = []
    stale = None
    for number, (bundle, label) in enumerate(((reference, "canonical"), (banane, "banane"), (iconless, "iconless"), (reference, "rollback")), start=1):
        package, _ = pack(bundle, number, label, retained, packed[-1] if packed else None)
        packed.append(package)
        retained.append((number, bundle))
        with backend(binary, tmp, db_url, jwks, package) as http:
            publication = read(bundle, package, http, number, label, stale)
            stale = publication[1]
            if label == "canonical":
                old_backup = snapshot()
            elif label == "banane":
                finish_audit = create_audit_cases(http, sql, creator, remover, 1, 2)
            elif label == "rollback":
                for path, data in payloads(banane).items():
                    digest = results["banane"]["files"][path]
                    _, served = http("GET", f"{CATALOG}/files/{digest}", status=200, label="Retained asset after rollback")
                    check(served == data, "Rollback changed an earlier published asset")
                finish_audit(http)
        if label == "canonical":
            verify_partial_registry_recovery(package)

    check(results["canonical"]["files"][ICON] == results["banane"]["files"][ICON], "Unchanged SVG digest was not reused")
    check(all(results["canonical"]["files"][path] != results["banane"]["files"][path] for path in JSON_FILES), "Banane must change all three JSON digests")
    check(set(results["iconless"]["files"]) == set(JSON_FILES), "Unexpected iconless payload")
    check(results["rollback"]["files"] == results["canonical"]["files"], "Rollback should reuse canonical bytes")
    check(set(p.name for p in (packed[2] / "objects").iterdir()) == set(p.name for p in (packed[3] / "objects").iterdir()), "Rollback created duplicate objects")
    _, diagnostic = pack(invalid, 5, "invalid", retained, packed[-1], valid=False)
    check(b"missing locale entries: banana" in diagnostic, "Invalid catalog failed for the wrong reason")
    _, diagnostic = pack(banane, 4, "rebound", retained[:-1], packed[-1], valid=False)
    check(b"drops or changes a published" in diagnostic, "A reused revision was not rejected at build time")
    _, diagnostic = pack(reference, 5, "forgotten", retained[1:], packed[-1], valid=False)
    check(b"drops or changes a published" in diagnostic, "Dropping an old revision was not rejected at build time")
    _, diagnostic = pack(reference, 6, "two-new", [*retained, (5, banane)], packed[-1], valid=False)
    check(b"at most one" in diagnostic, "Multiple unpublished releases were not rejected")
    missing_predecessor = tmp / "missing-predecessor"
    _, diagnostic = pack(reference, 5, "no-baseline", retained, missing_predecessor, valid=False)
    check(b"No such file or directory" in diagnostic, "Missing predecessor did not stop packaging")
    # Bypass the CI baseline only for this fixture: the runtime must independently
    # refuse a re-bound revision when the original is already registered.
    conflict, _ = pack(banane, 4, "runtime-conflict", retained[:-1])
    copied, _ = pack(reference, 4, "unmodified", retained[:-1], packed[-1])
    check((copied / "manifests/4.json").read_bytes() == (packed[-1] / "manifests/4.json").read_bytes(), "Exact-byte rebuild changed the manifest")

    def registry_state(query):
        # Re-registration can change published_at, but not the manifest, lookup, or file rows.
        return query("SELECT revision, schema_version, manifest, manifest_digest, lookup "
                     "FROM shopping_catalog_publications ORDER BY revision; "
                     "SELECT * FROM shopping_catalog_files ORDER BY revision, path;")

    before = registry_state(sql)
    with backend(binary, tmp, db_url, jwks, packed[0], valid=False):
        pass
    with backend(binary, tmp, db_url, jwks, conflict, valid=False):
        pass
    corrupt = tmp / "corrupt-package"
    shutil.copytree(packed[-1], corrupt)
    (corrupt / "objects" / results["rollback"]["files"][ICON]).write_bytes(b"corrupt")
    with backend(binary, tmp, db_url, jwks, corrupt, valid=False):
        pass
    check(registry_state(sql) == before, "A rejected image changed the registry or lookup")

    restored = tmp / "restored"
    restored.mkdir()
    with postgres(restored) as (restored_url, restored_sql, restore):
        restore(old_backup)
        check(restored_sql("SELECT max(revision) FROM shopping_catalog_publications;").strip() == b"1", "Expected a backup before newer releases")
        restored_before = registry_state(restored_sql)
        restored_sql("ALTER TABLE shopping_catalog_files ADD CONSTRAINT fixture_failed_registration CHECK (revision <> 3);")
        with backend(binary, tmp, restored_url, jwks, packed[-1], valid=False):
            pass
        check(registry_state(restored_sql) == restored_before, "Failed startup partially committed the package")
        restored_sql("ALTER TABLE shopping_catalog_files DROP CONSTRAINT fixture_failed_registration;")
        with backend(binary, tmp, restored_url, jwks, packed[-1]) as http:
            _, body = http("GET", MANIFEST, status=200, label="Recovery with latest digest")
            check(sha(body) == results["rollback"]["manifest_sha256"], "Recovery rewrote or downgraded the published manifest")
        check(registry_state(restored_sql) == before, "Recovery did not reconstruct the exact registry and lookup")
    archive_rows = "SELECT to_jsonb(r) FROM shopping_item_archive r ORDER BY id;"
    archived_before = sql(archive_rows)
    final_backup = snapshot()
    archive = tmp / "archive-restore"
    archive.mkdir()
    with postgres(archive) as (archive_url, archive_sql, restore):
        restore(final_backup)
        with backend(binary, tmp, archive_url, jwks, packed[-1]) as http:
            http("GET", MANIFEST, status=200, label="Current packaged manifest after archive restore")
        check(archived_before and archive_sql(archive_rows) == archived_before,
              "Exact archive records and actors did not survive restore")
    return results


def create_audit_cases(http, sql, creator_token, remover_token, draft, current):
    def request(method, path, status, label, token, payload=None):
        _, body = http(method, path, status=status, label=label, token=token, payload=payload)
        return json.loads(body) if body else None

    def rows(table):
        return {row["id"]: row for row in map(json.loads, sql(f"SELECT to_jsonb(r) FROM {table} r;").splitlines())}

    creator, remover = (str(UUID(request("POST", "/api/v1/account", 200, "Account bootstrap", token)["account_id"]))
                        for token in (creator_token, remover_token))
    check(creator != remover, "Synthetic accounts resolved to the same actor")
    space = str(UUID(request("POST", "/api/v1/spaces", 201, "Create fixture space", creator_token,
                             {"name": "Catalog integration"})["id"]))
    sql(f"INSERT INTO space_memberships (account_id, space_id) VALUES ('{remover}', '{space}');")
    carts = f"/api/v1/spaces/{space}/shopping/carts"
    cart = request("POST", carts, 201, "Create fixture cart", creator_token, {"name": "Market"})
    cart_path = f"{carts}/{UUID(cart['id'])}"
    manual = {"schemaVersion": 1, "revision": draft, "locale": "it", "productSource": "manual", "quantitySource": "manual"}
    unknown = current + 1000
    cases = (
        ("known Banane gap", "Banane", "1,5 pezzi", manual, (draft, current), ("absent", "not_applicable", "present", "present"), ("banana", 1500, "piece")),
        ("typed preset", "Pane", "500 g", manual, (draft, current), PRESENT, ("bread", 500000, "gram")),
        ("missing context", "Pane", "500 g", None, (None, None), UNKNOWN, (None, None, None)),
        ("malformed context", "Pane", "500 g", dict(manual, locale="xx"), (draft, current), UNKNOWN, (None, None, None)),
        ("unknown draft", "Banane", "1,5 pezzi", dict(manual, revision=unknown), (unknown, current), UNKNOWN, (None, None, None)),
    )
    public = {}
    originals = {}
    for label, name, quantity, context, revisions, outcomes, normalized in cases:
        text = {"name": name, "quantity": quantity, "note": "Fixture note"}
        payload = text if context is None else dict(text, catalogContext=context)
        result = request("POST", f"{cart_path}/items", 201, label, creator_token, payload)
        item_id = str(UUID(result["id"]))
        check(result == dict(text, id=item_id), f"{label}: response did not preserve confirmed text or leaked audit fields")
        row = rows("shopping_items")[item_id]
        origin = "manual" if label not in ("missing context", "malformed context") else None
        fields = ("reported_revision", "server_revision", "draft_product", "draft_quantity", "server_product", "server_quantity",
                  "resolved_product_id", "quantity_milli", "quantity_unit", "product_source", "quantity_source", "locale", "reported_product_id")
        expected = (*revisions, *outcomes, *normalized, origin, origin, "it" if origin else None, None)
        for field, value in zip(fields, expected, strict=True):
            check(row[f"catalog_{field}"] == value, f"{label}: unexpected stored catalog_{field}")
        check(all(row[key] == value for key, value in text.items()) and row["created_by"] == creator and
              row["cart_id"] == cart["id"], f"{label}: stored payload, creator, or cart differs")
        public[item_id], originals[item_id] = result, row

    def finish(current_http):
        nonlocal http
        http = current_http
        check(rows("shopping_items") == originals, "Later publications changed the insertion audit snapshot")
        direct = next(iter(originals))
        request("DELETE", f"{cart_path}/items/{direct}", 204, "Direct item removal", remover_token)
        active = request("GET", carts, 200, "Active reads after direct removal", remover_token)
        remaining = {key: value for key, value in public.items() if key != direct}
        check(len(active["carts"]) == 1 and active["carts"][0]["id"] == cart["id"] and
              {item["id"]: item for item in active["carts"][0]["items"]} == remaining and
              set(rows("shopping_items")) == set(remaining), "Direct removal did not hide only its item")
        check(set(rows("shopping_item_archive")) == {direct}, "Direct removal did not archive exactly one item")
        request("DELETE", cart_path, 204, "Parent-cart removal", remover_token)
        check(request("GET", carts, 200, "Active reads after cart removal", remover_token) == {"carts": []}
              and not rows("shopping_items"), "Cascade removal left active rows")
        archived = rows("shopping_item_archive")
        check(set(archived) == set(originals), "Archive lost or duplicated items")
        for item_id, row in archived.items():
            cause = "item_deleted" if item_id == direct else "cart_deleted"
            check(row.pop("space_id") == space and row.pop("removed_by") == remover and
                  row.pop("removal_cause") == cause and
                  datetime.datetime.fromisoformat(row.pop("removed_at")) >= datetime.datetime.fromisoformat(row["created_at"]) and
                  row == originals[item_id], "Archive payload, audit snapshot, cause, actor, or timestamp differs")

    return finish


def main():
    before = source_fingerprints()
    print("Building the local backend candidate with cargo build --offline --locked --bin hibi-backend", file=sys.stderr)
    target = BACKEND / "target"
    build = subprocess.run(["cargo", "build", "--offline", "--locked", "--bin", "hibi-backend",
                            "--target-dir", target], cwd=BACKEND, timeout=300)
    check(build.returncode == 0, "Offline backend build failed")
    with tempfile.TemporaryDirectory(prefix="hibi-cat-", dir="/tmp") as tmpdir:
        tmp = Path(tmpdir)
        binary = tmp / "hibi-backend"
        shutil.copy2(target / "debug/hibi-backend", binary)
        binary_digest = sha(binary.read_bytes())
        with postgres(tmp) as database:
            publications = verify_publications(binary, tmp, database)
        check(binary_digest == sha(binary.read_bytes()), "Tested backend binary changed during execution")
    check(before == source_fingerprints(), "Worktree inputs changed during verification; rerun on stable sources")
    head, inputs, delta, harness_digest = before
    print(json.dumps({"result": "PASS: publication, conditional reads, invalid/rollback, provenance, and archive",
                      "scope": "local worktree candidate, not a production image",
                      "head": head, "harness_sha256": harness_digest, "backend_binary_sha256": binary_digest,
                      "source_inputs_sha256": sha(encode_json(inputs)), "source_inputs": inputs,
                      "runtime_worktree_delta": delta, "postgres_image_ref": POSTGRES, "publications": publications},
                     indent=2, sort_keys=True))


def terminated(_signum, _frame):
    raise SystemExit("Interrupted; cleaning up local fixtures")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminated)
    main()
