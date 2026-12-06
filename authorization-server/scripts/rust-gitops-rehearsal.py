"""Render the Java baseline, Redis staging, Rust cutover, and Java rollback locally."""

import argparse
import copy
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

import yaml


ROOT = Path(__file__).resolve().parents[2]
APP = Path("clusters/apps/authorization-server")
REDIS = Path("clusters/calcifer-cloud/apps/authorization-state")
OVERLAYS = {role: APP / "overlays" / role for role in ("cloud", "home")}
KUSTOMIZATION = "kustomization.yaml"
IDENTITY_FILE = "authorization-server-secrets.sops.yaml"
LEGACY_FILE = "redis-auth.sops.yaml"
RUST_FILE = "redis-auth-rust.render-only.yaml"
IDENTITY = "authorization-server-secrets"
LEGACY = "redis-auth"
RUST = "redis-auth-rust"
IMAGE = "ghcr.io/dmgiangi/calcifer-authorization-server"
DIGEST = r"sha256:[0-9a-f]{64}"
FIXTURE_DIGEST = "sha256:" + "0123456789abcdef" * 4
REDIS_KEYS = ("AUTH_STATE_REDIS_USERNAME", "AUTH_STATE_REDIS_PASSWORD")
NAMESPACE_KEY = "AUTH_STATE_REDIS_NAMESPACE"
RUST_NAMESPACE = "auth-rust"
RUST_ACL = (
    "user $REDIS_RUST_USERNAME on >$REDIS_RUST_PASSWORD "
    "~auth-rust:* +auth +eval +get +set +exists +del\n"
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def kustomization(resources, **options):
    return {"apiVersion": "kustomize.config.k8s.io/v1beta1", "kind": "Kustomization",
            "resources": resources, **options}


def save(path, *documents):
    path.write_text(yaml.safe_dump_all(documents, sort_keys=False), encoding="utf-8")


def source(relative):
    path = ROOT / relative
    require(path.resolve() == path and path.is_file(), f"Expected a regular source file: {relative}")
    return path


def stub(name, keys):
    return {"apiVersion": "v1", "kind": "Secret", "type": "Opaque",
            "metadata": {"name": name, "namespace": "authorization"},
            "stringData": dict.fromkeys(keys, "")}


def snapshot(work):
    # Fail closed if the Kustomize graph changes, including any new or remote input.
    generator = {"name": "authorization-server-clients", "namespace": "authorization",
                 "files": ["clients.yaml"]}
    layouts = {
        APP / "base": kustomization([
            "serviceaccount.yaml", "configmap.yaml", "deployment.yaml", "service.yaml",
            "networkpolicy.yaml", "security-middlewares.yaml",
        ], configMapGenerator=[generator]),
        REDIS: kustomization(["redis.yaml", LEGACY_FILE]),
    }
    for role, path in OVERLAYS.items():
        resources = ["../../base", "ingressroute.yaml", "certificate.yaml", IDENTITY_FILE]
        patches = ["config-patch.yaml", "image-patch.yaml"]
        if role == "home":
            resources = ["namespace.yaml", *resources, LEGACY_FILE]
        else:
            patches.append("probe-patch.yaml")
        layouts[path] = kustomization(resources, patches=[{"path": item} for item in patches])

    substitutes = {IDENTITY_FILE: stub(IDENTITY, ["jwt-private-key.pem"]),
                   LEGACY_FILE: stub(LEGACY, REDIS_KEYS)}
    for relative, layout in layouts.items():
        target = work / relative
        target.mkdir(parents=True)
        config = source(relative / KUSTOMIZATION).read_bytes()
        require(yaml.safe_load(config) == layout, f"Allowlist drift: {relative / KUSTOMIZATION}")
        save(target / KUSTOMIZATION, layout)
        local = [item for item in layout["resources"] if item != "../../base"]
        local += [patch["path"] for patch in layout.get("patches", [])]
        local += [item for gen in layout.get("configMapGenerator", []) for item in gen["files"]]
        for filename in local:
            if filename in substitutes:
                save(target / filename, substitutes[filename])
            else:
                shutil.copyfile(source(relative / filename), target / filename)


def key(kind, name):
    return kind, "authorization", name


def render(work, phase):
    result = {}
    for label, path in {**OVERLAYS, "redis": REDIS}.items():
        try:
            rendered = subprocess.run(
                ["kubectl", "kustomize", str(work / path)], cwd=work,
                env={**os.environ, "KUBECONFIG": str(work / "no-kubeconfig")},
                check=True, capture_output=True, timeout=20,
            ).stdout
        except (OSError, subprocess.SubprocessError) as error:
            raise ValueError(f"{phase}/{label}: kubectl kustomize failed ({type(error).__name__})") from None
        objects = {}
        for obj in yaml.safe_load_all(rendered):
            metadata = obj["metadata"]
            identity = obj["kind"], metadata.get("namespace"), metadata["name"]
            require(identity not in objects, f"{phase}/{label}: duplicate resource {identity}")
            objects[identity] = obj
        result[label] = objects
    return result


def workload(obj):
    return obj["spec"]["template"]["spec"]["containers"][0]


def redis_env(name, secret, entry):
    return {"name": name, "valueFrom": {"secretKeyRef": {"name": secret, "key": entry}}}


def add_rust_acl(container):
    script = container["args"][0]
    require(script.count("\nEOF\n") == 1, "Redis ACL heredoc marker changed")
    require(any(line.startswith("user $REDIS_USERNAME ") and " ~auth:* " in line
                for line in script.splitlines()), "Legacy Java ACL scope changed")
    require("~auth-rust:*" not in script, "Legacy Redis already contains the Rust ACL")
    container["args"][0] = script.replace("\nEOF\n", f"\n{RUST_ACL}EOF\n")
    for suffix, entry in zip(("USERNAME", "PASSWORD"), REDIS_KEYS):
        container["env"].append(redis_env(f"REDIS_RUST_{suffix}", RUST, entry))


def stage_redis(work):
    for relative in (REDIS, OVERLAYS["home"]):
        target = work / relative
        manifest = target / KUSTOMIZATION
        layout = yaml.safe_load(manifest.read_bytes())
        layout["resources"].append(RUST_FILE)
        save(manifest, layout)
        save(target / RUST_FILE, stub(RUST, REDIS_KEYS))
    path = work / REDIS / "redis.yaml"
    documents = list(yaml.safe_load_all(path.read_bytes()))
    redis = next(obj for obj in documents if obj["kind"] == "StatefulSet")
    add_rust_acl(workload(redis))
    save(path, *documents)


def rehearse(work, digest):
    snapshot(work)
    legacy = render(work, "legacy")
    deployment = key("Deployment", "authorization-server")
    config = key("ConfigMap", "authorization-server-config")
    redis = key("StatefulSet", "authorization-state-redis")
    legacy_images = set()
    for role in OVERLAYS:
        app = workload(legacy[role][deployment])
        settings = legacy[role][config]["data"]
        require(app["name"] == "authorization-server" and
                re.fullmatch(rf"{re.escape(IMAGE)}@{DIGEST}", app["image"]),
                f"{role}: expected the pinned legacy image")
        legacy_images.add(app["image"])
        require(settings[NAMESPACE_KEY] == "auth" and settings["AUTH_STATE_ENABLED"] == "true" and
                settings["AUTH_STATE_ROLE"] == role.upper(), f"{role}: expected legacy state settings")
        env = {entry["name"]: entry for entry in app["env"]}
        require(all(env.get(entry) == redis_env(entry, LEGACY, entry) for entry in REDIS_KEYS),
                f"{role}: expected Java Secret refs")
    require(len(legacy_images) == 1, "Cloud and Home legacy digests differ")
    candidate_image = f"{IMAGE}@{digest}"
    require(candidate_image not in legacy_images, "Candidate digest equals the legacy digest")

    stage_redis(work)
    staged = render(work, "staged")
    expected = copy.deepcopy(legacy)
    for label in ("redis", "home"):
        require(expected[label][key("Secret", LEGACY)] == stub(LEGACY, REDIS_KEYS),
                f"{label}: missing Java Redis Secret stub")
        expected[label][key("Secret", RUST)] = stub(RUST, REDIS_KEYS)
    add_rust_acl(workload(expected["redis"][redis]))
    require(staged == expected, "Staging changed resources other than the additive Redis ACL and its Secrets")

    originals = {}
    for relative in OVERLAYS.values():
        for filename in ("config-patch.yaml", "image-patch.yaml"):
            path = work / relative / filename
            originals[path] = path.read_bytes()
            patch = yaml.safe_load(originals[path])
            if filename == "config-patch.yaml":
                patch["data"][NAMESPACE_KEY] = RUST_NAMESPACE
            else:
                workload(patch).update(
                    image=candidate_image, env=[redis_env(entry, RUST, entry) for entry in REDIS_KEYS],
                )
            save(path, patch)

    candidate = render(work, "candidate")
    for role in OVERLAYS:
        expected[role][config]["data"][NAMESPACE_KEY] = RUST_NAMESPACE
        app = workload(expected[role][deployment])
        app["image"] = candidate_image
        for entry in app["env"]:
            if entry["name"] in REDIS_KEYS:
                entry["valueFrom"]["secretKeyRef"]["name"] = RUST
    require(candidate == expected, "Cutover did not change exactly the expected image, namespace and Redis refs")

    # Revert the cutover only. Redis staging was separate and stays in place.
    for path, original in originals.items():
        path.write_bytes(original)
    require(render(work, "reverted") == staged, "Revert did not restore the staged Java render")
    print(f"PASS: both overlays render {digest}, {RUST_NAMESPACE}, and {RUST} during cutover")
    print(f"PASS: both overlays revert to {next(iter(legacy_images))}, auth, and {LEGACY}")
    print("PASS: Redis retains the Java ACL and both Secret references; no live state was checked")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--candidate-digest", default=FIXTURE_DIGEST,
                        help="sha256 manifest digest for the amd64 candidate (default: synthetic fixture)")
    args = parser.parse_args()
    if not re.fullmatch(DIGEST, args.candidate_digest):
        parser.error("--candidate-digest must be sha256: followed by 64 lowercase hex digits")
    try:
        with tempfile.TemporaryDirectory(prefix="auth-rust-render-", dir="/tmp") as path:
            work = Path(path).resolve()
            require(ROOT not in work.parents, "Scratch directory is inside the checkout")
            rehearse(work, args.candidate_digest)
    except (OSError, ValueError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
