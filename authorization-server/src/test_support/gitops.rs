//! Offline render rehearsal: steady-state Rust, digest-only promotion, and rollback.

use std::{
    collections::{BTreeMap, BTreeSet},
    env, fs,
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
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
const RUST_FILE: &str = "redis-auth-rust.sops.yaml";
const OPERATIONS_FILE: &str = "redis-operations-auth.sops.yaml";
const IDENTITY: &str = "authorization-server-secrets";
const RUST: &str = "redis-auth-rust";
const OPERATIONS: &str = "redis-operations-auth";
const IDENTITY_KEYS: &[&str] = &["jwt-private-key.pem"];
const LEGACY_USERNAME: &str = "AUTH_LOCAL_LOGIN_USERNAME";
const LEGACY_HASH: &str = "AUTH_LOCAL_LOGIN_PASSWORD_HASH";
const ADMIN_HASH: &str = "AUTH_PASSWORD_HASH_ADMIN";
const MEMBER_HASH: &str = "AUTH_PASSWORD_HASH_MEMBER";
const FIXTURE_ADMIN: &str = "admin@example.test";
const PROBE_KEY: &str = "PROBE_PASSWORD";
const EXPORTER_KEY: &str = "EXPORTER_PASSWORD";
const OPERATIONS_KEYS: &[&str] = &[PROBE_KEY, EXPORTER_KEY];
const PROBE_USER: &str = "authorization-state-probe";
const EXPORTER_USER: &str = "authorization-state-exporter";
const IMAGE: &str = "ghcr.io/dmgiangi/calcifer-authorization-server";
const FIXTURE_DIGEST: &str =
    "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const REDIS_KEYS: [&str; 2] = ["AUTH_STATE_REDIS_USERNAME", "AUTH_STATE_REDIS_PASSWORD"];
const NAMESPACE_KEY: &str = "AUTH_STATE_REDIS_NAMESPACE";
const RUST_NAMESPACE: &str = "auth-rust";
const RUST_ACL: &str = "user $REDIS_RUST_USERNAME on >$REDIS_RUST_PASSWORD ~auth-rust:* +auth +eval +get +set +exists +del";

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
            RUST_FILE,
        ],
        patches: &[CONFIG_PATCH, IMAGE_PATCH],
        catalog: false,
    },
    Layout {
        dir: REDIS,
        resources: &["redis.yaml", RUST_FILE, OPERATIONS_FILE],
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
                IDENTITY_FILE => save(&target.join(file), &[stub(IDENTITY, IDENTITY_KEYS)]),
                RUST_FILE => save(&target.join(file), &[stub(RUST, &REDIS_KEYS)]),
                OPERATIONS_FILE => save(&target.join(file), &[stub(OPERATIONS, OPERATIONS_KEYS)]),
                _ if file.ends_with(".sops.yaml") => panic!("missing synthetic Secret stub"),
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

fn secret_env(name: &str, secret_name: &str, entry: &str) -> Value {
    yaml(json!({"name": name, "valueFrom": {"secretKeyRef": {"name": secret_name, "key": entry}}}))
}

fn assert_env(container: &Value, expected: Value) {
    let name = text(&expected, "name");
    let mut matches = container["env"]
        .as_sequence()
        .expect("missing container environment")
        .iter()
        .filter(|entry| entry["name"].as_str() == Some(name));
    assert!(
        matches.next() == Some(&expected) && matches.next().is_none(),
        "{}: unexpected environment entry for {name}",
        text(container, "name")
    );
}

fn assert_stubs(objects: &Objects, label: &str, expected: &[(&str, &[&str])]) {
    let count = objects
        .keys()
        .filter(|(kind, _, _)| kind == "Secret")
        .count();
    assert!(
        count == expected.len()
            && expected.iter().all(|(name, keys)| {
                objects.get(&key("Secret", name)) == Some(&stub(name, keys))
            }),
        "{label}: expected only the allowlisted synthetic Secret stubs"
    );
}

fn assert_redis_policy(redis: &Value) {
    let container = workload(redis);
    let script = container["args"][0]
        .as_str()
        .expect("missing Redis ACL script");
    let user_rules: Vec<_> = script
        .lines()
        .filter(|line| line.starts_with("user "))
        .collect();
    assert!(
        user_rules.len() == 4
            && user_rules.contains(&"user default off")
            && user_rules.contains(&RUST_ACL),
        "expected only the scoped Rust and operations users with default disabled"
    );
    for (name, entry) in ["REDIS_RUST_USERNAME", "REDIS_RUST_PASSWORD"]
        .into_iter()
        .zip(REDIS_KEYS)
    {
        assert_env(container, secret_env(name, RUST, entry));
    }
    for (user, name, entry) in [
        (PROBE_USER, "REDISCLI_AUTH", PROBE_KEY),
        (EXPORTER_USER, "REDIS_EXPORTER_PASSWORD", EXPORTER_KEY),
    ] {
        let prefix = format!("user {user} ");
        let mut rules = script.lines().filter_map(|line| line.strip_prefix(&prefix));
        let credential = format!("on >${name} ");
        assert!(
            rules.next().is_some_and(|line| {
                line.strip_prefix(&credential).is_some_and(|permissions| {
                    permissions.split_whitespace().all(|rule| {
                        !rule.contains('~')
                            && !rule
                                .trim_matches(['(', ')'])
                                .eq_ignore_ascii_case("allkeys")
                    })
                })
            }) && rules.next().is_none(),
            "expected {user} ACL with its own credential and no keyspace access"
        );
        assert_env(container, secret_env(name, OPERATIONS, entry));
    }
    let exporter = redis["spec"]["template"]["spec"]["containers"]
        .as_sequence()
        .expect("missing Redis containers")
        .iter()
        .find(|container| container["name"].as_str() == Some("redis-exporter"))
        .expect("missing Redis exporter");
    assert_env(
        exporter,
        yaml(json!({"name": "REDIS_USER", "value": EXPORTER_USER})),
    );
    assert_env(
        exporter,
        secret_env("REDIS_PASSWORD", OPERATIONS, EXPORTER_KEY),
    );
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

    let baseline = render(&work, "baseline");
    let deployment = key("Deployment", "authorization-server");
    let config = key("ConfigMap", "authorization-server-config");
    let redis = key("StatefulSet", "authorization-state-redis");
    let mut baseline_digest = None;
    for (role, _, state_role) in OVERLAYS {
        let app = workload(&baseline[role][&deployment]);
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
        let settings = &baseline[role][&config]["data"];
        assert!(
            text(settings, NAMESPACE_KEY) == RUST_NAMESPACE
                && text(settings, "AUTH_STATE_ENABLED") == "true"
                && text(settings, "AUTH_STATE_ROLE") == state_role,
            "{role}: expected steady-state Rust settings"
        );
        for entry in REDIS_KEYS {
            assert_env(app, secret_env(entry, RUST, entry));
        }
    }
    assert_stubs(&baseline["cloud"], "cloud", &[(IDENTITY, IDENTITY_KEYS)]);
    assert_stubs(
        &baseline["home"],
        "home",
        &[(IDENTITY, IDENTITY_KEYS), (RUST, &REDIS_KEYS)],
    );
    assert_stubs(
        &baseline["redis"],
        "redis",
        &[(RUST, &REDIS_KEYS), (OPERATIONS, OPERATIONS_KEYS)],
    );
    assert_redis_policy(&baseline["redis"][&redis]);
    assert!(
        baseline_digest.is_some_and(|baseline| baseline != digest),
        "candidate digest equals the baseline digest"
    );

    let candidate_image = format!("{IMAGE}@{digest}");
    let mut expected = baseline.clone();
    let originals = OVERLAYS.map(|(role, relative, _)| {
        let path = work.join(relative).join(IMAGE_PATCH);
        let original = read(&path);
        let mut patch = parse(&original);
        workload_mut(&mut patch)["image"] = string(&candidate_image);
        save(&path, &[patch]);

        let objects = expected.get_mut(role).unwrap();
        workload_mut(objects.get_mut(&deployment).unwrap())["image"] = string(&candidate_image);
        (path, original)
    });
    assert!(
        render(&work, "candidate") == expected,
        "promotion must change only the authorization image digest on both overlays"
    );

    for (path, original) in originals {
        fs::write(path, original).expect("could not restore a scratch image patch");
    }
    assert!(
        render(&work, "reverted") == baseline,
        "revert must restore the complete steady-state render"
    );
    rehearse_local_password_transition(&work, &candidate_image);
}

fn check_password_profile(
    objects: &Objects,
    administrator_groups: &BTreeSet<String>,
    admin_password: &str,
    member_password: Option<&str>,
    rollback_image: Option<&str>,
) {
    let deployment = workload(&objects[&key("Deployment", "authorization-server")]);
    let config_ref = &deployment["envFrom"][0]["configMapRef"];
    let secret_ref = &deployment["envFrom"][1]["secretRef"];
    let settings = &objects[&key("ConfigMap", text(config_ref, "name"))]["data"];
    let hashes = &objects[&key("Secret", text(secret_ref, "name"))]["stringData"];
    let mount =
        &objects[&key("Deployment", "authorization-server")]["spec"]["template"]["spec"]["volumes"];
    let catalog_ref = mount
        .as_sequence()
        .unwrap()
        .iter()
        .find_map(|volume| {
            volume["configMap"]["name"]
                .as_str()
                .filter(|name| name.starts_with("authorization-server-clients-"))
        })
        .expect("expected a generated identity mount");
    let catalog = text(
        &objects[&key("ConfigMap", catalog_ref)]["data"],
        "clients.yaml",
    );
    let mut env: Vec<_> = settings
        .as_mapping()
        .unwrap()
        .iter()
        .chain(hashes.as_mapping().unwrap())
        .filter_map(|(key, value)| Some((key.as_str()?, value.as_str()?)))
        .collect();
    env.extend([
        ("HOME_ASSISTANT_OIDC_CLIENT_SECRET", "fixture-client"),
        ("HOMEPAGE_OIDC_CLIENT_SECRET", "fixture-client"),
        ("ZIGBEE2MQTT_OIDC_CLIENT_SECRET", "fixture-client"),
        ("AUTH_STATE_REDIS_USERNAME", "fixture-redis-user"),
        ("AUTH_STATE_REDIS_PASSWORD", "fixture-redis-value"),
    ]);
    if let Some(image) = rollback_image {
        check_rollback_image(image, catalog, &env, member_password.is_none());
    }
    let config = super::fixture(catalog, &env);
    let local = config
        .local_login
        .as_ref()
        .expect("local login remains enabled");
    let admin = local
        .credential(FIXTURE_ADMIN)
        .expect("administrator binding is preserved");
    assert_eq!(admin.subject, "user:admin");
    assert_eq!(&config.users["administrator"].groups, administrator_groups);
    assert!(config.users["administrator"].groups.contains("admin"));
    assert!(
        config.users["administrator"]
            .authentication_methods
            .contains("google")
    );
    assert_eq!(
        config.users["administrator"].email.as_deref(),
        Some(FIXTURE_ADMIN)
    );
    assert!(crate::login::verify_password(
        &admin.password_hash,
        admin_password
    ));
    if let Some(password) = member_password {
        assert!(settings.get(LEGACY_USERNAME).is_none() && hashes.get(LEGACY_HASH).is_none());
        let member = local
            .credential("fixture-member")
            .expect("member binding is present");
        assert_eq!(member.subject, "user:member");
        assert!(crate::login::verify_password(
            &member.password_hash,
            password
        ));
    } else {
        assert!(local.credential("fixture-member").is_none() && hashes.get(ADMIN_HASH).is_none());
    }
}

fn check_rollback_image(image: &str, catalog: &str, env: &[(&str, &str)], legacy: bool) {
    use std::io::Write;

    let digest = image
        .strip_prefix(IMAGE)
        .and_then(|rest| rest.strip_prefix('@'));
    assert!(
        digest.is_some_and(valid_digest),
        "use a preloaded immutable Rust image for AUTH_LOCAL_ROLLBACK_IMAGE"
    );
    let scratch = TempDir::new();
    let catalog_path = scratch.path().join("catalog.yaml");
    let signing_key = scratch.path().join("fixture.pem");
    fs::write(&catalog_path, catalog).unwrap();
    fs::write(&signing_key, crate::keys::fixture_pem()).unwrap();
    for file in [&catalog_path, &signing_key] {
        fs::set_permissions(file, fs::Permissions::from_mode(0o444)).unwrap();
    }
    let env_path = scratch.path().join("env");
    let mut inputs = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&env_path)
        .unwrap();
    for (key, value) in env.iter().copied().chain([
        ("GOOGLE_CLIENT_ID", "fixture-google"),
        ("GOOGLE_CLIENT_SECRET", "fixture-google-value"),
        ("GRAFANA_OIDC_CLIENT_SECRET", "fixture-grafana-value"),
        ("GRAFANA_API_CLIENT_SECRET", "fixture-machine-value"),
    ]) {
        writeln!(inputs, "{key}={value}").unwrap();
    }
    drop(inputs);
    let status = Command::new("timeout")
        .args(["--kill-after=2s", "20s", "docker", "--host", "unix:///var/run/docker.sock", "run", "--rm",
            "--pull=never", "--platform=linux/amd64", "--network=none", "--log-driver=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--entrypoint=/usr/local/bin/calcifer-authorization-server"])
        .env_remove("DOCKER_CONTEXT")
        .arg("--env-file").arg(env_path)
        .arg("--mount").arg(format!("type=bind,src={},dst=/etc/calcifer/identity/clients.yaml,readonly", catalog_path.display()))
        .arg("--mount").arg(format!("type=bind,src={},dst=/var/run/secrets/authorization-server/jwt-private-key.pem,readonly", signing_key.display()))
        .args([image, "--check-config"])
        .stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).status()
        .expect("could not run offline rollback image check");
    assert_eq!(
        status.code(),
        Some(if legacy { 0 } else { 1 }),
        "rollback image must accept legacy config and reject the per-user catalog"
    );
}

