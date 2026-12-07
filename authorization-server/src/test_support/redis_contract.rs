//! Opt-in contracts against disposable Redis and the preloaded Java rollback image.

use super::{Browser, Reply, Server, TempDir, base, csrf, fixture, listen, query, serve};
use crate::config::{Config, Role};
use base64::{Engine, prelude::BASE64_STANDARD};
use openidconnect::{
    PkceCodeChallenge, PkceCodeVerifier,
    reqwest::{self, Method},
    url::Url,
};
use redis::{
    AsyncConnectionConfig, Cmd, FromRedisValue, RedisConnectionInfo, Value as RedisValue,
    aio::MultiplexedConnection,
};
use serde_json::{Value, json};
use std::{
    collections::BTreeSet,
    env, fs, io,
    net::{Ipv4Addr, SocketAddr},
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    process::{Command, Output, Stdio},
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream},
    task::{JoinHandle, JoinSet},
    time::{sleep, timeout},
};

const REDIS_IMAGE: &str =
    "redis:8.12.0-alpine@sha256:5af80107c1eeecb484a2269b80a26d12bfa6521787da4663bd9f19f60a163483";
const EMAIL: &str = "admin@example.test";
const SUBJECT: &str = "user:admin";
const MEMBER_USERNAME: &str = "fixture-member";
const MEMBER_SUBJECT: &str = "user:member";
const CALLBACK: &str = "https://app.example.test/callback";
const HIBI_CALLBACK: &str = "https://hibi.example.test/oauth2/callback";
const HIBI: &str = "hibi-android";
const HIBI_SCOPE: &str = "hibi.time.read openid";
const HIBI_OFFLINE_SCOPE: &str = "openid hibi.time.read offline_access";
const FORWARD_AUTH: &str = "/internal/traefik/forward-auth";
const TOKEN: &str = "/oauth2/token";
const READINESS: &str = "/actuator/health/readiness";
const METRICS: &str = "/actuator/prometheus";
const JAVA_USER: &str = "fixture-java";
const RUST_USER: &str = "fixture-rust";
const JAVA_KEY: &str = "auth:java-fixture";
const GENERATION: &str = "auth-rust:control:generation";
const LEASE: &str = "auth-rust:control:lease";
const GATE: &str = "auth-rust:control:gate";
const POLL: Duration = Duration::from_millis(25);
const WAIT: Duration = Duration::from_secs(8);

