"""Rehearse the catalog cutover using locally available images and disposable PostgreSQL."""

import argparse
import base64
import hashlib
import http.client
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
from contextlib import ExitStack
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[3]
CLOUD = ROOT / "clusters/calcifer-cloud/apps"
OVERLAY = "hibi-shared-spaces-candidate"
HOST = "hibi.calcifer.tech"
ISSUER = "https://fixture.invalid"
MANIFEST = "/api/v1/shopping/catalog/manifest?schemaVersion=1"
FILES = "/api/v1/shopping/catalog/files/"
DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
LEDGER = "SELECT string_agg(version::text, ',' ORDER BY version) FROM hibi._sqlx_migrations"
PG = "postgres:16.8@sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae"
TRAEFIK = "rancher/mirrored-library-traefik:3.7.15"
OLD_IMAGE = "ghcr.io/dmgiangi/hibi-backend@sha256:7b8782e8de5498ed584ed85254b6bc922dcab9b33d7d88dc3382d33c28c724b0"
CATALOG = "/usr/share/hibi/shopping-catalog"
MODULE = ROOT / "app/hibi/shopping-catalog"


def require(ok, stage):
    if not ok:
        raise RuntimeError(stage)


def run(*args, data=None, env=None, ok=True):
    result = subprocess.run(args, input=data, env=env, capture_output=True, timeout=45, check=False)
    require((result.returncode == 0) == ok, f"unexpected result from {Path(args[0]).name}")
    return result.stdout


def docker(*args, extra_env=None, **kwargs):
    return run(*DOCKER, *args, env={"PATH": os.environ["PATH"], **(extra_env or {})}, **kwargs)


def stop(container):
    docker("stop", "--time=2", container)


def image_manifests(image, destination):
    container = docker("create", "--pull=never", image).strip().decode()
    try:
        docker("cp", f"{container}:{CATALOG}/manifests", destination)
    finally:
        docker("rm", "-v", container)


def copy_bundle(source, destination):
    files = ["products.json", "locales/en.json", "locales/it.json"]
    files.extend(path.relative_to(source) for path in sorted((source / "icons").glob("*.svg")))
    for relative in files:
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / relative, target)


def pack(source, output, baseline, *, ok=True):
    run(sys.executable, "-B", ROOT / "app/hibi/backend/pack-shopping-catalog.py", "--bundle", source,
        "--output", output, "--previous-manifests", baseline, ok=ok)
    require(output.exists() == ok, "release gate unexpectedly wrote or failed to write a package")


def variant_image(work, package, base, stack):
    # Keep a local alias for the already built candidate. Derived images only add a
    # fixture catalog layer; they use the exact same binary and config as the candidate.
    pack_dir = package.parent
    tag = f"hibi-catalog-rehearsal:{work.name}-{pack_dir.name}"
    docker("build", "--pull=false", "--network=none", "--platform", "linux/amd64", "--provenance=false",
           "--tag", tag, "-f", "-", pack_dir,
           data=f"FROM {base}\nCOPY {package.name}/ {CATALOG}/\n".encode())
    stack.callback(docker, "image", "rm", "--no-prune", tag)
    return docker("image", "inspect", "--format", "{{.Id}}", tag).strip().decode()


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def wait(probe, stage):
    for _ in range(80):
        try:
            if probe():
                return
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(0.2)
    raise RuntimeError(stage)


def render(directory):
    content = run("kubectl", "kustomize", str(directory))
    return {(doc["kind"], doc["metadata"].get("namespace"), doc["metadata"]["name"]): doc
            for doc in yaml.safe_load_all(content) if doc}