fn rehearse_local_password_transition(work: &Path, candidate_image: &str) {
    let rollback_image = match env::var("AUTH_LOCAL_ROLLBACK_IMAGE") {
        Ok(image) => Some(image),
        Err(env::VarError::NotPresent) => None,
        Err(env::VarError::NotUnicode(_)) => panic!("AUTH_LOCAL_ROLLBACK_IMAGE must be valid text"),
    };
    let admin_password = crate::browser_sessions::random().unwrap();
    let member_password = crate::browser_sessions::random().unwrap();
    let admin_hash = bcrypt::hash(&admin_password, 4).unwrap();
    let member_hash = crate::config::tests::fixture_argon_hash(member_password.as_bytes());
    let catalog_path = work.join(BASE).join("clients.yaml");
    let mut catalog = parse(&read(&catalog_path));
    let administrator_groups =
        yaml_serde::from_value(catalog["identity"]["users"]["administrator"]["groups"].clone())
            .expect("expected administrator groups in the original catalog");
    let baseline_email = text(&catalog["identity"]["users"]["administrator"], "email").to_owned();
    catalog["identity"]["users"]["administrator"]["email"] = string(FIXTURE_ADMIN);
    fs::write(&catalog_path, yaml_serde::to_string(&catalog).unwrap()).unwrap();
    for (_, dir, _) in OVERLAYS {
        let path = work.join(dir).join(CONFIG_PATCH);
        let mut patch = parse(&read(&path));
        if let Some(name) = patch["data"][LEGACY_USERNAME].as_str() {
            assert!(
                name.eq_ignore_ascii_case(&baseline_email),
                "legacy profile must select the administrator"
            );
            patch["data"][LEGACY_USERNAME] = string(FIXTURE_ADMIN);
        }
        save(&path, &[patch]);
        let mut secret = stub(IDENTITY, IDENTITY_KEYS);
        secret["stringData"][LEGACY_HASH] = string(&admin_hash);
        save(&work.join(dir).join(IDENTITY_FILE), &[secret]);
    }
    let legacy = render(work, "local-password legacy");
    if let Some(image) = rollback_image.as_deref() {
        for (role, _, _) in OVERLAYS {
            let app = workload(&legacy[role][&key("Deployment", "authorization-server")]);
            assert!(
                image == text(app, "image"),
                "AUTH_LOCAL_ROLLBACK_IMAGE must match the exact pinned {role} baseline"
            );
        }
    }
    for (role, _, _) in OVERLAYS {
        check_password_profile(
            &legacy[role],
            &administrator_groups,
            &admin_password,
            None,
            rollback_image.as_deref(),
        );
    }
    let legacy_catalog = read(&catalog_path);
    let mut restore = Vec::new();
    for (_, dir, _) in OVERLAYS {
        let path = work.join(dir).join(IMAGE_PATCH);
        let original = read(&path);
        let mut patch = parse(&original);
        workload_mut(&mut patch)["image"] = string(candidate_image);
        save(&path, &[patch]);
        restore.push((path, original));
    }
    let image_only = render(work, "local-password image only");
    for (role, _, _) in OVERLAYS {
        check_password_profile(
            &image_only[role],
            &administrator_groups,
            &admin_password,
            None,
            None,
        );
    }
    let identity = &mut catalog["identity"];
    identity["groups"]
        .as_sequence_mut()
        .unwrap()
        .push(string("member"));
    identity["users"]["administrator"]["local-username"] = string(FIXTURE_ADMIN);
    identity["users"]["administrator"]["password-hash-env"] = string(ADMIN_HASH);
    identity["users"]["member"] = yaml(
        json!({"canonical-subject": "user:member", "groups": ["member"],
        "local-username": "fixture-member", "authentication-methods": ["password"], "password-hash-env": MEMBER_HASH}),
    );
    fs::write(&catalog_path, yaml_serde::to_string(&catalog).unwrap()).unwrap();
    for (_, dir, _) in OVERLAYS {
        let path = work.join(dir).join(CONFIG_PATCH);
        let original = read(&path);
        let mut patch = parse(&original);
        patch["data"]
            .as_mapping_mut()
            .unwrap()
            .remove(string(LEGACY_USERNAME));
        save(&path, &[patch]);
        restore.push((path, original));
        let path = work.join(dir).join(IDENTITY_FILE);
        let original = read(&path);
        let mut secret = stub(IDENTITY, IDENTITY_KEYS);
        secret["stringData"][ADMIN_HASH] = string(&admin_hash);
        secret["stringData"][MEMBER_HASH] = string(&member_hash);
        save(&path, &[secret]);
        restore.push((path, original));
    }
    let per_user = render(work, "local-password per-user");
    for (role, _, _) in OVERLAYS {
        assert_eq!(
            text(
                workload(&per_user[role][&key("Deployment", "authorization-server")]),
                "image"
            ),
            candidate_image
        );
        check_password_profile(
            &per_user[role],
            &administrator_groups,
            &admin_password,
            Some(&member_password),
            rollback_image.as_deref(),
        );
    }
    fs::write(catalog_path, legacy_catalog).unwrap();
    for (path, original) in restore {
        fs::write(path, original).unwrap();
    }
    let rolled_back = render(work, "local-password rollback");
    assert!(
        rolled_back == legacy,
        "both profiles must restore the matched legacy image, catalog and Secret inputs"
    );
    for (role, _, _) in OVERLAYS {
        check_password_profile(
            &rolled_back[role],
            &administrator_groups,
            &admin_password,
            None,
            rollback_image.as_deref(),
        );
    }
}