async fn wait<T>(
    limit: Duration,
    description: &str,
    mut attempt: impl AsyncFnMut() -> Option<T>,
) -> T {
    timeout(limit, async {
        loop {
            if let Some(result) = attempt().await {
                return result;
            }
            sleep(POLL).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("timed out: {description}"))
}

fn docker(args: &[&str]) -> io::Result<Output> {
    // Avoid ambient Docker contexts, remote daemons, pulls, and unbounded CLI calls.
    Command::new("timeout")
        .args([
            "--kill-after=2s",
            "25s",
            "docker",
            "--host",
            "unix:///var/run/docker.sock",
        ])
        .env_remove("DOCKER_CONTEXT")
        .args(args)
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
}

fn docker_ok(args: &[&str], description: &str) -> String {
    let result = docker(args).unwrap_or_else(|_| panic!("could not run Docker: {description}"));
    assert!(
        result.status.success(),
        "Docker failed: {description} ({})",
        result.status
    );
    String::from_utf8(result.stdout)
        .expect("Docker output is UTF-8")
        .trim()
        .into()
}

fn digest_reference(image: &str) -> bool {
    image.rsplit_once("@sha256:").is_some_and(|(name, hash)| {
        !name.is_empty()
            && !name.starts_with('-')
            && name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._/:-".contains(&b))
            && lower_hex_id(hash)
    })
}

fn lower_hex_id(id: &str) -> bool {
    id.len() == 64
        && id
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn require_local_image(image: &str, purpose: &str) {
    assert!(
        digest_reference(image),
        "{purpose} must be pinned by manifest digest"
    );
    let platform = docker_ok(
        &[
            "image",
            "inspect",
            "--format",
            "{{.Os}}/{{.Architecture}}",
            image,
        ],
        &format!("inspect preloaded {purpose} (this test never pulls images)"),
    );
    assert_eq!(platform, "linux/amd64", "{purpose} fixture platform");
}

struct Container(String);

impl Container {
    fn start(options: &[&str], command: &[&str], description: &str) -> Self {
        let mut args = vec![
            "run",
            "--rm",
            "--detach",
            "--pull=never",
            "--platform",
            "linux/amd64",
        ];
        args.extend_from_slice(options);
        args.extend_from_slice(command);
        let id = docker_ok(&args, description);
        assert!(lower_hex_id(&id), "Docker did not return a container ID");
        Self(id)
    }
}

impl Drop for Container {
    fn drop(&mut self) {
        if !docker(&["stop", "--time", "2", &self.0]).is_ok_and(|result| result.status.success()) {
            // An exited --rm container is already gone. Report if it is still present.
            if docker(&[
                "container",
                "inspect",
                "--format",
                "{{.State.Status}}",
                &self.0,
            ])
            .is_ok_and(|result| result.status.success())
            {
                eprintln!(
                    "disposable Docker container could not be stopped: {}",
                    self.0
                );
            }
        }
    }
}

struct RedisFixture {
    _container: Container,
    port: u16,
    admin: MultiplexedConnection,
}

fn redis_image() -> String {
    match env::var("REDIS_IMAGE") {
        Ok(image) => image,
        Err(env::VarError::NotPresent) => REDIS_IMAGE.into(),
        Err(_) => panic!("REDIS_IMAGE must be UTF-8"),
    }
}

impl RedisFixture {
    async fn start() -> Self {
        let image = redis_image();
        require_local_image(&image, "REDIS_IMAGE");
        let container = Container::start(
            &["--publish", "127.0.0.1::6379"],
            &[
                &image,
                "redis-server",
                "--protected-mode",
                "no",
                "--save",
                "",
                "--appendonly",
                "no",
                "--maxmemory-policy",
                "noeviction",
            ],
            "start disposable loopback Redis",
        );
        let address = docker_ok(
            &["port", &container.0, "6379/tcp"],
            "discover the fixture Redis port",
        );
        let port = address
            .parse::<SocketAddr>()
            .ok()
            .filter(|address| address.ip() == Ipv4Addr::LOCALHOST && address.port() != 0)
            .expect("Docker must publish Redis on IPv4 loopback only")
            .port();
        let admin = wait(WAIT, "disposable Redis PING", async || {
            let mut conn = redis_connection(port, None).await.ok()?;
            let reply = redis::cmd("PING")
                .query_async::<String>(&mut conn)
                .await
                .ok()?;
            (reply == "PONG").then_some(conn)
        })
        .await;
        Self {
            _container: container,
            port,
            admin,
        }
    }

    async fn run<T: FromRedisValue>(&mut self, parts: &[&str]) -> T {
        redis_command(parts)
            .query_async(&mut self.admin)
            .await
            .unwrap_or_else(|error| panic!("fixture Redis {} failed: {:?}", parts[0], error.kind()))
    }

    async fn keys(&mut self, pattern: &str) -> BTreeSet<String> {
        self.run(&["KEYS", pattern]).await
    }

    async fn clean_acl_log(&mut self) -> bool {
        self.run::<Vec<RedisValue>>(&["ACL", "LOG"])
            .await
            .is_empty()
    }

    async fn seed_acl(&mut self, auth: &AuthFixture) {
        let added: String = self
            .run(&[
                "ACL",
                "SETUSER",
                RUST_USER,
                "on",
                &format!(">{}", auth.rust_redis),
                "~auth-rust:*",
                "+auth",
                "+eval",
                "+get",
                "+set",
                "+exists",
                "+del",
            ])
            .await;
        assert_eq!(added, "OK");
        let added: String = self
            .run(&[
                "ACL",
                "SETUSER",
                JAVA_USER,
                "on",
                &format!(">{}", auth.java_redis),
                "~auth:*",
                "+@read",
                "+@write",
                "+@connection",
                "+@transaction",
                "+@scripting",
                "+info",
                "+scan",
                "+unlink",
                "+pttl",
                "+ttl",
                "+del",
            ])
            .await;
        assert_eq!(added, "OK");
    }
}

fn redis_command(parts: &[&str]) -> Cmd {
    let mut cmd = redis::cmd(parts[0]);
    cmd.arg(&parts[1..]);
    cmd
}

async fn redis_connection(
    port: u16,
    identity: Option<(&str, &str)>,
) -> redis::RedisResult<MultiplexedConnection> {
    let mut settings = RedisConnectionInfo::default().set_skip_set_lib_name();
    if let Some((username, password)) = identity {
        settings = settings.set_username(username).set_password(password);
    }
    use redis::IntoConnectionInfo;
    redis::Client::open(
        ("127.0.0.1", port)
            .into_connection_info()?
            .set_redis_settings(settings),
    )?
    .get_multiplexed_async_connection_with_config(
        &AsyncConnectionConfig::new()
            .set_connection_timeout(Some(Duration::from_secs(2)))
            .set_response_timeout(Some(Duration::from_secs(2))),
    )
    .await
}

async fn check_acl(redis: &mut RedisFixture, auth: &AuthFixture) {
    const GET: &str = "return redis.call('GET', KEYS[1])";
    for (identity, own, other) in [
        ((JAVA_USER, auth.java_redis.as_str()), JAVA_KEY, GENERATION),
        ((RUST_USER, auth.rust_redis.as_str()), GENERATION, JAVA_KEY),
    ] {
        let mut conn = redis_connection(redis.port, Some(identity))
            .await
            .expect("authenticate scoped Redis user");
        for cmd in [
            redis_command(&["GET", own]),
            redis_command(&["EVAL", GET, "1", own]),
        ] {
            assert!(
                cmd.query_async::<RedisValue>(&mut conn).await.is_ok(),
                "own key must be readable directly and within a script"
            );
        }
        for cmd in [
            redis_command(&["GET", other]),
            redis_command(&["EVAL", GET, "1", other]),
        ] {
            let result = cmd.query_async::<RedisValue>(&mut conn).await;
            assert!(
                result.is_err_and(|error| error.code() == Some("NOPERM")),
                "other namespace must be denied by the ACL"
            );
        }
    }
    assert!(
        !redis.clean_acl_log().await,
        "Redis should log intentionally denied checks"
    );
    let reset: String = redis.run(&["ACL", "LOG", "RESET"]).await;
    assert_eq!(reset, "OK");
}

#[derive(Default)]
struct Faults {
    partitioned: AtomicBool,
    drop_write: AtomicBool,
    write_lost: AtomicBool,
    drop_advance: AtomicBool,
    advance_lost: AtomicBool,
    advances: AtomicUsize,
    drop_refresh: AtomicBool,
    refresh_mutations: AtomicUsize,
}

struct Relay {
    port: u16,
    faults: Arc<Faults>,
    task: JoinHandle<()>,
}

impl Relay {
    async fn start(upstream: u16) -> Self {
        let listener = listen().await;
        let port = listener.local_addr().unwrap().port();
        let faults = Arc::new(Faults::default());
        let task = tokio::spawn({
            let faults = Arc::clone(&faults);
            async move {
                let mut connections = JoinSet::new();
                loop {
                    tokio::select! {
                        accepted = listener.accept() => {
                            let (client, _) = accepted.expect("accept fixture relay socket");
                            let faults = Arc::clone(&faults);
                            connections.spawn(async move {
                                // EOF or I/O failure is normal when a request drops its connection.
                                let _ = relay_connection(client, upstream, &faults).await;
                            });
                        }
                        result = connections.join_next(), if !connections.is_empty() => {
                            result.unwrap().expect("fixture relay connection task");
                        }
                    }
                }
            }
        });
        Self { port, faults, task }
    }

    fn partition(&self, enabled: bool) {
        self.faults.partitioned.store(enabled, Ordering::SeqCst);
    }
}

impl Drop for Relay {
    fn drop(&mut self) {
        self.task.abort();
    }
}

// Both Redis clients on this relay speak RESP2. Forward the original bytes and
// frame each complete response, including arrays and binary bulk strings.
async fn read_resp(reader: &mut (impl AsyncBufRead + Unpin)) -> io::Result<Vec<u8>> {
    fn invalid() -> io::Error {
        io::Error::new(io::ErrorKind::InvalidData, "invalid fixture RESP2 frame")
    }
    let mut frame = Vec::new();
    let mut remaining = 1;
    while remaining > 0 {
        remaining -= 1;
        let start = frame.len();
        if reader.read_until(b'\n', &mut frame).await? == 0 {
            return if start == 0 {
                Ok(frame)
            } else {
                Err(invalid())
            };
        }
        let line = frame[start..].strip_suffix(b"\r\n").ok_or_else(invalid)?;
        match line.split_first().ok_or_else(invalid)? {
            (b'*' | b'$', b"-1") | (b'+' | b'-' | b':', _) => {}
            (kind @ (b'*' | b'$'), size) => {
                let size = std::str::from_utf8(size)
                    .ok()
                    .and_then(|s| s.parse::<usize>().ok())
                    .filter(|size| *size <= 1024 * 1024)
                    .ok_or_else(invalid)?;
                if *kind == b'*' {
                    remaining += size;
                } else {
                    let start = frame.len();
                    frame.resize(start + size + 2, 0);
                    reader.read_exact(&mut frame[start..]).await?;
                    if !frame.ends_with(b"\r\n") {
                        return Err(invalid());
                    }
                }
            }
            _ => return Err(invalid()),
        }
        if frame.len() > 1024 * 1024 {
            return Err(invalid());
        }
    }
    Ok(frame)
}

async fn relay_connection(client: TcpStream, upstream: u16, faults: &Faults) -> io::Result<()> {
    if faults.partitioned.load(Ordering::SeqCst) {
        return Ok(());
    }
    let (mut input, mut upstream) = (
        BufReader::new(client),
        BufReader::new(TcpStream::connect((Ipv4Addr::LOCALHOST, upstream)).await?),
    );
    loop {
        let frame = read_resp(&mut input).await?;
        if frame.is_empty() || faults.partitioned.load(Ordering::SeqCst) {
            return Ok(());
        }
        upstream.write_all(&frame).await?;
        let reply = read_resp(&mut upstream).await?;
        if reply.is_empty() {
            return Ok(());
        }
        let contains = |script: &[u8]| frame.windows(script.len()).any(|bytes| bytes == script);
        if contains(b"SET', KEYS[4], ARGV[2]") {
            faults.advances.fetch_add(1, Ordering::SeqCst);
            if reply == b":1\r\n" && faults.drop_advance.swap(false, Ordering::SeqCst) {
                faults.advance_lost.store(true, Ordering::SeqCst);
                return Ok(());
            }
        }
        if reply == b":1\r\n"
            && faults.drop_write.load(Ordering::SeqCst)
            && contains(b"STATE_COLLISION")
            && faults.drop_write.swap(false, Ordering::SeqCst)
        {
            faults.write_lost.store(true, Ordering::SeqCst);
            return Ok(());
        }
        if contains(b"SET', KEYS[4], ARGV[6]") || contains(b"'PXAT', ARGV[3], 'NX'") {
            faults.refresh_mutations.fetch_add(1, Ordering::SeqCst);
            if reply == b":1\r\n" && faults.drop_refresh.swap(false, Ordering::SeqCst) {
                return Ok(());
            }
        }
        input.write_all(&reply).await?;
    }
}

struct AuthFixture {
    issuer: String,
    catalog: Value,
    password: String,
    hash: String,
    member_password: String,
    member_hash: String,
    app_secret: String,
    grafana_oidc: String,
    machine_secret: String,
    google_secret: String,
    rust_redis: String,
    java_redis: String,
    verifier: PkceCodeVerifier,
}

impl AuthFixture {
    fn new(issuer: String) -> Self {
        let password = random();
        let member_password = random();
        Self {
            issuer,
            catalog: json!({"identity": {
                "groups": ["admin"], "users": {"fixture": {"email": EMAIL, "canonical-subject": SUBJECT,
                    "groups": ["admin"], "authentication-methods": ["password", "google"]}},
                "clients": {"app": {"id": "fixture-app", "secret": "${FIXTURE_APP_SECRET}",
                    "redirect-uris": [CALLBACK], "scopes": ["openid", "email", "profile"], "grant-types": ["authorization_code"],
                    "authentication-methods": ["client_secret_post"], "require-proof-key": true, "audience": "fixture-resource"}}
            }}),
            hash: bcrypt::hash(&password, 4).expect("hash fixture password"),
            password,
            member_hash: crate::config::tests::fixture_argon_hash(member_password.as_bytes()),
            member_password,
            app_secret: random(),
            grafana_oidc: random(),
            machine_secret: random(),
            google_secret: random(),
            rust_redis: random(),
            java_redis: random(),
            verifier: PkceCodeVerifier::new(random()),
        }
    }

    fn env<'a>(
        &'a self,
        port: &'a str,
        role: Role,
        identity: (&'a str, &'a str),
    ) -> Vec<(&'static str, &'a str)> {
        vec![
            ("AUTH_ISSUER", &self.issuer),
            ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
            ("AUTH_LOCAL_LOGIN_USERNAME", EMAIL),
            ("AUTH_LOCAL_LOGIN_PASSWORD_HASH", &self.hash),
            ("GOOGLE_CLIENT_ID", "fixture-google"),
            ("GOOGLE_CLIENT_SECRET", &self.google_secret),
            ("GRAFANA_OIDC_CLIENT_SECRET", &self.grafana_oidc),
            ("GRAFANA_API_CLIENT_SECRET", &self.machine_secret),
            ("FIXTURE_APP_SECRET", &self.app_secret),
            ("AUTH_STATE_ENABLED", "true"),
            ("AUTH_STATE_REDIS_HOST", "127.0.0.1"),
            ("AUTH_STATE_REDIS_PORT", port),
            ("AUTH_STATE_REDIS_USERNAME", identity.0),
            ("AUTH_STATE_REDIS_PASSWORD", identity.1),
            (
                "AUTH_STATE_ROLE",
                match role {
                    Role::Cloud => "CLOUD",
                    Role::Home => "HOME",
                },
            ),
        ]
    }

    fn config(&self, port: u16, role: Role, recovery: bool) -> Config {
        self.config_with(port, role, recovery, |_| {})
    }

    fn config_with(
        &self,
        port: u16,
        role: Role,
        recovery: bool,
        edit: impl FnOnce(&mut Value),
    ) -> Config {
        let port = port.to_string();
        let mut settings = self.env(&port, role, (RUST_USER, &self.rust_redis));
        settings.retain(|(key, _)| {
            !matches!(
                *key,
                "AUTH_LOCAL_LOGIN_USERNAME" | "AUTH_LOCAL_LOGIN_PASSWORD_HASH"
            )
        });
        settings.extend([
            ("FIXTURE_ADMIN_HASH", self.hash.as_str()),
            ("FIXTURE_MEMBER_HASH", self.member_hash.as_str()),
            ("AUTH_STATE_REDIS_NAMESPACE", "auth-rust"),
            ("AUTH_STATE_FAILURE_THRESHOLD", "2"),
        ]);
        if recovery {
            settings.extend([
                ("AUTH_STATE_PROBE", "50ms"),
                ("AUTH_STATE_MINIMUM_ISOLATION", "150ms"),
                ("AUTH_STATE_STABLE_SUCCESS", "450ms"),
                ("AUTH_STATE_DRAIN", "1500ms"),
                ("AUTH_STATE_LEASE_TTL", "2600ms"),
                ("AUTH_STATE_GATE_TTL", "2500ms"),
            ]);
        } else {
            settings.push(("AUTH_STATE_PROBE", "1h"));
        }
        let mut catalog = self.catalog.clone();
        let identity = &mut catalog["identity"];
        identity["groups"] = json!(["admin", "member"]);
        identity["users"]["fixture"]["local-username"] = json!(EMAIL);
        identity["users"]["fixture"]["password-hash-env"] = json!("FIXTURE_ADMIN_HASH");
        identity["users"]["member"] = json!({"canonical-subject": MEMBER_SUBJECT,
            "groups": ["member"], "authentication-methods": ["password"],
            "local-username": MEMBER_USERNAME, "password-hash-env": "FIXTURE_MEMBER_HASH"});
        identity["clients"]["app"]["allowed-groups"] = json!(["admin", "member"]);
        edit(identity);
        fixture(&catalog.to_string(), &settings)
    }

    fn hibi_config(&self, port: u16, role: Role, member: bool, enabled: bool) -> Config {
        self.config_with(port, role, false, |identity| {
            identity["groups"]
                .as_array_mut()
                .unwrap()
                .push(json!("hibi-users"));
            if member {
                identity["users"]["fixture"]["groups"]
                    .as_array_mut()
                    .unwrap()
                    .push(json!("hibi-users"));
            }
            let mut client = json!({"id": HIBI, "redirect-uris": [HIBI_CALLBACK],
                "scopes": ["openid", "hibi.time.read"], "grant-types": ["authorization_code"],
                "authentication-methods": ["none"], "require-proof-key": true,
                "audience": "hibi-api", "allowed-groups": ["hibi-users"]});
            if enabled {
                client["grant-types"]
                    .as_array_mut()
                    .unwrap()
                    .push(json!("refresh_token"));
                client["scopes"]
                    .as_array_mut()
                    .unwrap()
                    .extend([json!("offline_access"), json!("hibi.unrequested")]);
                client["scope-descriptions"] = json!({
                    "openid": "Identify your account.",
                    "hibi.time.read": "Read Hibi server time.",
                    "offline_access": "Renew access after closing the app.",
                    "hibi.unrequested": "Do not display this permission."
                });
                identity["clients"]["other"] = client.clone();
                identity["clients"]["other"]["id"] = json!("other-native");
            }
            identity["clients"][HIBI] = client;
        })
    }

    fn hibi_authorize(&self, scope: &str, prompt: Option<&str>) -> String {
        let challenge = PkceCodeChallenge::from_code_verifier_sha256(&self.verifier);
        let mut params = vec![
            ("client_id", HIBI),
            ("redirect_uri", HIBI_CALLBACK),
            ("response_type", "code"),
            ("scope", scope),
            ("state", "fixture-state"),
            ("code_challenge_method", "S256"),
            ("code_challenge", challenge.as_str()),
        ];
        if let Some(prompt) = prompt {
            params.push(("prompt", prompt));
        }
        format!("/oauth2/authorize?{}", query(&params))
    }

    async fn hibi_exchange(&self, base: &str, code: &str) -> Reply {
        Browser::new()
            .post(
                base,
                TOKEN,
                &[
                    ("grant_type", "authorization_code"),
                    ("client_id", HIBI),
                    ("redirect_uri", HIBI_CALLBACK),
                    ("code", code),
                    ("code_verifier", self.verifier.secret()),
                ],
            )
            .await
    }

    async fn role(&self, listener: TcpListener, port: u16, role: Role, recovery: bool) -> Server {
        // Even an unexpected Google request is confined to loopback.
        serve(self.config(port, role, recovery), listener, Some(0)).await
    }

    async fn member_login(&self, browser: &Browser, base: &str, password: &str) -> Reply {
        let (name, token) = csrf(browser, base).await;
        browser
            .post(
                base,
                "/login",
                &[
                    ("username", MEMBER_USERNAME),
                    ("password", password),
                    (&name, &token),
                ],
            )
            .await
    }

    async fn login(&self, browser: &Browser, base: &str, name: &str, token: &str) {
        let response = browser
            .post(
                base,
                "/login",
                &[
                    ("username", EMAIL),
                    ("password", &self.password),
                    (name, token),
                ],
            )
            .await;
        redirect(&response, base, "/", "fixture must sign in");
    }

    async fn sign_in(&self, browser: &Browser, base: &str) {
        let (name, token) = csrf(browser, base).await;
        self.login(browser, base, &name, &token).await;
    }

    async fn code(&self, browser: &Browser, base: &str, scope: &str) -> String {
        let challenge = PkceCodeChallenge::from_code_verifier_sha256(&self.verifier);
        let path = format!(
            "/oauth2/authorize?{}",
            query(&[
                ("client_id", "fixture-app"),
                ("redirect_uri", CALLBACK),
                ("response_type", "code"),
                ("scope", scope),
                ("code_challenge_method", "S256"),
                ("code_challenge", challenge.as_str()),
            ])
        );
        let response = browser.get(base, &path).await;
        assert_eq!(
            response.status, 302,
            "authorization through a signed-in browser"
        );
        let location =
            Url::parse(response.header("location")).expect("absolute OAuth callback URL");
        assert!(
            location.as_str().starts_with(&format!("{CALLBACK}?")),
            "authorization must redirect to the registered callback"
        );
        location
            .query_pairs()
            .find(|(key, _)| key == "code")
            .map(|(_, value)| value.into_owned())
            .filter(|value| !value.is_empty())
            .expect("authorization response must include a code")
    }

    async fn exchange(&self, base: &str, code: &str) -> Reply {
        Browser::new()
            .post(
                base,
                TOKEN,
                &[
                    ("grant_type", "authorization_code"),
                    ("client_id", "fixture-app"),
                    ("client_secret", &self.app_secret),
                    ("redirect_uri", CALLBACK),
                    ("code", code),
                    ("code_verifier", self.verifier.secret()),
                ],
            )
            .await
    }
}

fn random() -> String {
    crate::browser_sessions::random().expect("random fixture value")
}

fn redirect(response: &Reply, base: &str, path: &str, description: &str) {
    assert_eq!(response.status, 302, "{description}");
    let location = response.header("location");
    assert!(
        location == path || location == format!("{base}{path}"),
        "{description}: wrong redirect destination"
    );
}

async fn rebind(address: SocketAddr) -> TcpListener {
    wait(
        WAIT,
        "rebind stopped fixture edge",
        async || match TcpListener::bind(address).await {
            Ok(listener) => Some(listener),
            Err(error) if error.kind() == io::ErrorKind::AddrInUse => None,
            Err(error) => panic!("cannot rebind fixture edge: {}", error.kind()),
        },
    )
    .await
}

async fn bearer(base: &str, path: &str, token: &str) -> Reply {
    Browser::new()
        .send(
            Method::GET,
            base,
            path,
            None,
            &[("Authorization", &format!("Bearer {token}"))],
        )
        .await
}

async fn health(base: &str) -> (u16, Value) {
    let response = Browser::new().get(base, READINESS).await;
    assert!(
        matches!(response.status, 200 | 503),
        "readiness must answer"
    );
    let details =
        response.json(response.status)["components"]["authorizationState"]["details"].clone();
    assert!(
        details.is_object(),
        "readiness must report authorization state"
    );
    (response.status, details)
}

fn invalid_grant(reply: &Reply) {
    assert_eq!(reply.json(400)["error"], "invalid_grant");
}

fn unavailable_without_cookie(reply: &Reply) {
    assert_eq!(reply.json(503)["error"], "temporarily_unavailable");
    assert!(
        !reply.headers.contains_key("set-cookie"),
        "failed stateful operation must not issue a cookie"
    );
}

fn rust_cookie(reply: &Reply) -> &str {
    reply
        .header("set-cookie")
        .split(';')
        .next()
        .unwrap()
        .strip_prefix("CALCIFER_AUTH_RUST=")
        .expect("Rust session cookie")
}

const DIAGNOSTICS_FILE: &str = "CALCIFER_REDIS_CONTRACT_DIAGNOSTICS_FILE";

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "requires local Linux Docker and preloaded digest-pinned REDIS_IMAGE (never pulls)"]
async fn redis_contract() {
    if let Some(diagnostics) = env::var_os(DIAGNOSTICS_FILE) {
        check_connected(&PathBuf::from(diagnostics)).await;
    } else {
        require_local_image(&redis_image(), "REDIS_IMAGE");
        // Logger writes from spawned server/probe tasks do not use libtest's
        // thread-local capture. Isolate the test's stderr without redirecting
        // unrelated tests or exposing potentially sensitive raw messages.
        let temp = TempDir::new();
        let path = temp.path().join("diagnostics.jsonl");
        let stderr = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&path)
            .expect("open private diagnostics capture");
        let module = module_path!().split_once("::").expect("test submodule").1;
        let status = Command::new("timeout")
            .args(["--kill-after=2s", "120s"])
            .arg(env::current_exe().expect("locate Rust test executable"))
            .args([
                "--exact",
                &format!("{module}::redis_contract"),
                "--ignored",
                "--nocapture",
            ])
            .env(DIAGNOSTICS_FILE, &path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(stderr)
            .status()
            .expect("run the Redis contract with isolated diagnostics capture");
        if !status.success() {
            let lines: Vec<_> = fs::read_to_string(&path)
                .unwrap_or_default()
                .lines()
                .filter_map(|line| {
                    line.split_once("panicked at src/test_support/")
                        .map(|(_, location)| location)
                })
                .filter_map(|location| {
                    location
                        .strip_prefix("redis_contract.rs:")?
                        .split(':')
                        .next()?
                        .parse::<u32>()
                        .ok()
                })
                .collect();
            panic!(
                "Redis contract subprocess failed ({status}); assertion lines in redis_contract.rs: {lines:?}"
            );
        }
    }
}

async fn check_connected(diagnostics: &Path) {
    let mut redis = RedisFixture::start().await;
    let relay = Relay::start(redis.port).await;
    let cloud_listener = listen().await;
    let cloud_addr = cloud_listener.local_addr().unwrap();
    let auth = AuthFixture::new(base(&cloud_listener));
    redis.seed_acl(&auth).await;
    check_acl(&mut redis, &auth).await;
    let seeded: String = redis.run(&["SET", JAVA_KEY, "untouched"]).await;
    assert_eq!(seeded, "OK");

    let cloud = auth
        .role(cloud_listener, relay.port, Role::Cloud, false)
        .await;
    let cloud_only = Browser::new();
    let (name, token) = csrf(&cloud_only, &cloud.base).await;
    auth.login(&cloud_only, &cloud.base, &name, &token).await;
    let cloud_only_code = auth.code(&cloud_only, &cloud.base, "openid email").await;
    let cloud_only_token = access_token(&auth.exchange(&cloud.base, &cloud_only_code).await);
    let cloud_admin = bearer(&cloud.base, "/userinfo", &cloud_only_token)
        .await
        .json(200);
    assert_eq!(cloud_admin["sub"], SUBJECT);
    assert_eq!(cloud_admin["groups"], json!(["admin"]));
    assert_eq!(cloud_admin["roles"], json!(["admin"]));

    let home_listener = listen().await;
    let home_addr = home_listener.local_addr().unwrap();
    let home = auth
        .role(home_listener, relay.port, Role::Home, false)
        .await;
    let client = Browser::new();
    let (name, token) = csrf(&client, &cloud.base).await;
    auth.login(&client, &home.base, &name, &token).await;
    assert_eq!(
        client.get(&cloud.base, "/session").await.status,
        200,
        "Cloud can read a Home login using Cloud's CSRF"
    );
    let code = auth.code(&client, &cloud.base, "openid email").await;
    assert!(
        code.starts_with("r.1."),
        "Cloud should issue a generation-one code"
    );
    let ttl: i64 = redis
        .run(&["PTTL", &format!("auth-rust:g:1:code:{code}")])
        .await;
    assert!(
        (1..=300_000).contains(&ttl),
        "authorization code must have a bounded lifetime"
    );

    drop(cloud);
    let cloud = auth
        .role(rebind(cloud_addr).await, relay.port, Role::Cloud, false)
        .await;
    assert_eq!(
        client.get(&cloud.base, "/session").await.status,
        200,
        "connected session survives a server restart"
    );
    let (a, b, c, d, e, f, g, h) = tokio::join!(
        auth.exchange(&cloud.base, &code),
        auth.exchange(&home.base, &code),
        auth.exchange(&cloud.base, &code),
        auth.exchange(&home.base, &code),
        auth.exchange(&cloud.base, &code),
        auth.exchange(&home.base, &code),
        auth.exchange(&cloud.base, &code),
        auth.exchange(&home.base, &code),
    );
    let mut token = None;
    for reply in [a, b, c, d, e, f, g, h] {
        if reply.status == 200 {
            assert!(
                token.is_none(),
                "only one concurrent cross-role redemption may succeed"
            );
            token = Some(access_token(&reply));
        } else {
            invalid_grant(&reply);
        }
    }
    let token = token.expect("one cross-role redemption must succeed");
    for edge in [&cloud.base, &home.base] {
        assert_eq!(
            bearer(edge, "/userinfo", &token).await.json(200)["sub"],
            SUBJECT,
            "both roles read the persisted authorization"
        );
    }
    let connected_member = Browser::new();
    redirect(
        &auth
            .member_login(&connected_member, &cloud.base, &auth.password)
            .await,
        &cloud.base,
        "/login?error",
        "member must reject administrator password",
    );
    redirect(
        &auth
            .member_login(&connected_member, &cloud.base, &auth.member_password)
            .await,
        &cloud.base,
        "/",
        "member signs in on Cloud",
    );
    let member_code = auth
        .code(&connected_member, &home.base, "openid email")
        .await;
    let member_token = access_token(&auth.exchange(&cloud.base, &member_code).await);
    let connected_member_profile = bearer(&cloud.base, "/userinfo", &member_token)
        .await
        .json(200);
    assert_eq!(
        connected_member_profile,
        json!({"sub": MEMBER_SUBJECT, "groups": ["member"], "roles": ["member"]})
    );
    assert_eq!(
        bearer(&home.base, "/userinfo", &member_token)
            .await
            .json(200),
        connected_member_profile
    );
    let expired = auth.code(&client, &home.base, "openid email").await;
    let expired_key = format!("auth-rust:g:1:code:{expired}");
    expire(&mut redis, &expired_key).await;
    invalid_grant(&auth.exchange(&cloud.base, &expired).await);

    let old = auth.code(&client, &home.base, "openid email").await;
    let updated: String = redis.run(&["SET", GENERATION, "2"]).await;
    assert_eq!(updated, "OK");
    invalid_grant(&auth.exchange(&cloud.base, &old).await);
    assert_eq!(
        bearer(&cloud.base, "/userinfo", &token).await.status,
        401,
        "obsolete access authorization is rejected"
    );
    redirect(
        &client.get(&home.base, "/session").await,
        &home.base,
        "/login",
        "old connected session is fenced off",
    );
    let replacement = client.get(&home.base, "/login/csrf").await;
    assert_eq!(replacement.status, 200);
    let session = rust_cookie(&replacement);
    assert!(
        session.starts_with("r.2."),
        "replacement cookie belongs to the new generation"
    );
    let session_key = format!("auth-rust:g:2:session:{session}");
    let mut envelope: Value =
        serde_json::from_str(&redis.run::<String>(&["GET", &session_key]).await)
            .expect("valid Rust session record");
    assert_eq!(
        envelope["version"], 1,
        "Rust record identifies its format version"
    );
    envelope["version"] = json!(99);
    let updated: String = redis
        .run(&["SET", &session_key, &envelope.to_string(), "EX", "10"])
        .await;
    assert_eq!(updated, "OK");
    assert_eq!(
        client.get(&cloud.base, "/login/csrf").await.json(503)["error"],
        "temporarily_unavailable",
        "unknown record version fails closed"
    );
    check_redis_boundaries(&mut redis).await;

    let isolated = outage(&mut redis, &relay, &auth, &cloud.base, &home.base).await;
    let connected_keys = redis.keys("auth-rust:g:2:*").await;
    let local_code = auth.code(&isolated, &home.base, "openid email").await;
    assert!(
        local_code.starts_with("l."),
        "local code belongs to the isolated epoch"
    );
    let local_token = access_token(&auth.exchange(&home.base, &local_code).await);
    assert_eq!(
        bearer(&home.base, "/userinfo", &local_token)
            .await
            .json(200),
        cloud_admin,
        "isolated Home issues the same administrator identity and claims as Cloud"
    );
    let isolated_member = Browser::new();
    redirect(
        &auth
            .member_login(&isolated_member, &home.base, &auth.member_password)
            .await,
        &home.base,
        "/",
        "member signs in on isolated Home",
    );
    let isolated_member_code = auth
        .code(&isolated_member, &home.base, "openid email")
        .await;
    let isolated_member_token =
        access_token(&auth.exchange(&home.base, &isolated_member_code).await);
    assert_eq!(
        bearer(&home.base, "/userinfo", &isolated_member_token)
            .await
            .json(200),
        connected_member_profile
    );
    assert!(
        redis.keys("auth-rust:g:2:*").await == connected_keys,
        "local OAuth did not touch connected Redis state"
    );

    drop(home);
    let home = auth
        .role(rebind(home_addr).await, relay.port, Role::Home, false)
        .await;
    for _ in 0..2 {
        assert_eq!(
            isolated.get(&home.base, "/session").await.status,
            503,
            "restarted Home must cross the threshold again"
        );
    }
    redirect(
        &isolated.get(&home.base, "/session").await,
        &home.base,
        "/login",
        "restart cannot restore an isolated session",
    );
    drop(home);

    recovery(&mut redis, &relay, &auth, &cloud.base, home_addr).await;
    check_refresh(&mut redis, &relay, &auth, diagnostics).await;
    let marker = random();
    assert_eq!(
        bearer(&cloud.base, FORWARD_AUTH, &marker).await.status,
        401,
        "ForwardAuth rejects an unknown bearer"
    );
    check_redis_boundaries(&mut redis).await;
    let diagnostics = fs::read_to_string(diagnostics).expect("read private diagnostic capture");
    for event in [
        "authorization_state_transition",
        "authorization_state_recovery",
        "authentication_success",
        "authentication_failure",
        "forward_auth_outcome",
    ] {
        assert!(
            diagnostics.lines().any(|line| {
                serde_json::from_str::<Value>(line).is_ok_and(|record| record["event"] == event)
            }),
            "missing structured operational event: {event}"
        );
    }
    for sensitive in [
        marker.as_str(),
        EMAIL,
        SUBJECT,
        &auth.password,
        &auth.hash,
        &cloud_only_code,
        &cloud_only_token,
        MEMBER_USERNAME,
        MEMBER_SUBJECT,
        &auth.member_password,
        &auth.member_hash,
        &member_code,
        &member_token,
        &isolated_member_code,
        &isolated_member_token,
        &auth.app_secret,
        &auth.rust_redis,
        &auth.java_redis,
        &old,
        &token,
        session,
        &local_code,
        &local_token,
    ] {
        assert!(
            !diagnostics.contains(sensitive),
            "diagnostics disclose a fixture identity or authorization value"
        );
    }
}

fn authorize_value(reply: &Reply, param: &str) -> String {
    assert_eq!(reply.status, 302, "expected an OAuth callback");
    let url = Url::parse(reply.header("location")).expect("valid redirect URL");
    assert!(url.as_str().starts_with(&format!("{HIBI_CALLBACK}?")));
    let query: std::collections::BTreeMap<_, _> = url.query_pairs().collect();
    assert_eq!(query["state"], "fixture-state");
    query[param].to_string()
}

fn consent_field(page: &Reply, name: &str) -> String {
    assert_eq!(page.status, 200, "expected the offline consent page");
    assert!(page.body.contains(">Allow offline access</button>"));
    let pattern = format!("name=\"{name}\" value=\"");
    page.body
        .split_once(&pattern)
        .unwrap()
        .1
        .split_once('"')
        .unwrap()
        .0
        .to_owned()
}

async fn consent_response(browser: &Browser, base: &str, page: &Reply, decision: &str) -> Reply {
    browser
        .post(
            base,
            "/oauth2/authorize",
            &[
                ("_csrf", &consent_field(page, "_csrf")),
                ("ticket", &consent_field(page, "ticket")),
                ("decision", decision),
            ],
        )
        .await
}

async fn offline_code(auth: &AuthFixture, browser: &Browser, base: &str) -> String {
    let page = browser
        .get(
            base,
            &auth.hibi_authorize(HIBI_OFFLINE_SCOPE, Some("consent")),
        )
        .await;
    authorize_value(
        &consent_response(browser, base, &page, "allow").await,
        "code",
    )
}

async fn new_refresh(auth: &AuthFixture, browser: &Browser, issuer: &str) -> String {
    let code = offline_code(auth, browser, issuer).await;
    refresh_token(&auth.hibi_exchange(issuer, &code).await)
}

fn refresh_token(reply: &Reply) -> String {
    reply.json(200)["refresh_token"]
        .as_str()
        .expect("expected replacement credential")
        .to_owned()
}

async fn renew(base: &str, client: &str, token: &str, scope: Option<&str>) -> Reply {
    let mut form = vec![
        ("grant_type", "refresh_token"),
        ("client_id", client),
        ("refresh_token", token),
    ];
    if let Some(scope) = scope {
        form.push(("scope", scope));
    }
    Browser::new().post(base, TOKEN, &form).await
}

fn refresh_key(token: &str) -> String {
    let mut parts = token.split('.');
    assert_eq!(parts.next(), Some("r"), "credential must be owned by Redis");
    let generation = parts.next().unwrap();
    let family = parts.next().unwrap();
    format!("auth-rust:g:{generation}:refresh:r.{generation}.{family}")
}

async fn check_refresh(
    redis: &mut RedisFixture,
    relay: &Relay,
    auth: &AuthFixture,
    diagnostics: &Path,
) {
    let disabled = serve(
        auth.hibi_config(redis.port, Role::Cloud, true, false),
        listen().await,
        Some(0),
    )
    .await;
    let metadata = "/.well-known/openid-configuration";
    let browser = Browser::new();
    let doc = browser.get(&disabled.base, metadata).await.json(200);
    assert!(
        !doc["grant_types_supported"]
            .as_array()
            .unwrap()
            .contains(&json!("refresh_token"))
    );
    auth.sign_in(&browser, &disabled.base).await;
    let offline_path = auth.hibi_authorize(HIBI_OFFLINE_SCOPE, Some("consent"));
    assert_eq!(
        authorize_value(&browser.get(&disabled.base, &offline_path).await, "error"),
        "invalid_scope"
    );

    let cloud_listener = listen().await;
    let cloud_addr = cloud_listener.local_addr().unwrap();
    let cloud = serve(
        auth.hibi_config(relay.port, Role::Cloud, true, true),
        cloud_listener,
        Some(0),
    )
    .await;
    let home = serve(
        auth.hibi_config(relay.port, Role::Home, true, true),
        listen().await,
        Some(0),
    )
    .await;
    let doc = browser.get(&cloud.base, metadata).await.json(200);
    assert!(
        doc["grant_types_supported"]
            .as_array()
            .unwrap()
            .contains(&json!("refresh_token"))
    );
    assert!(
        doc["scopes_supported"]
            .as_array()
            .unwrap()
            .contains(&json!("offline_access"))
    );
    let old_code = authorize_value(
        &browser
            .get(&cloud.base, &auth.hibi_authorize(HIBI_SCOPE, None))
            .await,
        "code",
    );
    let old_response = auth.hibi_exchange(&cloud.base, &old_code).await.json(200);
    assert!(old_response.get("refresh_token").is_none());
    assert!(old_response["id_token"].is_string());
    let noninteractive = browser
        .get(
            &cloud.base,
            &auth.hibi_authorize(HIBI_OFFLINE_SCOPE, Some("none")),
        )
        .await;
    assert_eq!(
        authorize_value(&noninteractive, "error"),
        "consent_required"
    );
    let without_s256 =
        offline_path.replace("code_challenge_method=S256", "code_challenge_method=plain");
    assert_eq!(
        authorize_value(&browser.get(&cloud.base, &without_s256).await, "error"),
        "invalid_request"
    );
    let wrong_callback = offline_path.replace("%2Fcallback", "%2Funexpected");
    assert_eq!(browser.get(&cloud.base, &wrong_callback).await.status, 400);

    let page = browser.get(&cloud.base, &offline_path).await;
    assert_eq!(page.header("cache-control"), "no-store");
    let details: Vec<_> = page
        .body
        .split("<details>")
        .skip(1)
        .map(|item| item.split_once("</details>").unwrap().0)
        .collect();
    assert_eq!(details.len(), 3, "all permissions start collapsed");
    for (scope, description) in [
        ("openid", "Identify your account."),
        ("hibi.time.read", "Read Hibi server time."),
        ("offline_access", "Renew access after closing the app."),
    ] {
        assert!(details.iter().any(|item| {
            item.contains(&format!("<summary><strong>{scope}</strong></summary>"))
                && item.contains(&format!("<span>{description}</span>"))
        }));
    }
    assert!(!page.body.contains("hibi.unrequested"));
    assert!(!page.body.contains("Do not display this permission."));
    assert!(page.body.contains(r#"href="./login.css""#));
    let css_url = Url::parse(&cloud.base)
        .unwrap()
        .join(&offline_path)
        .unwrap()
        .join("./login.css")
        .unwrap();
    let css = browser.get(&cloud.base, css_url.path()).await;
    assert_eq!(css.status, 200);
    assert_eq!(css.header("content-type"), "text/css; charset=utf-8");
    assert_eq!(css.body, browser.get(&cloud.base, "/login.css").await.body);
    let directives: Vec<_> = page
        .header("content-security-policy")
        .split(';')
        .map(str::trim)
        .collect();
    for directive in [
        "default-src 'none'",
        "style-src 'self' https://fonts.googleapis.com",
        "font-src https://fonts.gstatic.com",
        "form-action 'self' https://hibi.example.test",
        "frame-ancestors 'none'",
    ] {
        assert!(directives.contains(&directive), "missing CSP: {directive}");
    }
    assert!(!directives.iter().any(|part| part.starts_with("script-src")));
    assert_eq!(
        Browser::new()
            .post(
                &cloud.base,
                "/oauth2/authorize",
                &[
                    ("_csrf", &consent_field(&page, "_csrf")),
                    ("ticket", &consent_field(&page, "ticket")),
                    ("decision", "allow")
                ]
            )
            .await
            .status,
        403
    );
    let denied = consent_response(&browser, &home.base, &page, "deny").await;
    assert_eq!(authorize_value(&denied, "error"), "access_denied");
    assert_eq!(
        consent_response(&browser, &cloud.base, &page, "allow")
            .await
            .status,
        403
    );
    let unprivileged = serve(
        auth.hibi_config(redis.port, Role::Cloud, false, true),
        listen().await,
        Some(0),
    )
    .await;
    assert_eq!(
        authorize_value(
            &browser.get(&unprivileged.base, &offline_path).await,
            "error"
        ),
        "access_denied"
    );

    let code = offline_code(auth, &browser, &cloud.base).await;
    let code_only_alias = code.strip_prefix("o.").unwrap();
    invalid_grant(&auth.hibi_exchange(&home.base, code_only_alias).await);
    let initial = auth.hibi_exchange(&home.base, &code).await;
    let original = refresh_token(&initial);
    let initial_jwt = access_token(&initial);
    let initial_body = initial.json(200);
    assert!(initial_body["id_token"].is_string());
    assert_eq!(
        initial_body["scope"]
            .as_str()
            .unwrap()
            .split(' ')
            .collect::<BTreeSet<_>>(),
        BTreeSet::from(["openid", "hibi.time.read", "offline_access"])
    );
    invalid_grant(&auth.hibi_exchange(&cloud.base, &code).await);
    invalid_grant(&renew(&cloud.base, HIBI, &initial_jwt, None).await);
    invalid_grant(
        &renew(
            &cloud.base,
            HIBI,
            initial.json(200)["id_token"].as_str().unwrap(),
            None,
        )
        .await,
    );
    invalid_grant(&renew(&unprivileged.base, HIBI, &original, None).await);
    let widening = renew(&cloud.base, HIBI, &original, Some("openid email")).await;
    assert_eq!(widening.json(400)["error"], "invalid_scope");

    let family_key = refresh_key(&original);
    let deadline: u64 = redis.run(&["PEXPIRETIME", &family_key]).await;
    let previous_record: String = redis.run(&["GET", &family_key]).await;
    assert!(!previous_record.contains(original.rsplit('.').next().unwrap()));
    let narrowed = renew(&cloud.base, HIBI, &original, Some("hibi.time.read")).await;
    assert_eq!(narrowed.json(200)["scope"], "hibi.time.read");
    let successor = refresh_token(&narrowed);
    invalid_grant(&renew(&home.base, "other-native", &original, None).await);
    let unknown = format!("{}.{}", original.rsplit_once('.').unwrap().0, random());
    invalid_grant(&renew(&home.base, HIBI, &unknown, None).await);

    drop(cloud);
    let cloud = serve(
        auth.hibi_config(relay.port, Role::Cloud, true, true),
        rebind(cloud_addr).await,
        Some(0),
    )
    .await;
    let resumed = renew(&cloud.base, HIBI, &successor, None).await;
    let latest = refresh_token(&resumed);
    let jwt = access_token(&resumed);
    let body = resumed.json(200);
    assert_eq!(body["token_type"], "Bearer");
    assert_eq!(body["expires_in"], 300);
    assert_eq!(body["scope"], HIBI_SCOPE);
    assert!(body.get("id_token").is_none());
    assert_eq!(resumed.header("cache-control"), "no-store");
    let keys = auth
        .hibi_config(relay.port, Role::Cloud, true, true)
        .signing_key;
    for access in [&initial_jwt, &jwt] {
        let claims = keys
            .verify_audiences::<Value>(access, &auth.issuer, &["hibi-api"])
            .unwrap();
        assert_eq!(
            jsonwebtoken::decode_header(access).unwrap().typ.as_deref(),
            Some("at+jwt")
        );
        assert_eq!(claims["aud"], json!(["hibi-api"]));
        assert_eq!(claims["client_id"], HIBI);
        assert_eq!(claims["scope"], HIBI_SCOPE);
        assert_eq!(claims["sub"], SUBJECT);
    }
    assert!(jwt != initial_jwt, "rotation must issue a distinct JWT");
    assert_eq!(
        bearer(&home.base, "/userinfo", &jwt).await.json(200)["sub"],
        SUBJECT
    );
    assert!(redis.run::<String>(&["GET", &family_key]).await == previous_record);
    for index in 1..=2 {
        let key = format!("{family_key}:{index}");
        assert_eq!(redis.run::<u64>(&["PEXPIRETIME", &key]).await, deadline);
        assert!(redis.run::<u64>(&["STRLEN", &key]).await < 64);
    }

    let unrelated = new_refresh(auth, &browser, &cloud.base).await;
    let (first, second) = tokio::join!(
        renew(&cloud.base, HIBI, &unrelated, None),
        renew(&home.base, HIBI, &unrelated, None)
    );
    let (winner, replay) = if first.status == 200 {
        (first, second)
    } else {
        (second, first)
    };
    invalid_grant(&replay);
    invalid_grant(&renew(&cloud.base, HIBI, &refresh_token(&winner), None).await);
    let surviving = new_refresh(auth, &browser, &home.base).await;
    invalid_grant(&renew(&home.base, HIBI, &original, Some("email")).await);
    invalid_grant(&renew(&cloud.base, HIBI, &latest, None).await);
    assert_eq!(bearer(&home.base, "/userinfo", &jwt).await.status, 200);
    let surviving = refresh_token(&renew(&cloud.base, HIBI, &surviving, None).await);
    check_refresh_expiry(redis, auth, &browser).await;
    check_refresh_outage(redis, relay, auth, &cloud, &home, &browser, &surviving).await;
    let log = fs::read_to_string(diagnostics).expect("read private diagnostic capture");
    for sensitive in [
        &original,
        &successor,
        &latest,
        &surviving,
        &initial_jwt,
        &jwt,
        &code,
    ] {
        assert!(
            !log.contains(sensitive),
            "diagnostics disclose a refresh authorization value"
        );
    }
}

async fn check_refresh_expiry(redis: &mut RedisFixture, auth: &AuthFixture, browser: &Browser) {
    let mut config = auth.hibi_config(redis.port, Role::Cloud, true, true);
    config.state.refresh_idle_ttl = Duration::from_secs(1);
    config.state.refresh_absolute_ttl = Duration::from_secs(2);
    let server = serve(config, listen().await, Some(0)).await;
    let idle = new_refresh(auth, browser, &server.base).await;
    let idle_key = refresh_key(&idle);
    let end: i64 = redis.run(&["PEXPIRETIME", &idle_key]).await;
    wait(
        WAIT,
        "refresh idle deadline elapses before absolute expiry",
        async || {
            let remaining: i64 = redis.run(&["PTTL", &idle_key]).await;
            (0 < remaining && remaining < 900).then_some(())
        },
    )
    .await;
    invalid_grant(&renew(&server.base, HIBI, &idle, None).await);
    assert_eq!(redis.run::<i64>(&["PEXPIRETIME", &idle_key]).await, end);
    let absolute = new_refresh(auth, browser, &server.base).await;
    let current = refresh_token(&renew(&server.base, HIBI, &absolute, None).await);
    let absolute_key = refresh_key(&absolute);
    let marker = format!("{absolute_key}:1");
    wait(
        WAIT,
        "refresh family and marker expire together",
        async || (redis.run::<u64>(&["EXISTS", &absolute_key, &marker]).await == 0).then_some(()),
    )
    .await;
    invalid_grant(&renew(&server.base, HIBI, &current, None).await);
}

async fn check_refresh_outage(
    redis: &mut RedisFixture,
    relay: &Relay,
    auth: &AuthFixture,
    cloud: &Server,
    home: &Server,
    browser: &Browser,
    surviving: &str,
) {
    let code = offline_code(auth, browser, &cloud.base).await;
    let before = redis.keys("auth-rust:g:*:refresh:*").await;
    let mutations = || relay.faults.refresh_mutations.load(Ordering::SeqCst);
    let start = mutations();
    relay.faults.drop_refresh.store(true, Ordering::SeqCst);
    unavailable_without_cookie(&auth.hibi_exchange(&cloud.base, &code).await);
    assert_eq!(
        mutations(),
        start + 1,
        "no retry after unconfirmed family creation"
    );
    let after = redis.keys("auth-rust:g:*:refresh:*").await;
    assert!(before.is_subset(&after) && after.len() == before.len() + 1);
    invalid_grant(&auth.hibi_exchange(&home.base, &code).await);

    let existing = new_refresh(auth, browser, &cloud.base).await;
    let family = refresh_key(&existing);
    let start = mutations();
    relay.faults.drop_refresh.store(true, Ordering::SeqCst);
    unavailable_without_cookie(&renew(&home.base, HIBI, &existing, None).await);
    assert_eq!(
        mutations(),
        start + 1,
        "no retry after unconfirmed rotation"
    );
    assert_eq!(
        redis.run::<u64>(&["EXISTS", &format!("{family}:1")]).await,
        1
    );
    invalid_grant(&renew(&cloud.base, HIBI, &existing, None).await);
    assert_eq!(redis.run::<u64>(&["EXISTS", &family]).await, 0);

    let code = offline_code(auth, browser, &cloud.base).await;
    let before = redis.keys("auth-rust:g:*:refresh:*").await;
    relay.partition(true);
    for end in [&cloud.base, &home.base, &home.base, &home.base] {
        unavailable_without_cookie(&renew(end, HIBI, surviving, None).await);
    }
    assert_eq!(health(&home.base).await.1["mode"], "ISOLATED");
    unavailable_without_cookie(&auth.hibi_exchange(&home.base, &code).await);
    let local = Browser::new();
    auth.sign_in(&local, &home.base).await;
    unavailable_without_cookie(
        &local
            .get(
                &home.base,
                &auth.hibi_authorize(HIBI_OFFLINE_SCOPE, Some("consent")),
            )
            .await,
    );
    let code_only = authorize_value(
        &local
            .get(&home.base, &auth.hibi_authorize(HIBI_SCOPE, None))
            .await,
        "code",
    );
    assert!(
        auth.hibi_exchange(&home.base, &code_only)
            .await
            .json(200)
            .get("refresh_token")
            .is_none()
    );
    assert!(redis.keys("auth-rust:g:*:refresh:*").await == before);
    relay.partition(false);
    redis.run::<u64>(&["INCR", GENERATION]).await;
    invalid_grant(&renew(&cloud.base, HIBI, surviving, None).await);
    assert_eq!(
        redis.run::<u64>(&["EXISTS", &refresh_key(surviving)]).await,
        1
    );
}

fn access_token(reply: &Reply) -> String {
    reply.json(200)["access_token"]
        .as_str()
        .filter(|token| !token.is_empty())
        .expect("token response has access_token")
        .to_owned()
}

async fn expire(redis: &mut RedisFixture, key: &str) {
    assert_eq!(
        redis.run::<u64>(&["PEXPIRE", key, "50"]).await,
        1,
        "fixture record must exist before expiring it"
    );
    wait(WAIT, "Redis TTL removes the record", async || {
        (redis.run::<u64>(&["EXISTS", key]).await == 0).then_some(())
    })
    .await;
}

async fn check_redis_boundaries(redis: &mut RedisFixture) {
    assert_eq!(redis.run::<String>(&["GET", JAVA_KEY]).await, "untouched");
    assert!(
        redis.keys("auth:*").await == BTreeSet::from([JAVA_KEY.to_owned()]),
        "Rust must leave the Java keyspace unchanged"
    );
    assert!(
        redis.clean_acl_log().await,
        "Rust must not attempt commands outside its scoped ACL"
    );
}

async fn outage(
    redis: &mut RedisFixture,
    relay: &Relay,
    auth: &AuthFixture,
    cloud: &str,
    home: &str,
) -> Browser {
    let connected = Browser::new();
    auth.sign_in(&connected, cloud).await;
    assert_eq!(
        connected.get(home, "/session").await.status,
        200,
        "Home accepts a connected browser before the outage"
    );

    assert_eq!(
        redis
            .run::<String>(&["SET", GATE, "fixture-owner", "PX", "10000"])
            .await,
        "OK"
    );
    for _ in 0..3 {
        unavailable_without_cookie(&connected.get(home, "/session").await);
    }
    assert_eq!(redis.run::<u64>(&["DEL", GATE]).await, 1);
    assert_eq!(
        connected.get(home, "/session").await.status,
        200,
        "the gate is not a transport outage and cannot isolate Home"
    );

    const PATTERN: &str = "auth-rust:g:2:session:*";
    let before = redis.keys(PATTERN).await;
    relay.faults.drop_write.store(true, Ordering::SeqCst);
    let ambiguous = Browser::new().get(home, "/login/csrf").await;
    unavailable_without_cookie(&ambiguous);
    assert!(
        relay.faults.write_lost.load(Ordering::SeqCst),
        "the relay must lose a Redis-confirmed write response"
    );
    let after = redis.keys(PATTERN).await;
    assert!(
        before.is_subset(&after) && after.len() == before.len() + 1,
        "Redis applies the ambiguous write exactly once"
    );

    relay.partition(true);
    unavailable_without_cookie(&connected.get(home, "/login/csrf").await);
    redirect(
        &connected.get(home, "/session").await,
        home,
        "/login",
        "isolated Home rejects the connected cookie",
    );
    for path in ["/oauth2/authorization/google", "/login/oauth2/code/google"] {
        unavailable_without_cookie(&connected.get(home, path).await);
    }
    let isolated = Browser::new();
    let response = isolated.get(home, "/login/csrf").await;
    let fields = response.json(200);
    assert!(
        rust_cookie(&response).starts_with("l."),
        "Home selects a local epoch during isolation"
    );
    auth.login(
        &isolated,
        home,
        fields["parameterName"].as_str().unwrap(),
        fields["token"].as_str().unwrap(),
    )
    .await;
    assert_eq!(
        isolated.get(home, "/session").await.status,
        200,
        "isolated Home session remains usable"
    );
    for _ in 0..3 {
        unavailable_without_cookie(&isolated.get(cloud, "/login/csrf").await);
    }
    unavailable_without_cookie(
        &Browser::new()
            .post(cloud, TOKEN, &[("grant_type", "client_credentials")])
            .await,
    );
    assert_eq!(
        Browser::new().get(cloud, "/oauth2/jwks").await.status,
        200,
        "Cloud keeps public signing keys available"
    );
    assert!(
        redis.keys(PATTERN).await == after,
        "isolated Home login must not touch the connected namespace"
    );
    isolated
}

async fn recovery(
    redis: &mut RedisFixture,
    relay: &Relay,
    auth: &AuthFixture,
    cloud: &str,
    home_addr: SocketAddr,
) {
    let home = auth
        .role(rebind(home_addr).await, relay.port, Role::Home, true)
        .await;
    wait_isolated(&home.base).await;
    relay.partition(false);
    wait_gate(redis).await;
    assert_eq!(
        redis.run::<u64>(&["EXISTS", LEASE]).await,
        1,
        "recovery gate requires a live lease"
    );
    assert_eq!(
        redis.run::<u64>(&["GET", GENERATION]).await,
        2,
        "recovery starts draining before advancing the generation"
    );
    unavailable_without_cookie(&Browser::new().get(cloud, "/login/csrf").await);
    assert_eq!(
        health(cloud).await.0,
        503,
        "Cloud is unready during the drain"
    );
    assert_eq!(
        health(&home.base).await.0,
        503,
        "Home is unready during the drain"
    );
    assert_eq!(
        Browser::new()
            .get(&home.base, "/actuator/health/liveness")
            .await
            .status,
        200,
        "drain does not affect liveness"
    );
    drop(home); // Simulate a stopped recovery owner while the lease and gate are live.
    wait(
        WAIT,
        "the stopped recovery owner's gate and lease expire",
        async || (redis.run::<u64>(&["EXISTS", LEASE, GATE]).await == 0).then_some(()),
    )
    .await;
    assert_eq!(
        redis.run::<u64>(&["GET", GENERATION]).await,
        2,
        "an expired gate cannot advance the generation"
    );
    let connected = Browser::new();
    auth.sign_in(&connected, cloud).await;
    assert_eq!(
        health(cloud).await.0,
        200,
        "Cloud is ready after gate expiration"
    );
    let old_code = auth.code(&connected, cloud, "openid email").await;
    assert!(old_code.starts_with("r.2."));

    relay.partition(true);
    let home = auth
        .role(rebind(home_addr).await, relay.port, Role::Home, true)
        .await;
    wait_isolated(&home.base).await;
    let isolated = Browser::new();
    auth.sign_in(&isolated, &home.base).await;
    let local_code = auth.code(&isolated, &home.base, "openid email").await;
    assert!(local_code.starts_with("l."));
    relay.faults.drop_advance.store(true, Ordering::SeqCst);
    relay.partition(false);
    // Wait for a real successful background probe, not an assumed probe tick.
    wait(
        WAIT,
        "Home observes Redis again while still isolated",
        async || {
            let (_, details) = health(&home.base).await;
            (details["mode"] == "ISOLATED" && details["redisReachable"] == true).then_some(())
        },
    )
    .await;
    assert_eq!(
        redis.run::<u64>(&["EXISTS", GATE]).await,
        0,
        "brief Redis success is insufficient to start recovery"
    );
    wait_gate(redis).await;
    assert_eq!(
        redis.run::<u64>(&["GET", GENERATION]).await,
        2,
        "drain must finish before the generation advances"
    );
    assert_eq!(health(&home.base).await.1["mode"], "RECOVERING");
    unavailable_without_cookie(&connected.get(cloud, "/session").await);
    unavailable_without_cookie(&isolated.get(&home.base, "/session").await);

    wait(
        WAIT,
        "the relay loses the reply to a committed generation advance",
        async || {
            relay
                .faults
                .advance_lost
                .load(Ordering::SeqCst)
                .then_some(())
        },
    )
    .await;
    wait(
        WAIT,
        "Home observes the committed generation and becomes ready",
        async || {
            let (status, details) = health(&home.base).await;
            (status == 200 && details["generation"] == 3 && details["mode"] == "CONNECTED")
                .then_some(())
        },
    )
    .await;
    assert_eq!(
        redis.run::<u64>(&["GET", GENERATION]).await,
        3,
        "recovery advances the generation once"
    );
    assert_eq!(
        redis.run::<u64>(&["EXISTS", GATE, LEASE]).await,
        0,
        "committed advance releases the gate and lease"
    );
    redirect(
        &isolated.get(&home.base, "/session").await,
        &home.base,
        "/login",
        "recovery discards the isolated epoch",
    );
    redirect(
        &connected.get(cloud, "/session").await,
        cloud,
        "/login",
        "recovery fences off the previous connected session",
    );
    for code in [&local_code, &old_code] {
        invalid_grant(&auth.exchange(&home.base, code).await);
    }
    auth.sign_in(&connected, &home.base).await;
    assert_eq!(
        connected.get(cloud, "/session").await.status,
        200,
        "the fresh generation is shared between both roles"
    );
    let metrics = Browser::new().get(&home.base, METRICS).await;
    assert_eq!(metrics.status, 200);
    check_recovery_metrics(&metrics.body);

    let old_key = format!("auth-rust:g:2:code:{old_code}");
    assert!(
        redis.run::<i64>(&["PTTL", &old_key]).await > 0,
        "unredeemed fenced record retains a bounded TTL"
    );
    expire(redis, &old_key).await;
    assert_eq!(
        relay.faults.advances.load(Ordering::SeqCst),
        1,
        "the advance command was never replayed"
    );
    assert_eq!(
        redis.run::<u64>(&["GET", GENERATION]).await,
        3,
        "obsolete record cleanup cannot alter the current generation"
    );
}

async fn wait_isolated(home: &str) {
    wait(
        WAIT,
        "Home background probes enter isolation without auth traffic",
        async || {
            let (status, details) = health(home).await;
            (status == 200 && details["mode"] == "ISOLATED").then_some(())
        },
    )
    .await;
}

async fn wait_gate(redis: &mut RedisFixture) {
    wait(
        WAIT,
        "stable Redis connectivity establishes a recovery gate",
        async || (redis.run::<u64>(&["EXISTS", GATE]).await == 1).then_some(()),
    )
    .await;
}

fn check_recovery_metrics(metrics: &str) {
    const LABELS: &str = "application=\"authorization-server\",role=\"HOME\"";
    let unavail = format!("http_server_requests_seconds_count{{{LABELS},status=\"503\"}} ");
    assert!(
        metrics.lines().any(|line| line
            .strip_prefix(&unavail)
            .and_then(|value| value.parse::<u64>().ok())
            .is_some_and(|n| n > 0)),
        "existing alerts can see transient HTTP 503s"
    );
    for line in [
        format!("authorization_state_generation{{{LABELS}}} 3"),
        format!("authorization_state_mode{{{LABELS},mode=\"CONNECTED\"}} 1"),
        format!("authorization_state_recovery_total{{{LABELS},outcome=\"success\"}} 1"),
        format!(
            "authorization_state_transitions_total{{{LABELS},from=\"ISOLATED\",to=\"RECOVERING\"}} 1"
        ),
    ] {
        assert!(
            metrics.lines().any(|metric| metric == line),
            "expected metric: {line}"
        );
    }
}

struct JavaFixture<'a> {
    image: &'a str,
    files: TempDir,
    auth: &'a AuthFixture,
    redis_port: u16,
}

impl<'a> JavaFixture<'a> {
    fn new(image: &'a str, auth: &'a AuthFixture, redis_port: u16) -> Self {
        let files = TempDir::new();
        let key = files.path().join("issuer.pem");
        // Same synthetic issuer key as Rust's config fixture; mounted read-only.
        fs::write(&key, crate::keys::fixture_pem()).expect("write the fixture signing key");
        fs::set_permissions(key, fs::Permissions::from_mode(0o444))
            .expect("fixture key must be readable by the Java runtime UID");
        Self {
            image,
            files,
            auth,
            redis_port,
        }
    }

    async fn start(&self, address: SocketAddr, role: Role) -> Container {
        let redis_port = self.redis_port.to_string();
        let mut settings = self
            .auth
            .env(&redis_port, role, (JAVA_USER, &self.auth.java_redis));
        let mut spring = self.auth.catalog.clone();
        spring["identity"]["issuer"] = json!(self.auth.issuer);
        spring["identity"]["signing-key-location"] = json!("file:/run/fixture-key.pem");
        spring["identity"]["clients"]["app"]["secret"] = json!(self.auth.app_secret);
        spring["server"] = json!({"address": "127.0.0.1", "port": address.port()});
        let spring = spring.to_string();
        settings.extend([
            ("AUTH_STATE_REDIS_NAMESPACE", "auth"),
            ("MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED", "false"),
            ("SPRING_APPLICATION_JSON", spring.as_str()),
        ]);
        let env_file = self.files.path().join(format!("{role:?}.env"));
        {
            use std::io::Write;
            let mut file = fs::OpenOptions::new()
                .write(true)
                .truncate(true)
                .create(true)
                .mode(0o600)
                .open(&env_file)
                .expect("open private fixture env file");
            for (key, value) in settings {
                writeln!(file, "{key}={value}").expect("write private fixture env file");
            }
        }
        let path = self.files.path().join("issuer.pem");
        let mount = format!(
            "type=bind,src={},dst=/run/fixture-key.pem,readonly",
            path.display()
        );
        // The Java image and the Rust edge can reach only the disposable Redis
        // address configured above. Java itself binds to 127.0.0.1.
        let description = format!("start Java {role:?} rollback fixture");
        let container = Container::start(
            &[
                "--network",
                "host",
                "--read-only",
                "--cap-drop",
                "ALL",
                "--security-opt",
                "no-new-privileges",
                "--tmpfs",
                "/tmp:rw,noexec,nosuid,size=64m",
                "--env-file",
                env_file.to_str().unwrap(),
                "--mount",
                &mount,
            ],
            &[self.image],
            &description,
        );
        let client = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(2))
            .build()
            .expect("create Java readiness probe");
        let url = format!("http://{address}{READINESS}");
        wait(
            Duration::from_secs(25),
            &format!("published Java {role:?} readiness"),
            async || {
                let response = client.get(&url).send().await.ok()?;
                (response.status() == 200).then_some(())
            },
        )
        .await;
        container
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "requires local Linux Docker, preloaded REDIS_IMAGE, and preloaded manifest-digest AUTH_ROLLBACK_IMAGE"]
async fn mixed_edge_rollback() {
    let image = env::var("AUTH_ROLLBACK_IMAGE")
        .expect("set AUTH_ROLLBACK_IMAGE to the preloaded Java manifest digest");
    require_local_image(&image, "AUTH_ROLLBACK_IMAGE");
    let mut redis = RedisFixture::start().await;
    let cloud_listener = listen().await;
    let home_listener = listen().await;
    let cloud_addr = cloud_listener.local_addr().unwrap();
    let home_addr = home_listener.local_addr().unwrap();
    let cloud = base(&cloud_listener);
    let home = base(&home_listener);
    let auth = AuthFixture::new(cloud.clone());
    redis.seed_acl(&auth).await;
    let java = JavaFixture::new(&image, &auth, redis.port);
    drop(cloud_listener);
    let _cloud_java = java.start(cloud_addr, Role::Cloud).await;

    drop(home_listener);
    let home_java = java.start(home_addr, Role::Home).await;
    let legacy_session = Browser::new();
    let response = legacy_session.get(&home, "/login/csrf").await;
    assert_eq!(
        response.status, 200,
        "published Java Home could not establish a Redis-backed CSRF/session (known native Redis session-save failure returns 500); rollback is not verified"
    );
    let fields = response.json(200);
    auth.login(
        &legacy_session,
        &home,
        fields["parameterName"].as_str().unwrap(),
        fields["token"].as_str().unwrap(),
    )
    .await;
    assert_eq!(
        legacy_session.get(&cloud, "/session").await.status,
        200,
        "Java Cloud reads a connected Java Home session"
    );
    let legacy_code = auth.code(&legacy_session, &home, "openid").await;
    let legacy_machine = machine_token(&auth, &home).await;
    drop(home_java);

    let rust = auth
        .role(rebind(home_addr).await, redis.port, Role::Home, false)
        .await;
    must_sign_in(&legacy_session, &rust.base).await;
    invalid_grant(&auth.exchange(&rust.base, &legacy_code).await);
    accepts_machine(&rust.base, &legacy_machine).await;
    let rust_session = Browser::new();
    auth.sign_in(&rust_session, &rust.base).await;
    let rust_code = auth.code(&rust_session, &rust.base, "openid").await;
    let rust_machine = machine_token(&auth, &rust.base).await;
    must_sign_in(&rust_session, &cloud).await;
    invalid_grant(&auth.exchange(&cloud, &rust_code).await);
    accepts_machine(&cloud, &rust_machine).await;
    assert_eq!(
        legacy_session.get(&cloud, "/session").await.status,
        200,
        "Java Cloud was never switched"
    );
    drop(rust);
    drop(rebind(home_addr).await);

    let _restored_home = java.start(home_addr, Role::Home).await;
    assert_eq!(
        legacy_session.get(&home, "/session").await.status,
        200,
        "restored Java Home resumes its original Redis session"
    );
    access_token(&auth.exchange(&home, &legacy_code).await);
    must_sign_in(&rust_session, &home).await;
    invalid_grant(&auth.exchange(&home, &rust_code).await);
    accepts_machine(&home, &rust_machine).await;
    assert!(
        !redis.keys("auth:*").await.is_empty() && !redis.keys("auth-rust:*").await.is_empty(),
        "both state namespaces survive rollback"
    );
    assert!(
        redis.clean_acl_log().await,
        "both implementations respect their Redis ACLs"
    );
}

async fn machine_token(auth: &AuthFixture, base: &str) -> String {
    let basic = BASE64_STANDARD.encode(format!("grafana-api:{}", auth.machine_secret));
    access_token(
        &Browser::new()
            .send(
                Method::POST,
                base,
                TOKEN,
                Some(&[
                    ("grant_type", "client_credentials"),
                    ("scope", "grafana.api"),
                ]),
                &[("Authorization", &format!("Basic {basic}"))],
            )
            .await,
    )
}

async fn accepts_machine(base: &str, token: &str) {
    let response = bearer(base, FORWARD_AUTH, token).await;
    assert_eq!(
        response.status, 204,
        "other implementation must accept the machine JWT"
    );
    assert_eq!(response.header("X-WEBAUTH-USER"), "service:grafana-api");
}

async fn must_sign_in(browser: &Browser, base: &str) {
    let response = browser
        .send(
            Method::GET,
            base,
            "/session",
            None,
            &[("Accept", "text/html")],
        )
        .await;
    if response.status != 401 {
        redirect(
            &response,
            base,
            "/login",
            "foreign session must require a new login",
        );
    }
}