def rules(work):
    apps = work / "apps"
    shutil.copytree(CLOUD / "hibi", apps / "hibi")
    backend = apps / OVERLAY / "backend"
    shutil.copytree(CLOUD / OVERLAY / "backend", backend)
    active = render(backend)
    review = apps / OVERLAY / "offline-review"
    review.mkdir()
    recipe = review / "kustomization.yaml"

    def with_components(*components):
        recipe.write_text(yaml.safe_dump({"apiVersion": "kustomize.config.k8s.io/v1beta1",
                                         "kind": "Kustomization", "resources": ["../backend"],
                                         "components": [f"../backend/{name}" for name in components]}))
        return render(review)

    release = with_components("catalog-filesystem-rehearsal")
    fenced = with_components("catalog-filesystem-rehearsal", "catalog-maintenance")
    packaged = with_components("catalog-image-release")
    packaged_fenced = with_components("catalog-image-release", "catalog-maintenance")
    maintenance = with_components("catalog-maintenance")
    final = with_components("retire-legacy-api")
    final_fenced = with_components("catalog-maintenance", "retire-legacy-api")
    route = ("IngressRoute", "hibi", "hibi-backend")
    api_route = ("IngressRoute", "hibi", "hibi-api")
    deploy = ("Deployment", "hibi", "hibi-backend")
    claim = ("PersistentVolumeClaim", "hibi", "hibi-shopping-catalog-objects")
    require(active.keys() == maintenance.keys() and claim not in active
            and release.keys() == fenced.keys() == active.keys() | {claim}, "resource set changed")
    pvc = release[claim]
    database_resources = yaml.safe_load_all((CLOUD / OVERLAY / "postgres" / "postgres.yaml").read_text())
    database_storage = {doc["metadata"]["name"]: doc for doc in database_resources
                        if doc and doc["kind"] in {"StorageClass", "PersistentVolumeClaim"}}
    storage_class = pvc["spec"]["storageClassName"]
    require(storage_class == database_storage["hibi-postgres-data"]["spec"]["storageClassName"]
            and database_storage[storage_class]["provisioner"] == "rancher.io/local-path"
            and database_storage[storage_class]["reclaimPolicy"] == "Retain"
            and database_storage[storage_class]["volumeBindingMode"] == "WaitForFirstConsumer"
            and pvc["metadata"]["annotations"]["kustomize.toolkit.fluxcd.io/prune"] == "disabled"
            and pvc["spec"]["accessModes"] == ["ReadWriteOnce"],
            "catalog claim must reuse the retained local-path class and stay separate from the database")
    # After activation the baseline already has the final GET-only edge rule and Recreate.
    require({key for key in active if active[key] != release[key]} <= {route, deploy}, "unexpected release diff")
    require({key for key in active if active[key] != maintenance[key]} == {route, api_route},
            "maintenance must fence both API origins")
    require({key for key in release if release[key] != fenced[key]} == {route, api_route},
            "fence not applied last")
    require(active.keys() == final.keys()
            and {key for key in active if active[key] != final[key]} == {route},
            "retirement must only remove the legacy API rule")
    (association,) = final[route]["spec"]["routes"]
    require(association["match"] == (
        "Host(`hibi.calcifer.tech`) && Path(`/.well-known/assetlinks.json`) && Method(`GET`)"
    ), "public Hibi host must retain only the exact Android association backend route")
    (api,) = final[api_route]["spec"]["routes"]
    require(api["match"].startswith("Host(`api.hibi.calcifer.tech`) && PathPrefix(`/api/v1/`)")
            and api["services"] == [{"name": "hibi-backend", "port": 8081}]
            and final[api_route]["spec"]["tls"]["secretName"] == "hibi-api-tls",
            "only the HTTPS API namespace may reach Hibi on the API host")
    api_cert = final[("Certificate", "hibi", "hibi-api")]["spec"]
    require(api_cert["dnsNames"] == ["api.hibi.calcifer.tech"]
            and api_cert["secretName"] == "hibi-api-tls", "the nested API hostname needs its own TLS certificate")
    require(final_fenced[route] == final[route] and final_fenced[api_route] == maintenance[api_route],
            "a fence after cutover must not restore the website API or block App Links")
    for name in (route, api_route):
        fence_match = maintenance[name]["spec"]["routes"][0]["match"]
        require("!(Path(`/api/v1/shopping/catalog/manifest`) || PathPrefix(`/api/v1/shopping/catalog/files/`))"
                in fence_match and "^/api/v1/spaces/[^/]+/shopping(/|$)" in fence_match,
                "the fence must withdraw the catalog and block Shopping writes")
    pod = release[deploy]["spec"]["template"]["spec"]
    old_pod = active[deploy]["spec"]["template"]["spec"]
    container = pod["containers"][0]
    old_container = old_pod["containers"][0]
    require({key for key in pod if pod[key] != old_pod[key]} == {"containers", "volumes"}
            and {key for key in container if container[key] != old_container[key]} == {"env", "volumeMounts"},
            "release changed the pin or runtime security")
    require([v for v in pod["volumes"] if v not in old_pod["volumes"]] == [
        {"name": "shopping-catalog-objects", "persistentVolumeClaim": {
            "claimName": "hibi-shopping-catalog-objects", "readOnly": True}}]
        and [v for v in container["volumeMounts"] if v not in old_container["volumeMounts"]] == [
            {"name": "shopping-catalog-objects", "mountPath": "/var/lib/hibi-catalog/objects", "readOnly": True}]
        and [v for v in container["env"] if v not in old_container["env"]] == [
            {"name": "HIBI_CATALOG_OBJECT_DIR", "value": "/var/lib/hibi-catalog/objects"}],
        "catalog storage is not a single read-only mount")
    require(fenced[route] == maintenance[route], "maintenance route varies with mount")
    require(packaged.keys() == packaged_fenced.keys() == active.keys()
            and {key for key in active if active[key] != packaged[key]} <= {route, deploy},
            "packaged release must not add storage or change networking")
    require(packaged[deploy]["spec"]["strategy"] == {"type": "Recreate"}
            and packaged[deploy]["spec"]["template"] == active[deploy]["spec"]["template"],
            "packaged release should only change rollout strategy, not the live pin or pod settings")
    require(packaged[route] == release[route] and packaged_fenced[route] == maintenance[route],
            "packaged release must preserve GET-only routes and the maintenance fence")
    return [state[route]["spec"]["routes"][0]["match"] for state in (active, maintenance, packaged)]


