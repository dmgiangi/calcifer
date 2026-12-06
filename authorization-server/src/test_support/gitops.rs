//! Offline render rehearsal: baseline, Redis staging, cutover, and rollback.

use std::{
    collections::BTreeMap,
    env, fs,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

use serde::Deserialize;
use serde_json::json;
use yaml_serde::Value;

use super::TempDir;

const BASE: &str = "clusters/apps/authorization-server/base";
const CLOUD: &str = "clusters/apps/authorization-server/overlays/cloud";
const HOME: &str = "clusters/apps/authorization-server/overlays/home";
const REDIS: &str = "clusters/calcifer-cloud/apps/authorization-state";
const OVERLAYS: [(&str, &str, &str); 2] = [("cloud", CLOUD, "CLOUD"), ("home", HOME, "HOME")];
const KUSTOMIZATION: &str = "kustomization.yaml";
const CONFIG_PATCH: &str = "config-patch.yaml";
const IMAGE_PATCH: &str = "image-patch.yaml";
const IDENTITY_FILE: &str = "authorization-server-secrets.sops.yaml";
const LEGACY_FILE: &str = "redis-auth.sops.yaml";
const RUST_FILE: &str = "redis-auth-rust.render-only.yaml";
const IDENTITY: &str = "authorization-server-secrets";
const LEGACY: &str = "redis-auth";
const RUST: &str = "redis-auth-rust";
const IMAGE: &str = "ghcr.io/dmgiangi/calcifer-authorization-server";
const FIXTURE_DIGEST: &str =
    "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const REDIS_KEYS: [&str; 2] = ["AUTH_STATE_REDIS_USERNAME", "AUTH_STATE_REDIS_PASSWORD"];
const NAMESPACE_KEY: &str = "AUTH_STATE_REDIS_NAMESPACE";
const RUST_NAMESPACE: &str = "auth-rust";
const RUST_ACL: &str = "user $REDIS_RUST_USERNAME on >$REDIS_RUST_PASSWORD ~auth-rust:* +auth +eval +get +set +exists +del\n";

struct Layout {
    dir: &'static str,
    resources: &'static [&'static str],
    patches: &'static [&'static str],
    catalog: bool,
}

// The entire input graph is enumerated. No source path is discovered from YAML.
const LAYOUTS: [Layout; 4] = [
    Layout {
        dir: BASE,
        resources: &[
            "serviceaccount.yaml",
            "configmap.yaml",
            "deployment.yaml",
            "service.yaml",
            "networkpolicy.yaml",
            "security-middlewares.yaml",
        ],
        patches: &[],
        catalog: true,
    },
    Layout {
        dir: CLOUD,
        resources: &[
            "../../base",
            "ingressroute.yaml",
            "certificate.yaml",
            IDENTITY_FILE,
        ],
        patches: &[CONFIG_PATCH, IMAGE_PATCH, "probe-patch.yaml"],
        catalog: false,
    },
    Layout {
        dir: HOME,
        resources: &[
            "namespace.yaml",
            "../../base",
            "ingressroute.yaml",
            "certificate.yaml",
            IDENTITY_FILE,
            LEGACY_FILE,
        ],
        patches: &[CONFIG_PATCH, IMAGE_PATCH],
        catalog: false,
    },
    Layout {
        dir: REDIS,
        resources: &["redis.yaml", LEGACY_FILE],
        patches: &[],
        catalog: false,
    },
];

type ResourceKey = (String, Option<String>, String);
type Objects = BTreeMap<ResourceKey, Value>;
type Renders = BTreeMap<&'static str, Objects>;

fn string(value: &str) -> Value {
    Value::String(value.to_owned())
}

fn yaml(value: serde_json::Value) -> Value {
    yaml_serde::to_value(value).expect("could not construct synthetic YAML")
}

fn parse(bytes: &[u8]) -> Value {
    yaml_serde::from_slice(bytes)
        .unwrap_or_else(|_| panic!("could not parse an allowlisted YAML input"))
}

fn read(path: &Path) -> Vec<u8> {
    fs::read(path).unwrap_or_else(|_| panic!("could not read {}", path.display()))
}

fn documents(bytes: &[u8]) -> impl Iterator<Item = Value> {
    yaml_serde::Deserializer::from_slice(bytes).map(|doc| {
        Value::deserialize(doc).unwrap_or_else(|_| panic!("could not parse a YAML document"))
    })
}

fn save(path: &Path, docs: &[Value]) {
    let mut contents = String::new();
    for doc in docs {
        contents.push_str("---\n");
        contents.push_str(
            &yaml_serde::to_string(doc).unwrap_or_else(|_| panic!("could not encode scratch YAML")),
        );
    }
    fs::write(path, contents).expect("could not write scratch YAML");
}

