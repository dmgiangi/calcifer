//! Smoke the exact preloaded runtime image without using cluster configuration.

use std::{
    fs,
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    time::Duration,
};

use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use openidconnect::reqwest::{Client, redirect::Policy};
use serde_json::{Value, json};

use super::TempDir;

const PLATFORM: &str = "linux/amd64";
const RUNTIME_USER: &str = "10001:10001";
const ISSUER: &str = "https://smoke.example.invalid";
const LIVENESS: &str = "/actuator/health/liveness";
const READINESS: &str = "/actuator/health/readiness";

fn command_stdout(command: &mut Command, operation: &str) -> Option<String> {
    // Do not expose command arguments, stderr, or unvalidated output on failure.
    let output = command
        .output()
        .unwrap_or_else(|_| panic!("could not start {operation}"));
    output
        .status
        .success()
        .then(|| String::from_utf8(output.stdout).ok())
        .flatten()
}

fn docker_stdout(args: &[&str]) -> Option<String> {
    command_stdout(Command::new("docker").args(args), "Docker")
}

fn lower_hex(value: &str, len: usize) -> bool {
    value.len() == len
        && value
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}

struct Container {
    cid_file: PathBuf,
}

impl Container {
    fn id(&self) -> Option<String> {
        let id = fs::read_to_string(&self.cid_file).ok()?;
        let id = id.trim();
        lower_hex(id, 64).then(|| id.to_owned())
    }
}

impl Drop for Container {
    fn drop(&mut self) {
        if let Some(id) = self.id() {
            // `--rm` removes the container on exit; also handle a failed start.
            let _ = Command::new("docker")
                .args(["rm", "--force", &id])
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();
        }
    }
}

fn fixture_files(path: &Path) -> (PathBuf, PathBuf, PathBuf) {
    let key = path.join("issuer.pem");
    assert!(
        Command::new("openssl")
            .args([
                "genpkey",
                "-algorithm",
                "RSA",
                "-pkeyopt",
                "rsa_keygen_bits:2048",
                "-out"
            ])
            .arg(&key)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .expect("OpenSSL is required to generate the runtime fixture")
            .success(),
        "could not generate the disposable RSA key"
    );
    let catalog = path.join("clients.yaml");
    fs::write(
        &catalog,
        "identity:\n  groups: [admin]\n  users:\n    smoke:\n      email: smoke@example.invalid\n      canonical-subject: user:smoke\n      authentication-methods: [google]\n      groups: [admin]\n",
    )
    .expect("could not write the synthetic identity catalog");
    // The scratch directory remains private; only the mounted files are readable by UID 10001.
    for file in [&key, &catalog] {
        fs::set_permissions(file, fs::Permissions::from_mode(0o444))
            .expect("could not make the fixture readable by the container user");
    }
    let env_file = path.join("env");
    fs::write(
        &env_file,
        format!(
            "AUTH_ISSUER={ISSUER}\nAUTH_STATE_ENABLED=false\nAUTH_LOCAL_LOGIN_ENABLED=false\n\
             GOOGLE_CLIENT_ID=runtime-smoke\nGOOGLE_CLIENT_SECRET=fixture-google\n\
             GRAFANA_OIDC_CLIENT_SECRET=fixture-grafana\nGRAFANA_API_CLIENT_SECRET=fixture-machine\n"
        ),
    )
    .expect("could not write the synthetic runtime settings");
    (key, catalog, env_file)
}

fn public_modulus(key: &Path) -> String {
    let stdout = command_stdout(
        Command::new("openssl")
            .args(["rsa", "-in"])
            .arg(key)
            .args(["-noout", "-modulus"]),
        "OpenSSL public modulus check",
    )
    .expect("could not extract the fixture's public modulus");
    let hex = stdout
        .trim()
        .strip_prefix("Modulus=")
        .filter(|hex| hex.len() == 512 && hex.bytes().all(|byte| byte.is_ascii_hexdigit()))
        .expect("expected a 2048-bit RSA modulus");
    let bytes: Vec<u8> = (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).expect("validated hex"))
        .collect();
    URL_SAFE_NO_PAD.encode(bytes)
}

async fn fetch(client: &Client, base: &str, path: &str) -> Option<String> {
    let response = client.get(format!("{base}{path}")).send().await.ok()?;
    if response.status().as_u16() != 200 {
        return None;
    }
    response.text().await.ok()
}

async fn fetch_json(client: &Client, base: &str, path: &str) -> Option<Value> {
    serde_json::from_str(&fetch(client, base, path).await?).ok()
}

fn has_metric_sample(body: &str) -> bool {
    body.lines().any(|line| {
        let mut bytes = line.bytes();
        matches!(bytes.next(), Some(b'A'..=b'Z' | b'a'..=b'z' | b'_' | b':'))
            && matches!(
                bytes.find(
                    |byte| !matches!(byte, b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'_' | b':')
                ),
                Some(b'{' | b' ' | b'\t')
            )
    })
}