def b64(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode()


def signing_fixture(work):
    key = work / "signing.key"
    run("openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", key)
    modulus = run("openssl", "rsa", "-in", key, "-noout", "-modulus").decode().strip().split("=", 1)[1]
    jwks = work / "jwks.json"
    jwks.write_text(json.dumps({"keys": [{"kty": "RSA", "alg": "RS256", "kid": "fixture",
                                         "use": "sig", "n": b64(bytes.fromhex(modulus)), "e": "AQAB"}]}))
    now = int(time.time())
    payload = {"iss": ISSUER, "sub": "fixture-member", "aud": ["hibi-api"], "client_id": "hibi-android",
               "iat": now, "nbf": now, "exp": now + 1800, "scope": "hibi.time.read"}
    header = b'{"alg":"RS256","typ":"at+jwt","kid":"fixture"}'
    signing = f"{b64(header)}.{b64(json.dumps(payload).encode())}"
    token = signing + "." + b64(run("openssl", "dgst", "-sha256", "-sign", key, data=signing.encode()))
    return jwks, token


def rehearsal(work, stack, candidate):
    expected = b"linux/amd64 10001:10001"
    for image in (OLD_IMAGE, candidate):
        require(docker("image", "inspect", "--format", "{{.Os}}/{{.Architecture}} {{.Config.User}}", image).strip()
                == expected, "expected locally cached nonroot linux/amd64 images")
    local_base = f"hibi-catalog-rehearsal-base:{candidate.removeprefix('sha256:')}"
    docker("image", "tag", candidate, local_base)
    active_rule, fence_rule, release_rule = rules(work)
    print("PASS: inactive components render; unchanged image, workload security and network policy")
    jwks, token = signing_fixture(work)
    edge_dir = work / "edge"
    edge_dir.mkdir()
    cert, key = edge_dir / "edge.crt", edge_dir / "edge.key"
    run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=hibi-fixture",
        "-addext", "subjectAltName=IP:127.0.0.1", "-out", cert, "-keyout", key)
    tls = ssl.create_default_context(cafile=str(cert))

    pg = docker("run", "-d", "--pull=never", "--env", "POSTGRES_HOST_AUTH_METHOD=trust",
                "--tmpfs", "/var/lib/postgresql/data", "--publish", "127.0.0.1::5432", PG).strip().decode()
    stack.callback(docker, "rm", "-f", pg)
    pg_port = int(docker("port", pg, "5432/tcp").decode().strip().removeprefix("127.0.0.1:"))
    wait(lambda: subprocess.run((*DOCKER, "exec", pg, "pg_isready", "-q", "-h", "127.0.0.1"),
                                env={"PATH": os.environ["PATH"]}, stderr=subprocess.DEVNULL,
                                stdout=subprocess.DEVNULL, timeout=5, check=False).returncode == 0, "PostgreSQL readiness")

    def pg_cmd(*args, data=None):
        return docker("exec", "-i", pg, *args, data=data)

    def sql(db, query):
        return pg_cmd("psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", db,
                      data=query.encode()).strip().decode()

    def dump(db):
        return pg_cmd("pg_dump", "-Fc", "--schema=hibi", "-U", "hibi_backup", db)

    def restore(db, archive):
        sql("postgres", f"CREATE DATABASE {db}; REVOKE ALL ON DATABASE {db} FROM PUBLIC; "
            f"GRANT CONNECT ON DATABASE {db} TO hibi_app, hibi_backup; "
            f"ALTER ROLE hibi_app IN DATABASE {db} SET search_path TO hibi;")
        pg_cmd("pg_restore", "-U", "postgres", "--exit-on-error", "--single-transaction", "-d", db, data=archive)

    def backend(image, db, ready=True):
        port = free_port()
        local = {"HIBI_ISSUER": ISSUER, "HIBI_JWKS_FILE": "/fixture-jwks.json", "HIBI_PORT": str(port),
                 "HIBI_DATABASE_URL": f"postgresql://hibi_app@127.0.0.1:{pg_port}/{db}?sslmode=disable",
                 "HIBI_BIND_ADDR": "127.0.0.1", "TOKIO_WORKER_THREADS": "2",
                 "HIBI_DELETION_JOURNAL_MODE": "unmanaged"}
        env_options = [arg for name in local for arg in ("--env", name)]
        container = docker("create", "--pull=never", "--network=host", "--read-only", "--cap-drop=ALL",
                           "--security-opt=no-new-privileges:true", "--pids-limit=64", *env_options,
                           "--mount", f"type=bind,src={jwks},dst=/fixture-jwks.json,readonly", image,
                           extra_env=local).strip().decode()
        stack.callback(docker, "rm", "-fv", container)
        docker("start", container)
        if ready:
            wait(lambda: request(port, "GET", "/healthz")[0] == 204, "backend image did not become ready")
        else:
            require(docker("wait", container).strip() == b"1", "backend did not reject invalid startup state")
        return container, port

    def request(port, method, path, status=None, body=None, authorized=False, edge=False, headers=None):
        headers = dict(headers or {}, Host=HOST)
        if authorized:
            headers["Authorization"] = "Bearer " + token
        if body is not None:
            headers["Content-Type"] = "application/json"
        conn = (http.client.HTTPSConnection("127.0.0.1", port, timeout=12, context=tls) if edge
                else http.client.HTTPConnection("127.0.0.1", port, timeout=12))
        try:
            conn.request(method, path, body=None if body is None else json.dumps(body), headers=headers)
            response = conn.getresponse()
            require(status is None or response.status == status,
                    f"{method} fixture check: expected HTTP {status}, got {response.status}")
            return response.status, response.headers, response.read()
        finally:
            conn.close()

    def edge(rule, port):
        edge_port = free_port()
        config = edge_dir / f"edge-{edge_port}.yaml"
        default_cert = {"certFile": "/fixture/edge.crt", "keyFile": "/fixture/edge.key"}
        config.write_text(yaml.safe_dump({
            "http": {"routers": {"hibi": {"rule": rule, "service": "hibi", "tls": {}}},
                     "services": {"hibi": {"loadBalancer": {"servers": [{"url": f"http://127.0.0.1:{port}"}]}}}},
            "tls": {"stores": {"default": {"defaultCertificate": default_cert}}},
        }))
        container = docker("run", "-d", "--pull=never", "--network", "host", "--read-only",
                           "--mount", f"type=bind,src={edge_dir},dst=/fixture,readonly", TRAEFIK,
                           f"--entrypoints.websecure.address=127.0.0.1:{edge_port}",
                           f"--providers.file.filename=/fixture/{config.name}").strip().decode()
        stack.callback(docker, "rm", "-f", container)
        wait(lambda: request(edge_port, "GET", "/api/v1/i18n/android?locale=en", edge=True)[0] == 200,
             "TLS edge did not become ready")
        return edge_port

    def write(port, method, path, status, body=None, at_edge=False):
        return request(port, method, path, status, body, authorized=True, edge=at_edge)[2]

    def create(port, path, fields, at_edge=False):
        return json.loads(write(port, "POST", path, 201, fields, at_edge))["id"]

    predecessor1, bundle2, bundle3 = (work / name for name in ("image1-manifests", "bundle2", "bundle3"))
    image_manifests(candidate, predecessor1)
    require(sorted(p.name for p in predecessor1.iterdir()) == ["1.json"], "expected the first catalog image")
    reference = MODULE / "history/1"
    if not reference.is_dir():
        reference = MODULE
    copy_bundle(reference, bundle2)
    copy_bundle(reference, bundle2 / "history/1")
    (bundle2 / "revision.txt").write_text("2\n")
    for relative, extra in (("products.json", {"id": "banana"}), ("locales/en.json", {"name": "Bananas"}),
                            ("locales/it.json", {"name": "Banane"})):
        path = bundle2 / relative
        doc = json.loads(path.read_text())
        if relative == "products.json":
            doc["products"].append(extra)
        else:
            doc["banana"] = extra
        path.write_text(json.dumps(doc))

    copy_bundle(reference, bundle3)
    copy_bundle(reference, bundle3 / "history/1")
    copy_bundle(bundle2, bundle3 / "history/2")
    (bundle3 / "revision.txt").write_text("3\n")
    package2 = work / "image2" / "package"
    pack(bundle2, package2, predecessor1)
    image2 = variant_image(work, package2, local_base, stack)
    predecessor2 = work / "image2-manifests"
    image_manifests(image2, predecessor2)

    def catalog(port, revision):
        _, headers, body = request(port, "GET", MANIFEST, 200, edge=True)
        doc = json.loads(body)
        require(doc["schemaVersion"] == 1 and doc["revision"] == revision, "wrong restored revision")
        require(headers["ETag"] == '"sha256-' + hashlib.sha256(body).hexdigest() + '"', "manifest digest mismatch")
        require(not request(port, "GET", MANIFEST, 304, edge=True, headers={"If-None-Match": headers["ETag"]})[2],
                "304 body was not empty")
        for file in doc["files"]:
            _, asset_headers, asset = request(port, "GET", FILES + file["sha256"], 200, edge=True)
            require(hashlib.sha256(asset).hexdigest() == file["sha256"]
                    and "immutable" in asset_headers["Cache-Control"], "asset digest or cache mismatch")
            for method in ("POST", "HEAD"):
                request(port, method, FILES + file["sha256"], 404, edge=True)
        for method in ("POST", "HEAD"):
            request(port, method, MANIFEST, 404, edge=True)
        return body, doc

    sql("postgres", "CREATE DATABASE hibi;")
    sql("hibi", (CLOUD / OVERLAY / "postgres/init.sql").read_text())
    old, old_port = backend(OLD_IMAGE, "hibi")
    space = create(old_port, "/api/v1/spaces", {"name": "Fixture space"})
    carts = f"/api/v1/spaces/{space}/shopping/carts"
    cart = create(old_port, carts, {"name": "Fixture cart"})
    items = f"{carts}/{cart}/items"
    legacy = create(old_port, items, {"name": "Legacy item", "quantity": "2 pieces", "note": "Fixture note"})
    baseline = sql("hibi", "SELECT to_jsonb(i) FROM hibi.shopping_items i")
    require(sql("hibi", LEDGER) == "1,2,3", "wrong pre-audit migration ledger")
    stop(old)
    restore("preaudit_restore", dump("hibi"))
    rollback, rollback_port = backend(OLD_IMAGE, "preaudit_restore")
    rollback_edge = edge(active_rule, rollback_port)
    write(rollback_edge, "GET", carts, 200, at_edge=True)
    # Show this exact old process can mutate without audit before installing the fence.
    create(rollback_edge, items, {"name": "Unfenced control"}, at_edge=True)
    fence = edge(fence_rule, rollback_port)
    mutations = [("POST", carts, {"name": "Blocked cart"}), ("POST", items, {"name": "Blocked item"}),
                 ("DELETE", f"{items}/{legacy}", None), ("DELETE", f"{carts}/{cart}", None)]
    for method, path, body in mutations:
        write(fence, method, path, 404, body, True)
    write(fence, "GET", carts, 200, at_edge=True)
    # The edge fence is not sufficient by itself. Remove old access to the restored database and drain its pooled sessions.
    sql("postgres", "REVOKE CONNECT ON DATABASE preaudit_restore FROM hibi_app;")
    sql("postgres", "SELECT pg_terminate_backend(pid, 2000) FROM pg_stat_activity "
        "WHERE datname = 'preaudit_restore' AND usename = 'hibi_app';")
    require(sql("postgres", "SELECT count(*) FROM pg_stat_activity WHERE datname = 'preaudit_restore' "
                "AND usename = 'hibi_app'") == "0", "old connection remained")
    require(sql("postgres", "SELECT has_database_privilege('hibi_app', 'preaudit_restore', 'CONNECT')") == "f",
            "old backend retained an inherited connection grant")
    for method, path, body in mutations:
        require(request(rollback_port, method, path, body=body, authorized=True)[0] in {500, 503},
                "old backend could bypass the edge fence")
    require(docker("inspect", "--format", "{{.State.Running}}", rollback).strip() == b"true"
            and sql("preaudit_restore", "SELECT count(*) FROM hibi.shopping_items") == "2",
            "fence did not protect the old restore")
    stop(rollback)
    sql("postgres", "GRANT CONNECT ON DATABASE preaudit_restore TO hibi_app;")
    forward, forward_port = backend(candidate, "preaudit_restore")
    forward_fence = edge(fence_rule, forward_port)
    for method, path, body in mutations:
        write(forward_fence, method, path, 404, body, True)
    request(forward_fence, "GET", MANIFEST, 404, edge=True)
    require(sql("preaudit_restore", LEDGER) == "1,2,3,4,5", "forward migration incomplete")
    live = json.loads(sql("preaudit_restore", f"SELECT to_jsonb(i) FROM hibi.shopping_items i WHERE id = '{legacy}'"))
    require({field: live[field] for field in json.loads(baseline)} == json.loads(baseline)
            and live["created_by"] is None, "legacy item was changed")
    # Assert audited writes by direct fixture probe before allowing traffic on the release route.
    audited = create(forward_port, items, {"name": "Audited item", "note": "Retained fixture note"})
    write(forward_port, "DELETE", f"{items}/{audited}", 204)
    archive = json.loads(sql("preaudit_restore", "SELECT to_jsonb(a) FROM hibi.shopping_item_archive a"))
    require(archive["id"] == audited and archive["created_by"] == archive["removed_by"]
            and archive["created_by"] and archive["cart_id"] == cart and archive["space_id"] == space
            and archive["created_at"] and archive["removed_at"] and archive["removal_cause"] == "item_deleted"
            and archive["note"] == "Retained fixture note", "forward write did not archive the whole record")
    print("PASS: old writes proved, edge and database fences enforced, auditing forward recovery verified")

    release_edge = edge(release_rule, forward_port)
    for path in ("/healthz", "/healthz/probe", "/oauth2/callback", "/oauth2/callback/extra"):
        request(release_edge, "GET", path, 404, edge=True)
    for path in ("/api/v1/time", "/api/v1/i18n/android?locale=en", "/.well-known/assetlinks.json"):
        request(release_edge, "POST", path, 404, edge=True)
    request(release_edge, "GET", carts, 401, edge=True)
    request(release_edge, "GET", "/api/v1/time", 401, edge=True)
    original, initial = catalog(release_edge, 1)
    require(original == (predecessor1 / "1.json").read_bytes(), "initial manifest differs from the candidate image")
    tracked = create(release_edge, items, {"name": "Pane", "quantity": "500 g", "catalogContext": {
        "schemaVersion": 1, "revision": 1, "locale": "it", "productSource": "catalog", "productId": "bread",
        "quantitySource": "preset"}}, at_edge=True)
    write(release_edge, "DELETE", f"{items}/{tracked}", 204, at_edge=True)
    history = "SELECT jsonb_agg(to_jsonb(a) ORDER BY id) FROM hibi.shopping_item_archive a"
    preserved = sql("preaudit_restore", history)
    tracked_row = next(row for row in json.loads(preserved) if row["id"] == tracked)
    require(tracked_row["catalog_reported_revision"] == tracked_row["catalog_server_revision"] == 1
            and tracked_row["catalog_draft_product"] == tracked_row["catalog_server_quantity"] == "present",
            "fixture archive lost catalog provenance")
    require(sql("preaudit_restore", "SELECT has_table_privilege('hibi_backup', "
                "'hibi.shopping_item_archive', 'INSERT,UPDATE,DELETE')") == "f", "backup role can write archive")
    snapshot = dump("preaudit_restore")
    stop(forward)

    restore("partial_restore", snapshot)
    registry_query = (
        "SELECT to_jsonb(p) FROM hibi.shopping_catalog_publications p ORDER BY revision; "
        "SELECT to_jsonb(f) FROM hibi.shopping_catalog_files f ORDER BY revision, path;"
    )
    intact = sql("partial_restore", registry_query)
    sql("partial_restore", "UPDATE hibi.shopping_catalog_publications SET lookup = NULL WHERE revision = 1; "
        "DELETE FROM hibi.shopping_catalog_files WHERE revision = 1 AND path = 'products.json'; "
        "UPDATE hibi.shopping_catalog_files SET media_type = 'image/svg+xml' "
        "WHERE revision = 1 AND path = 'locales/en.json';")
    conflicting = sql("partial_restore", registry_query)
    backend(candidate, "partial_restore", ready=False)
    require(sql("partial_restore", registry_query) == conflicting, "conflict committed a partial repair")
    sql("partial_restore", "UPDATE hibi.shopping_catalog_files SET media_type = 'application/json' "
        "WHERE revision = 1 AND path = 'locales/en.json';")
    repaired, repaired_port = backend(candidate, "partial_restore")
    repaired_body, _ = catalog(edge(release_rule, repaired_port), 1)
    require(repaired_body == original and sql("partial_restore", registry_query) == intact,
            "partial recovery changed the manifest or did not restore the exact registry and lookup")
    require(sql("partial_restore", history) == preserved, "partial recovery changed the Shopping archive")
    stop(repaired)
    print("PASS: partial restore repaired missing file and lookup; conflict rejected atomically; archive preserved")

    second, second_port = backend(image2, "preaudit_restore")
    request(edge(fence_rule, second_port), "GET", MANIFEST, 404, edge=True)
    second_edge = edge(release_rule, second_port)
    second_body, newer = catalog(second_edge, 2)
    require(second_body == (predecessor2 / "2.json").read_bytes(), "revision 2 differs from its image")
    old_hashes = {file["sha256"] for file in initial["files"]}
    retained = next(file["sha256"] for file in newer["files"] if file["sha256"] not in old_hashes)
    old_lookups = "SELECT jsonb_agg(lookup ORDER BY revision) FROM hibi.shopping_catalog_publications WHERE revision <= 2"
    published_lookups = sql("preaudit_restore", old_lookups)
    stop(second)

    restore("catalog_restore", snapshot)
    require(sql("catalog_restore", "SELECT max(revision) FROM hibi.shopping_catalog_publications") == "1",
            "expected a database snapshot from before revision 2")
    # With the database restored to 1, the release still requires the actual revision 2
    # predecessor package. An absent predecessor must not authorize a new package.
    package3 = work / "image3" / "package"
    pack(bundle3, work / "rejected", work / "no-predecessor", ok=False)
    require(sql("catalog_restore", "SELECT max(revision) FROM hibi.shopping_catalog_publications") == "1",
            "failed release changed registry")
    pack(bundle3, package3, predecessor2)
    image3 = variant_image(work, package3, local_base, stack)
    recovery, recovery_port = backend(image3, "catalog_restore")
    request(edge(fence_rule, recovery_port), "GET", MANIFEST, 404, edge=True)
    recovery_edge = edge(release_rule, recovery_port)
    _, restored = catalog(recovery_edge, 3)
    require(restored["files"] == initial["files"], "content rollback did not restore the old bytes")
    require(sql("catalog_restore", LEDGER) == "1,2,3,4,5" and sql("catalog_restore", history) == preserved,
            "restored ledger or archive changed")
    registered = sql("catalog_restore", "SELECT manifest_digest FROM hibi.shopping_catalog_publications ORDER BY revision").splitlines()
    require(registered == [hashlib.sha256((package3 / "manifests" / f"{n}.json").read_bytes()).hexdigest()
                           for n in (1, 2, 3)], "historical registry changed during recovery")
    require(sql("catalog_restore", "SELECT count(*) FROM hibi.shopping_catalog_publications WHERE lookup IS NOT NULL")
            == "3" and sql("catalog_restore", old_lookups) == published_lookups, "restored audit lookup changed")
    backend(OLD_IMAGE, "catalog_restore", ready=False)
    _, _, asset = request(recovery_edge, "GET", FILES + retained, 200, edge=True)
    require(hashlib.sha256(asset).hexdigest() == retained, "revision 2 asset lost after recovery")
    stop(recovery)
    print("PASS: revision 1 -> 2 -> restore older database -> 3; exact archive, registry, lookup and retained assets")
    print(f"Candidate image: {candidate}; fixture successor: {image2}; fixture recovery: {image3}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--render-only", action="store_true")
    parser.add_argument("--candidate-image", help="local image ID of the verified revision 1 catalog image")
    args = parser.parse_args()
    if not args.render_only and not re.fullmatch(r"sha256:[0-9a-f]{64}", args.candidate_image or ""):
        parser.error("provide the locally built revision 1 image by full ID with --candidate-image")
    try:
        with tempfile.TemporaryDirectory(prefix="hibi-catalog-rehearsal-") as scratch, ExitStack() as stack:
            if args.render_only:
                rules(Path(scratch))
                print("PASS: packaged release and maintenance render without catalog storage; historical fixture still isolated")
            else:
                rehearsal(Path(scratch), stack, args.candidate_image)
    except (RuntimeError, OSError, subprocess.TimeoutExpired, KeyError, ValueError) as error:
        # Never print exception details from HTTP, database, issuance, or process calls.
        parser.exit(1, f"FAIL: {error if type(error) is RuntimeError else type(error).__name__}\n")


if __name__ == "__main__":
    main()