fn source(root: &Path, dir: &str, file: &str) -> PathBuf {
    let path = root.join(dir).join(file);
    assert!(
        path.canonicalize().ok().as_ref() == Some(&path) && path.is_file(),
        "expected a regular allowlisted source at {dir}/{file}"
    );
    path
}

fn stub(name: &str, keys: &[&str]) -> Value {
    let entries: BTreeMap<_, _> = keys.iter().map(|key| (*key, "")).collect();
    yaml(json!({
        "apiVersion": "v1", "kind": "Secret", "type": "Opaque",
        "metadata": {"name": name, "namespace": "authorization"},
        "stringData": entries,
    }))
}

fn snapshot(root: &Path, work: &Path) {
    for layout in LAYOUTS {
        let mut expected = yaml(json!({
            "apiVersion": "kustomize.config.k8s.io/v1beta1", "kind": "Kustomization",
            "resources": layout.resources,
        }));
        if !layout.patches.is_empty() {
            expected["patches"] = Value::Sequence(
                layout
                    .patches
                    .iter()
                    .map(|path| yaml(json!({"path": path})))
                    .collect(),
            );
        }
        if layout.catalog {
            expected["configMapGenerator"] = yaml(json!([{
                "name": "authorization-server-clients", "namespace": "authorization", "files": ["clients.yaml"],
            }]));
        }
        let actual = parse(&read(&source(root, layout.dir, KUSTOMIZATION)));
        assert!(
            actual == expected,
            "allowlist drift in {}/{KUSTOMIZATION}",
            layout.dir
        );
        let target = work.join(layout.dir);
        fs::create_dir_all(&target).expect("could not create scratch layout");
        save(&target.join(KUSTOMIZATION), &[expected]);
        let catalog = layout.catalog.then_some("clients.yaml");
        for file in layout
            .resources
            .iter()
            .chain(layout.patches)
            .copied()
            .chain(catalog)
        {
            match file {
                "../../base" => (),
                // Do not even open or resolve the checkout's SOPS files.
                IDENTITY_FILE => save(
                    &target.join(file),
                    &[stub(IDENTITY, &["jwt-private-key.pem"])],
                ),
                LEGACY_FILE => save(&target.join(file), &[stub(LEGACY, &REDIS_KEYS)]),
                _ => {
                    fs::copy(source(root, layout.dir, file), target.join(file))
                        .expect("could not copy an allowlisted public input");
                }
            }
        }
    }
}

fn key(kind: &str, name: &str) -> ResourceKey {
    (
        kind.to_owned(),
        Some("authorization".to_owned()),
        name.to_owned(),
    )
}

fn text<'a>(value: &'a Value, field: &str) -> &'a str {
    value[field]
        .as_str()
        .unwrap_or_else(|| panic!("expected a string field: {field}"))
}

fn render(work: &Path, phase: &str) -> Renders {
    let output = work.join("rendered.yaml");
    [("cloud", CLOUD), ("home", HOME), ("redis", REDIS)]
        .into_iter()
        .map(|(label, dir)| {
            let mut child = Command::new("kubectl")
                .args([
                    "kustomize",
                    "--enable-alpha-plugins=false",
                    "--enable-helm=false",
                    "--load-restrictor=LoadRestrictionsRootOnly",
                ])
                .arg(work.join(dir))
                .current_dir(work)
                .env("KUBECONFIG", work.join("no-kubeconfig"))
                .stdin(Stdio::null())
                .stdout(fs::File::create(&output).expect("could not create scratch render output"))
                .stderr(Stdio::null())
                .spawn()
                .expect("kubectl is required for local rendering");
            let deadline = Instant::now() + Duration::from_secs(20);
            loop {
                match child.try_wait() {
                    Ok(Some(status)) => {
                        assert!(
                            status.success(),
                            "{phase}/{label}: kubectl kustomize failed"
                        );
                        break;
                    }
                    Ok(None) if Instant::now() < deadline => {
                        thread::sleep(Duration::from_millis(25))
                    }
                    _ => {
                        let _ = child.kill();
                        let _ = child.wait();
                        panic!("{phase}/{label}: kubectl kustomize did not finish");
                    }
                }
            }
            let mut objects = Objects::new();
            for obj in documents(&read(&output)) {
                let metadata = &obj["metadata"];
                let namespace = metadata
                    .get("namespace")
                    .map(|_| text(metadata, "namespace").to_owned());
                let identity = (
                    text(&obj, "kind").to_owned(),
                    namespace,
                    text(metadata, "name").to_owned(),
                );
                assert!(
                    objects.insert(identity, obj).is_none(),
                    "{phase}/{label}: duplicate rendered resource"
                );
            }
            (label, objects)
        })
        .collect()
}