#[tokio::test]
#[ignore = "requires Docker, OpenSSL, and a preloaded AUTH_RUNTIME_IMAGE"]
async fn runtime_image() {
    let image = std::env::var("AUTH_RUNTIME_IMAGE")
        .ok()
        .filter(|image| !image.trim().is_empty())
        .expect("set AUTH_RUNTIME_IMAGE to a preloaded local image reference");
    let metadata = docker_stdout(&[
        "image",
        "inspect",
        "--format",
        "{{.Id}} {{.Os}}/{{.Architecture}} {{.Config.User}}",
        "--",
        &image,
    ])
    .expect("AUTH_RUNTIME_IMAGE is not available locally");
    let mut fields = metadata.split_whitespace();
    let image_id = fields
        .next()
        .filter(|id| {
            id.strip_prefix("sha256:")
                .is_some_and(|hex| lower_hex(hex, 64))
        })
        .expect("expected an immutable local Docker image ID");
    assert!(
        fields.next() == Some(PLATFORM)
            && fields.next() == Some(RUNTIME_USER)
            && fields.next().is_none(),
        "expected a {PLATFORM} image configured to run as {RUNTIME_USER}"
    );

    let checkout = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .canonicalize()
        .expect("could not locate the checkout");
    let temp_root = std::env::temp_dir()
        .canonicalize()
        .expect("could not locate the system temporary directory");
    assert!(
        !temp_root.starts_with(checkout),
        "scratch directory is inside the checkout"
    );
    let scratch = TempDir::new();
    let (key, catalog, env_file) = fixture_files(scratch.path());
    let container = Container {
        cid_file: scratch.path().join("container.id"),
    };
    let started = Command::new("docker")
        .args([
            "run", "--platform", PLATFORM, "--pull=never", "--detach", "--rm",
            "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
            "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m", "--publish", "127.0.0.1::8080",
            "--log-driver", "none", "--cidfile",
        ])
        .arg(&container.cid_file)
        .arg("--mount")
        .arg(format!("type=bind,src={},dst=/var/run/secrets/authorization-server/jwt-private-key.pem,readonly", key.display()))
        .arg("--mount")
        .arg(format!("type=bind,src={},dst=/etc/calcifer/identity/clients.yaml,readonly", catalog.display()))
        .arg("--env-file")
        .arg(&env_file)
        .arg(image_id)
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .expect("could not start Docker");
    assert!(
        started.success(),
        "could not start the hardened runtime container"
    );
    let id = container
        .id()
        .expect("Docker did not record a container ID");
    let inspected = docker_stdout(&[
        "inspect",
        "--format",
        "{{.Image}} {{.HostConfig.ReadonlyRootfs}}",
        &id,
    ]);
    assert!(
        inspected.is_some_and(|out| out.trim() == format!("{image_id} true")),
        "container did not use the exact image and read-only root filesystem"
    );
    let port = docker_stdout(&["port", &id, "8080/tcp"])
        .and_then(|out| out.trim().strip_prefix("127.0.0.1:")?.parse::<u16>().ok())
        .filter(|port| *port != 0)
        .expect("expected a single loopback-only port mapping");
    let base = format!("http://127.0.0.1:{port}");
    let client = Client::builder()
        .no_proxy()
        .redirect(Policy::none())
        .connect_timeout(Duration::from_secs(1))
        .timeout(Duration::from_secs(2))
        .build()
        .expect("could not construct the loopback HTTP client");
    let mut healthy = false;
    for _ in 0..45 {
        if !docker_stdout(&["inspect", "--format", "{{.State.Running}}", &id])
            .is_some_and(|out| out.trim() == "true")
        {
            break;
        }
        if fetch_json(&client, &base, LIVENESS)
            .await
            .is_some_and(|body| body["status"] == "UP")
            && fetch_json(&client, &base, READINESS)
                .await
                .is_some_and(|body| body["status"] == "UP")
        {
            healthy = true;
            break;
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
    assert!(
        healthy,
        "the default --serve entrypoint did not reach liveness and readiness"
    );
    assert!(
        docker_stdout(&[
            "exec",
            &id,
            "/bin/sh",
            "-c",
            "printf '%s:%s' \"$(id -u)\" \"$(id -g)\""
        ])
        .is_some_and(|out| out == RUNTIME_USER),
        "container did not run as {RUNTIME_USER}"
    );
    assert!(
        docker_stdout(&[
            "exec",
            &id,
            "grep",
            "-q",
            "BEGIN CERTIFICATE",
            "/etc/ssl/certs/ca-certificates.crt"
        ])
        .is_some(),
        "runtime CA trust bundle is missing or empty"
    );

    let discovery = fetch_json(&client, &base, "/.well-known/openid-configuration")
        .await
        .expect("discovery did not return a valid JSON response");
    assert!(
        discovery["issuer"] == ISSUER && discovery["jwks_uri"] == format!("{ISSUER}/oauth2/jwks"),
        "discovery did not advertise the configured issuer and JWKS URI"
    );
    let jwks = fetch_json(&client, &base, "/oauth2/jwks")
        .await
        .expect("JWKS did not return a valid JSON response");
    let Some([jwk]) = jwks["keys"].as_array().map(Vec::as_slice) else {
        panic!("JWKS did not contain exactly one key");
    };
    let expected = json!({
        "kty": "RSA", "kid": "calcifer-auth", "use": "sig", "alg": "RS256",
        "n": public_modulus(&key), "e": "AQAB",
    });
    assert!(
        expected
            .as_object()
            .expect("expected JWK object")
            .iter()
            .all(|(name, value)| jwk.get(name) == Some(value))
            && ["d", "p", "q", "dp", "dq", "qi", "oth", "k"]
                .iter()
                .all(|member| jwk.get(member).is_none()),
        "JWKS did not contain only the expected public signing key"
    );
    assert!(
        fetch(&client, &base, "/actuator/prometheus")
            .await
            .is_some_and(|body| has_metric_sample(&body)),
        "Prometheus endpoint did not return metric samples"
    );
}