fn workload(object: &Value) -> &Value {
    &object["spec"]["template"]["spec"]["containers"][0]
}

fn workload_mut(object: &mut Value) -> &mut Value {
    &mut object["spec"]["template"]["spec"]["containers"][0]
}

fn redis_env(name: &str, secret: &str, entry: &str) -> Value {
    yaml(json!({"name": name, "valueFrom": {"secretKeyRef": {"name": secret, "key": entry}}}))
}

fn add_rust_acl(container: &mut Value) {
    let script = container["args"][0]
        .as_str()
        .expect("missing Redis ACL script");
    assert!(
        script.matches("\nEOF\n").count() == 1,
        "Redis ACL heredoc marker changed"
    );
    assert!(
        script
            .lines()
            .any(|line| line.starts_with("user $REDIS_USERNAME ") && line.contains(" ~auth:* ")),
        "legacy Redis ACL scope changed"
    );
    assert!(
        !script.contains("~auth-rust:*"),
        "baseline Redis already contains the Rust ACL"
    );
    container["args"][0] = string(&script.replace("\nEOF\n", &format!("\n{RUST_ACL}EOF\n")));
    let entries = container["env"]
        .as_sequence_mut()
        .expect("missing Redis environment");
    for (name, entry) in ["REDIS_RUST_USERNAME", "REDIS_RUST_PASSWORD"]
        .into_iter()
        .zip(REDIS_KEYS)
    {
        assert!(
            !entries.iter().any(|env| env["name"].as_str() == Some(name)),
            "baseline Redis already contains a Rust ACL variable"
        );
        entries.push(redis_env(name, RUST, entry));
    }
}

fn stage_redis(work: &Path) {
    for relative in [REDIS, HOME] {
        let target = work.join(relative);
        let path = target.join(KUSTOMIZATION);
        let mut layout = parse(&read(&path));
        layout["resources"]
            .as_sequence_mut()
            .expect("missing resources")
            .push(string(RUST_FILE));
        save(&path, &[layout]);
        save(&target.join(RUST_FILE), &[stub(RUST, &REDIS_KEYS)]);
    }
    let path = work.join(REDIS).join("redis.yaml");
    let mut docs: Vec<_> = documents(&read(&path)).collect();
    let redis = docs
        .iter_mut()
        .find(|obj| obj["kind"].as_str() == Some("StatefulSet"))
        .expect("missing Redis StatefulSet");
    add_rust_acl(workload_mut(redis));
    save(&path, &docs);
}

fn valid_digest(value: &str) -> bool {
    value.strip_prefix("sha256:").is_some_and(|hex| {
        hex.len() == 64
            && hex
                .bytes()
                .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    })
}

#[test]
#[ignore = "requires kubectl for offline Kustomize renders"]
fn gitops_rehearsal() {
    let digest = match env::var("AUTH_CANDIDATE_DIGEST") {
        Ok(digest) => digest,
        Err(env::VarError::NotPresent) => FIXTURE_DIGEST.to_owned(),
        Err(env::VarError::NotUnicode(_)) => panic!("AUTH_CANDIDATE_DIGEST must be valid text"),
    };
    assert!(
        valid_digest(&digest),
        "AUTH_CANDIDATE_DIGEST must be sha256: followed by 64 lowercase hex digits"
    );
    let root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .canonicalize()
        .expect("could not locate the checkout");
    let temp_root = env::temp_dir()
        .canonicalize()
        .expect("could not locate the system temporary directory");
    assert!(
        !temp_root.starts_with(&root),
        "scratch directory is inside the checkout"
    );
    let scratch = TempDir::new();
    let work = scratch
        .path()
        .canonicalize()
        .expect("could not locate scratch directory");
    snapshot(&root, &work);
    match env::var("AUTH_JAVA_BASELINE_DIGEST") {
        Ok(baseline) => {
            assert!(
                valid_digest(&baseline),
                "AUTH_JAVA_BASELINE_DIGEST must be sha256: followed by 64 lowercase hex digits"
            );
            for (_, relative, _) in OVERLAYS {
                let path = work.join(relative).join(IMAGE_PATCH);
                let mut patch = parse(&read(&path));
                workload_mut(&mut patch)["image"] = string(&format!("{IMAGE}@{baseline}"));
                save(&path, &[patch]);
            }
        }
        Err(env::VarError::NotPresent) => {}
        Err(env::VarError::NotUnicode(_)) => panic!("AUTH_JAVA_BASELINE_DIGEST must be valid text"),
    }

    let legacy = render(&work, "baseline");
    let deployment = key("Deployment", "authorization-server");
    let config = key("ConfigMap", "authorization-server-config");
    let redis = key("StatefulSet", "authorization-state-redis");
    let mut baseline_digest = None;
    for (role, _, state_role) in OVERLAYS {
        let app = workload(&legacy[role][&deployment]);
        let current = text(app, "image")
            .strip_prefix(IMAGE)
            .and_then(|reference| reference.strip_prefix('@'))
            .filter(|digest| valid_digest(digest))
            .expect("expected a pinned baseline authorization image");
        assert!(
            app["name"].as_str() == Some("authorization-server"),
            "{role}: expected authorization-server container"
        );
        assert!(
            baseline_digest
                .replace(current)
                .is_none_or(|previous| previous == current),
            "Cloud and Home baseline digests differ"
        );
        let settings = &legacy[role][&config]["data"];
        assert!(
            text(settings, NAMESPACE_KEY) == "auth"
                && text(settings, "AUTH_STATE_ENABLED") == "true"
                && text(settings, "AUTH_STATE_ROLE") == state_role,
            "{role}: expected baseline state settings"
        );
        let env = app["env"]
            .as_sequence()
            .expect("missing authorization environment");
        for entry in REDIS_KEYS {
            let mut matching = env.iter().filter(|var| var["name"].as_str() == Some(entry));
            assert!(
                matching.next() == Some(&redis_env(entry, LEGACY, entry))
                    && matching.next().is_none(),
                "{role}: expected baseline Redis Secret references"
            );
        }
        assert!(
            legacy[role][&key("Secret", IDENTITY)] == stub(IDENTITY, &["jwt-private-key.pem"]),
            "{role}: expected a synthetic identity Secret stub"
        );
    }
    assert!(
        baseline_digest.is_some_and(|baseline| baseline != digest),
        "candidate digest equals the baseline digest"
    );
    let candidate_image = format!("{IMAGE}@{digest}");

    stage_redis(&work);
    let staged = render(&work, "staged");
    let mut expected = legacy;
    for label in ["redis", "home"] {
        let objects = expected.get_mut(label).expect("missing staged overlay");
        assert!(
            objects[&key("Secret", LEGACY)] == stub(LEGACY, &REDIS_KEYS),
            "{label}: missing baseline Redis Secret stub"
        );
        assert!(
            objects
                .insert(key("Secret", RUST), stub(RUST, &REDIS_KEYS))
                .is_none(),
            "{label}: baseline unexpectedly contains the Rust Secret"
        );
    }
    add_rust_acl(workload_mut(
        expected.get_mut("redis").unwrap().get_mut(&redis).unwrap(),
    ));
    assert!(
        staged == expected,
        "staging changed more than the additive Redis ACL, variables, and Secret stubs"
    );

    let mut originals = Vec::new();
    for (_, relative, _) in OVERLAYS {
        for file in [CONFIG_PATCH, IMAGE_PATCH] {
            let path = work.join(relative).join(file);
            let original = read(&path);
            let mut patch = parse(&original);
            if file == CONFIG_PATCH {
                patch["data"][NAMESPACE_KEY] = string(RUST_NAMESPACE);
            } else {
                let app = workload_mut(&mut patch);
                app["image"] = string(&candidate_image);
                app["env"] = Value::Sequence(
                    REDIS_KEYS
                        .into_iter()
                        .map(|entry| redis_env(entry, RUST, entry))
                        .collect(),
                );
            }
            save(&path, &[patch]);
            originals.push((path, original));
        }
    }

    let candidate = render(&work, "candidate");
    for (role, _, _) in OVERLAYS {
        let objects = expected.get_mut(role).unwrap();
        objects.get_mut(&config).unwrap()["data"][NAMESPACE_KEY] = string(RUST_NAMESPACE);
        let app = workload_mut(objects.get_mut(&deployment).unwrap());
        app["image"] = string(&candidate_image);
        for entry in app["env"].as_sequence_mut().unwrap() {
            if entry["name"]
                .as_str()
                .is_some_and(|name| REDIS_KEYS.contains(&name))
            {
                entry["valueFrom"]["secretKeyRef"]["name"] = string(RUST);
            }
        }
    }
    assert!(
        candidate == expected,
        "cutover did not change exactly the expected digest, Redis namespace, and Secret refs on both overlays"
    );

    // Revert only the cutover patches. Redis staging remains in place.
    for (path, original) in originals {
        fs::write(path, original).expect("could not restore a scratch overlay patch");
    }
    assert!(
        render(&work, "reverted") == staged,
        "rollback did not restore both baseline overlays while preserving Redis staging"
    );
}
