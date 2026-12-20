use axum::{
    Json, Router,
    body::Bytes,
    extract::State,
    http::{HeaderMap, StatusCode, Uri, header},
    response::{IntoResponse, Response},
    routing::get,
};
use chrono::{SecondsFormat, Utc};
use jsonwebtoken::{
    Algorithm, DecodingKey, Validation, decode, decode_header,
    jwk::{AlgorithmParameters, JwkSet, KeyAlgorithm, PublicKeyUse},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{collections::HashMap, env, ffi::OsStr, fs::File, io::Read, net::Ipv4Addr, sync::Arc};

mod api;
mod catalog;
mod database;
mod deletion_journal;
mod deletion_web;
mod google_auth;
mod google_keys;
mod google_sessions;
mod session_store;
mod shopping_catalog;

const AUDIENCE: &str = "hibi-api";
const CLIENT: &str = "hibi-android";
const SCOPE: &str = "hibi.time.read";
const PATH: &str = "/api/v1/time";
const ASSETLINKS_PATH: &str = "/.well-known/assetlinks.json";
const ASSETLINKS_LIMIT: usize = 65_536;

fn is_android_app_link(statement: &Value) -> bool {
    let target = &statement["target"];
    statement
        .as_object()
        .is_some_and(|fields| fields.len() == 2)
        && matches!(
            statement["relation"].as_array().map(Vec::as_slice),
            Some([relation]) if relation == "delegate_permission/common.handle_all_urls"
        )
        && target.as_object().is_some_and(|fields| fields.len() == 3)
        && target["namespace"] == "android_app"
        && target["package_name"].as_str().is_some_and(|package| {
            package.contains('.')
                && package.split('.').all(|segment| {
                    let mut bytes = segment.bytes();
                    bytes.next().is_some_and(|byte| byte.is_ascii_alphabetic())
                        && bytes.all(|byte| byte.is_ascii_alphanumeric() || byte == b'_')
                })
        })
        && target["sha256_cert_fingerprints"]
            .as_array()
            .is_some_and(|fingerprints| {
                !fingerprints.is_empty()
                    && fingerprints.iter().all(|fingerprint| {
                        fingerprint.as_str().is_some_and(|value| {
                            value.len() == 95
                                && value.split(':').all(|pair| {
                                    pair.len() == 2 && pair.bytes().all(|b| b.is_ascii_hexdigit())
                                })
                        })
                    })
            })
}

fn read_assetlinks(input: impl Read) -> Result<Bytes, &'static str> {
    let mut bytes = Vec::new();
    input
        .take(ASSETLINKS_LIMIT as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "could not read HIBI_ASSETLINKS_FILE")?;
    if bytes.len() > ASSETLINKS_LIMIT {
        return Err("HIBI_ASSETLINKS_FILE exceeds size limit");
    }
    let statements: Vec<Value> =
        serde_json::from_slice(&bytes).map_err(|_| "invalid HIBI_ASSETLINKS_FILE document")?;
    if statements.is_empty() || !statements.iter().all(is_android_app_link) {
        return Err("HIBI_ASSETLINKS_FILE must contain Android App Link statements");
    }
    // Serve the validated JSON, not the original bytes (which may contain duplicate keys).
    serde_json::to_vec(&statements)
        .map(Bytes::from)
        .map_err(|_| "could not serialize HIBI_ASSETLINKS_FILE document")
}

fn load_assetlinks(configured: Option<&OsStr>) -> Result<Option<Bytes>, &'static str> {
    configured
        .map(|path| {
            let file = File::open(path).map_err(|_| "could not open HIBI_ASSETLINKS_FILE")?;
            read_assetlinks(file)
        })
        .transpose()
}

trait LoginIdentityProvider: Send + Sync {
    fn verify(&self, headers: &HeaderMap) -> Option<VerifiedLogin>;
}

struct VerifiedLogin {
    issuer: String,
    subject: String,
    scope: String,
    #[cfg(test)]
    issued_at: u64,
}

fn bearer(headers: &HeaderMap) -> Option<&str> {
    let mut values = headers.get_all(header::AUTHORIZATION).iter();
    let (scheme, token) = values.next()?.to_str().ok()?.split_once(' ')?;
    (values.next().is_none() && scheme.eq_ignore_ascii_case("Bearer") && !token.is_empty())
        .then_some(token)
}

struct CalciferOidc {
    keys: HashMap<String, DecodingKey>,
    validation: Validation,
}

#[derive(Deserialize)]
struct Claims {
    client_id: String,
    aud: Vec<String>,
    iss: String,
    sub: String,
    iat: u64,
    #[serde(default)]
    scope: String,
}

impl CalciferOidc {
    fn new(issuer: &str, jwks: JwkSet) -> Result<Self, &'static str> {
        let mut keys = HashMap::new();
        for key in jwks.keys {
            if !matches!(&key.algorithm, AlgorithmParameters::RSA(_))
                || key
                    .common
                    .key_algorithm
                    .is_some_and(|alg| alg != KeyAlgorithm::RS256)
                || key
                    .common
                    .public_key_use
                    .as_ref()
                    .is_some_and(|use_| *use_ != PublicKeyUse::Signature)
            {
                continue;
            }
            let kid = key
                .common
                .key_id
                .as_ref()
                .filter(|kid| !kid.is_empty())
                .ok_or("missing signing key ID")?;
            let decoder = DecodingKey::from_jwk(&key).map_err(|_| "invalid RSA signing key")?;
            if keys.insert(kid.clone(), decoder).is_some() {
                return Err("duplicate signing key ID");
            }
        }
        if keys.is_empty() {
            return Err("no trusted RS256 signing keys");
        }
        let mut validation = Validation::new(Algorithm::RS256);
        validation.set_issuer(&[issuer]);
        validation.set_audience(&[AUDIENCE]);
        validation.set_required_spec_claims(&["exp", "nbf", "iss", "aud", "sub"]);
        validation.validate_nbf = true;
        validation.leeway = 0;
        validation.reject_tokens_expiring_in_less_than = 1;
        Ok(Self { keys, validation })
    }
}

impl LoginIdentityProvider for CalciferOidc {
    fn verify(&self, headers: &HeaderMap) -> Option<VerifiedLogin> {
        let jwt = bearer(headers)?;
        let header = decode_header(jwt).ok()?;
        if header.alg != Algorithm::RS256 || header.typ.as_deref() != Some("at+jwt") {
            return None;
        }
        let key = self.keys.get(header.kid.as_ref()?)?;
        let claims = decode::<Claims>(jwt, key, &self.validation).ok()?.claims;
        (claims.client_id == CLIENT
            && claims.aud == [AUDIENCE]
            && !claims.sub.is_empty()
            && claims.iat <= jsonwebtoken::get_current_timestamp())
        .then_some(VerifiedLogin {
            issuer: claims.iss,
            subject: claims.sub,
            scope: claims.scope,
            #[cfg(test)]
            issued_at: claims.iat,
        })
    }
}

async fn time(
    State(identity): State<Arc<dyn LoginIdentityProvider>>,
    headers: HeaderMap,
) -> Response {
    let mut response = match identity.verify(&headers) {
        None => (
            StatusCode::UNAUTHORIZED,
            [(header::WWW_AUTHENTICATE, "Bearer")],
            Json(json!({"error": "unauthorized"})),
        )
            .into_response(),
        Some(claims)
            if !claims
                .scope
                .split_ascii_whitespace()
                .any(|scope| scope == SCOPE) =>
        {
            (
                StatusCode::FORBIDDEN,
                Json(json!({"error": "insufficient_scope"})),
            )
                .into_response()
        }
        Some(_) => timestamp().into_response(),
    };
    deprecate_time(&mut response);
    response
}

fn timestamp() -> Json<Value> {
    Json(json!({"timestamp": Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true)}))
}

fn deprecate_time(response: &mut Response) {
    let headers = response.headers_mut();
    headers.insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    // RFC 9745 Structured Field Date: 2026-12-07 at 00:00 UTC.
    headers.insert(
        "deprecation",
        header::HeaderValue::from_static("@1796601600"),
    );
}

fn app(identity: Arc<dyn LoginIdentityProvider>, assetlinks: Option<Bytes>) -> Router {
    public_app(assetlinks).merge(Router::new().route(PATH, get(time)).with_state(identity))
}

fn public_app(assetlinks: Option<Bytes>) -> Router {
    // For local probes only; do not expose this route through public ingress.
    let mut router = Router::new().route("/healthz", get(|| async { StatusCode::NO_CONTENT }));
    if let Some(document) = assetlinks {
        router = router.route(
            ASSETLINKS_PATH,
            get(move || async move {
                (
                    [
                        (header::CONTENT_TYPE, "application/json"),
                        (header::CACHE_CONTROL, "public, max-age=300"),
                    ],
                    document,
                )
            }),
        );
    }
    router.merge(catalog::router())
}

fn bind_addr(configured: Option<&OsStr>) -> Result<Ipv4Addr, &'static str> {
    match configured {
        None => Ok(Ipv4Addr::LOCALHOST),
        Some(value) => value
            .to_str()
            .and_then(|value| value.parse().ok())
            .ok_or("HIBI_BIND_ADDR must be an IPv4 address"),
    }
}

fn load_jwks(path: &OsStr) -> Result<JwkSet, Box<dyn std::error::Error>> {
    let mut input = Vec::new();
    File::open(path)
        .map_err(|_| "could not open configured JWKS")?
        .take(65_537)
        .read_to_end(&mut input)
        .map_err(|_| "could not read configured JWKS")?;
    if input.len() > 65_536 {
        return Err("JWKS exceeds size limit".into());
    }
    serde_json::from_slice(&input).map_err(|_| "invalid JWKS document".into())
}

fn legacy_identity() -> Result<Arc<dyn LoginIdentityProvider>, Box<dyn std::error::Error>> {
    let issuer = env::var("HIBI_ISSUER")?;
    let uri: Uri = issuer.parse().map_err(|_| "invalid issuer URL")?;
    if uri.scheme_str() != Some("https") || uri.host().is_none() || uri.query().is_some() {
        return Err("expected HTTPS issuer URL".into());
    }
    // Mount a trusted public issuer JWKS; never follow a token-supplied URL.
    let jwks = load_jwks(&env::var_os("HIBI_JWKS_FILE").ok_or("missing HIBI_JWKS_FILE")?)?;
    Ok(Arc::new(CalciferOidc::new(&issuer, jwks)?))
}

enum AuthMode {
    Legacy(Arc<dyn LoginIdentityProvider>),
    Google {
        verifier: Arc<google_auth::GoogleVerifier>,
        deletion_web: Option<Box<deletion_web::Config>>,
        keys: google_keys::Config,
        open_signup: bool,
    },
    #[cfg(feature = "android-test-fixture")]
    GoogleFixture(Arc<google_auth::GoogleVerifier>),
}

#[cfg(feature = "android-test-fixture")]
fn fixture_database(
    bind: Ipv4Addr,
    url: &str,
) -> Result<sqlx::postgres::PgConnectOptions, &'static str> {
    let options: sqlx::postgres::PgConnectOptions =
        url.parse().map_err(|_| "invalid fixture database")?;
    if bind != Ipv4Addr::LOCALHOST
        || url.contains('?')
        || options.get_host() != "127.0.0.1"
        || options.get_database() != Some("hibi_google_fixture")
        || options.get_socket().is_some()
    {
        return Err(
            "Google fixture requires a loopback listener and the disposable hibi_google_fixture database",
        );
    }
    // Never use an address override inherited from PGHOSTADDR.
    Ok(options.hostaddr(Ipv4Addr::LOCALHOST))
}

fn auth_mode() -> Result<AuthMode, Box<dyn std::error::Error>> {
    if env::var_os("HIBI_LINK_UNTIL").is_some() {
        return Err("HIBI_LINK_UNTIL is no longer supported".into());
    }
    match env::var("HIBI_AUTH_MODE").as_deref() {
        Err(env::VarError::NotPresent) | Ok("legacy") => Ok(AuthMode::Legacy(legacy_identity()?)),
        Ok("google") => {
            let open_signup = match env::var("HIBI_GOOGLE_SIGNUP").as_deref() {
                Err(env::VarError::NotPresent) | Ok("private") => false,
                Ok("open") => true,
                _ => return Err("HIBI_GOOGLE_SIGNUP must be private or open".into()),
            };
            let client_id = env::var("HIBI_GOOGLE_SERVER_CLIENT_ID")
                .map_err(|_| "missing HIBI_GOOGLE_SERVER_CLIENT_ID")?;
            let android_id = env::var("HIBI_GOOGLE_ANDROID_CLIENT_ID")
                .map_err(|_| "missing HIBI_GOOGLE_ANDROID_CLIENT_ID")?;
            let proxy =
                env::var("HIBI_GOOGLE_KEYS_PROXY").map_err(|_| "missing HIBI_GOOGLE_KEYS_PROXY")?;
            let verifier = Arc::new(google_auth::GoogleVerifier::new(&client_id, &android_id)?);
            let deletion_web = match (
                env::var("HIBI_GOOGLE_DELETION_WEB_CLIENT_ID"),
                env::var_os("HIBI_GOOGLE_DELETION_WEB_CLIENT_SECRET_FILE"),
            ) {
                (Ok(client_id), Some(path)) => Some(Box::new(deletion_web::Config::new(
                    verifier.deletion_web_audience(&client_id)?,
                    std::path::Path::new(&path),
                    &proxy,
                )?)),
                (Err(env::VarError::NotPresent), None) => None,
                _ => {
                    return Err(
                        "web deletion requires a dedicated client ID and secret file".into(),
                    );
                }
            };
            Ok(AuthMode::Google {
                verifier,
                deletion_web,
                keys: google_keys::Config::new(&proxy)?,
                open_signup,
            })
        }
        #[cfg(feature = "android-test-fixture")]
        Ok("google-fixture") => {
            let verifier = Arc::new(google_auth::GoogleVerifier::new(
                "123456789-fixture-server.apps.googleusercontent.com",
                "123456789-fixture-android.apps.googleusercontent.com",
            )?);
            let keys = env::var_os("HIBI_GOOGLE_FIXTURE_JWKS_FILE")
                .ok_or("missing HIBI_GOOGLE_FIXTURE_JWKS_FILE")?;
            verifier.set_keys(
                load_jwks(&keys)?,
                jsonwebtoken::get_current_timestamp() + 3600,
            )?;
            Ok(AuthMode::GoogleFixture(verifier))
        }
        _ => Err("invalid HIBI_AUTH_MODE".into()),
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum DeletionMode {
    Required,
    DatabaseOnly,
    Unmanaged,
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = env::args_os().skip(1).collect();
    let database_url = env::var("HIBI_DATABASE_URL").map_err(|_| "missing HIBI_DATABASE_URL")?;
    let mode = match env::var("HIBI_DELETION_JOURNAL_MODE").as_deref() {
        Ok("required") => DeletionMode::Required,
        Ok("database-only") => DeletionMode::DatabaseOnly,
        Ok("unmanaged") => DeletionMode::Unmanaged,
        _ => {
            return Err(
                "HIBI_DELETION_JOURNAL_MODE must be required, database-only or unmanaged".into(),
            );
        }
    };
    let journal = deletion_journal::Store::from_env().await?;
    match (mode, &journal) {
        (DeletionMode::Required, None) => {
            return Err("missing deletion journal configuration".into());
        }
        (DeletionMode::DatabaseOnly, Some(_)) => {
            return Err("database-only mode does not allow a deletion journal".into());
        }
        (DeletionMode::Unmanaged, Some(_)) => {
            return Err("unmanaged mode does not allow a deletion journal".into());
        }
        _ => (),
    }
    match args.as_slice() {
        [] => (),
        [command, cutoff] if command == "reconcile-deletions" => {
            let cutoff = cutoff
                .to_str()
                .and_then(|value| value.parse::<i64>().ok())
                .filter(|value| *value >= 0)
                .ok_or("expected a nonnegative deletion journal cutoff")?;
            let journal = journal.ok_or("missing deletion journal configuration")?;
            let pool = database::connect(&database_url).await?;
            journal.reconcile(&pool, cutoff).await?;
            return Ok(());
        }
        _ => return Err("usage: hibi-backend [reconcile-deletions CUTOFF]".into()),
    }
    let port: u16 = env::var("HIBI_PORT")
        .unwrap_or_else(|_| "8081".into())
        .parse()?;
    // Mount a trusted public statement list; read it only at startup.
    let assetlinks = load_assetlinks(env::var_os("HIBI_ASSETLINKS_FILE").as_deref())?;
    let auth = auth_mode()?;
    if mode == DeletionMode::DatabaseOnly && !matches!(&auth, AuthMode::Google { .. }) {
        return Err("database-only deletion requires Google authentication".into());
    }
    let bind = bind_addr(env::var_os("HIBI_BIND_ADDR").as_deref())?;
    // No HTTP listener is opened until PostgreSQL is reachable and its schema is ready.
    let pool = match &auth {
        #[cfg(feature = "android-test-fixture")]
        AuthMode::GoogleFixture(_) => {
            let pool = database::open(fixture_database(bind, &database_url)?).await?;
            database::migrate(&pool).await?;
            pool
        }
        _ => database::connect(&database_url).await?,
    };
    if let Some(journal) = &journal {
        if !matches!(&auth, AuthMode::Google { .. }) {
            return Err("the deletion journal requires Google authentication".into());
        }
        journal.verify(&pool).await?;
    } else if deletion_journal::managed(&pool).await?
        || (mode == DeletionMode::Unmanaged
            && matches!(
                &auth,
                AuthMode::Google {
                    deletion_web: Some(_),
                    ..
                }
            ))
    {
        return Err("missing deletion journal configuration".into());
    }
    #[cfg(feature = "android-test-fixture")]
    let fixture_journal = if matches!(&auth, AuthMode::GoogleFixture(_))
        && env::var("HIBI_GOOGLE_FIXTURE_DELETION").as_deref() == Ok("1")
    {
        let options =
            fixture_database(bind, &database_url)?.database("hibi_google_fixture_journal");
        let ledger = database::open(options).await?;
        sqlx::raw_sql(include_str!("../deletion-journal.sql"))
            .execute(&ledger)
            .await?;
        let id = sqlx::query_scalar("SELECT journal_id FROM hibi_deletion_journal.state")
            .fetch_one(&ledger)
            .await?;
        let journal = Arc::new(deletion_journal::Store::fixture(ledger, id));
        journal.reconcile(&pool, 0).await?;
        Some(api::deletion::CommitPolicy::Journal(journal))
    } else {
        None
    };
    // Reserve the port before changing the catalog registry, but do not listen until
    // the verified package has reconciled successfully.
    let socket = tokio::net::TcpSocket::new_v4()?;
    #[cfg(unix)]
    socket.set_reuseaddr(true)?;
    socket.bind((bind, port).into())?;
    let objects = match env::var_os("HIBI_CATALOG_IMAGE_DIR") {
        Some(dir) => Some(shopping_catalog::image::install(&pool, dir.into()).await?),
        None => None,
    };
    let listener = socket.listen(1024)?;
    let router = match auth {
        AuthMode::Legacy(identity) => {
            app(identity.clone(), assetlinks).merge(api::router(identity, pool.clone()))
        }
        AuthMode::Google {
            verifier,
            deletion_web,
            keys,
            open_signup,
        } => {
            google_keys::start(verifier.clone(), keys)?;
            let deletion = match mode {
                DeletionMode::Required => {
                    journal.map(|store| api::deletion::CommitPolicy::Journal(Arc::new(store)))
                }
                DeletionMode::DatabaseOnly => Some(api::deletion::CommitPolicy::DatabaseOnly),
                DeletionMode::Unmanaged => None,
            };
            let app = public_app(assetlinks)
                .merge(api::google_router(pool.clone(), deletion))
                .merge(google_sessions::router_with_signup(
                    pool.clone(),
                    verifier.clone(),
                    open_signup,
                ));
            match deletion_web {
                Some(config) => app.merge(deletion_web::router(pool.clone(), verifier, *config)),
                None => app,
            }
        }
        #[cfg(feature = "android-test-fixture")]
        AuthMode::GoogleFixture(verifier) => public_app(None)
            .merge(api::google_router(pool.clone(), fixture_journal))
            .merge(google_sessions::router(pool.clone(), verifier)),
    }
    .merge(shopping_catalog::router(pool, objects));
    axum::serve(listener, router).await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{
        body::{Body, to_bytes},
        http::Request,
    };
    use jsonwebtoken::{EncodingKey, Header, encode, jwk::Jwk};
    use std::process::Command;
    use tower::ServiceExt;

    const ISSUER: &str = "https://issuer.example.test";

    #[cfg(feature = "android-test-fixture")]
    #[test]
    fn google_fixture_cannot_point_at_live_database_or_bind_outside_loopback() {
        let disposable = "postgres://postgres@127.0.0.1:1234/hibi_google_fixture";
        assert!(fixture_database(Ipv4Addr::LOCALHOST, disposable).is_ok());
        assert!(fixture_database(Ipv4Addr::UNSPECIFIED, disposable).is_err());
        for database in [
            "postgres://postgres@db.example.test/hibi_google_fixture",
            "postgres://postgres@127.0.0.1/hibi",
            "postgres://postgres@127.0.0.1/hibi_google_fixture?hostaddr=192.0.2.1",
        ] {
            assert!(fixture_database(Ipv4Addr::LOCALHOST, database).is_err());
        }
    }

    fn smoke_trust() -> Arc<dyn LoginIdentityProvider> {
        let jwks = serde_json::from_str(include_str!("../smoke-jwks.json")).unwrap();
        Arc::new(CalciferOidc::new(ISSUER, jwks).unwrap())
    }

    fn assetlinks_fixture() -> Value {
        json!([{
            "relation": ["delegate_permission/common.handle_all_urls"],
            "target": {
                "namespace": "android_app",
                "package_name": "io.calcifer.hibi.demo",
                "sha256_cert_fingerprints": [vec!["AB"; 32].join(":")],
            },
        }])
    }

    async fn get_path(router: &Router, path: &str) -> Response {
        router
            .clone()
            .oneshot(Request::get(path).body(Body::empty()).unwrap())
            .await
            .unwrap()
    }

    pub(super) fn key() -> EncodingKey {
        let result = Command::new("openssl")
            .args([
                "genpkey",
                "-algorithm",
                "RSA",
                "-pkeyopt",
                "rsa_keygen_bits:2048",
            ])
            .output()
            .unwrap();
        assert!(result.status.success());
        EncodingKey::from_rsa_pem(&result.stdout).unwrap()
    }

    async fn request(router: &Router, jwt: Option<String>, status: StatusCode) -> Value {
        let mut request = Request::builder().uri(PATH);
        if let Some(jwt) = jwt {
            request = request.header(header::AUTHORIZATION, format!("Bearer {jwt}"));
        }
        let response = router
            .clone()
            .oneshot(request.body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), status);
        assert_eq!(response.headers()["deprecation"], "@1796601600");
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        if status == StatusCode::UNAUTHORIZED {
            assert_eq!(response.headers()[header::WWW_AUTHENTICATE], "Bearer");
        } else {
            assert!(!response.headers().contains_key(header::WWW_AUTHENTICATE));
        }
        let bytes = to_bytes(response.into_body(), 1024).await.unwrap();
        let body: Value = serde_json::from_slice(&bytes).unwrap();
        match status {
            StatusCode::OK => {
                let timestamp = body["timestamp"].as_str().unwrap();
                assert_eq!(bytes, format!(r#"{{"timestamp":"{timestamp}"}}"#));
            }
            StatusCode::UNAUTHORIZED => assert_eq!(bytes, r#"{"error":"unauthorized"}"#),
            StatusCode::FORBIDDEN => assert_eq!(bytes, r#"{"error":"insufficient_scope"}"#),
            _ => unreachable!(),
        }
        body
    }

    #[test]
    fn bind_is_loopback_unless_an_ipv4_address_is_configured() {
        assert_eq!(bind_addr(None), Ok(Ipv4Addr::LOCALHOST));
        assert_eq!(
            bind_addr(Some("0.0.0.0".as_ref())),
            Ok(Ipv4Addr::UNSPECIFIED)
        );
        for address in ["", "localhost", "::", "127.0.0.1:8081"] {
            assert!(bind_addr(Some(address.as_ref())).is_err());
        }
    }

    #[tokio::test]
    async fn assetlinks_route_is_absent_without_configuration() {
        let router = app(smoke_trust(), load_assetlinks(None).unwrap());
        assert_eq!(
            get_path(&router, ASSETLINKS_PATH).await.status(),
            StatusCode::NOT_FOUND
        );
    }

    #[tokio::test]
    async fn assetlinks_serves_validated_json_only_at_the_exact_path() {
        let fixture = assetlinks_fixture();
        let input = serde_json::to_vec_pretty(&fixture).unwrap();
        let router = app(
            smoke_trust(),
            Some(read_assetlinks(input.as_slice()).unwrap()),
        );
        for path in [
            ASSETLINKS_PATH,
            "/.well-known/assetlinks.json?package_name=not.reflected",
        ] {
            let response = get_path(&router, path).await;
            assert_eq!(response.status(), StatusCode::OK);
            assert_eq!(response.headers()[header::CONTENT_TYPE], "application/json");
            assert_eq!(
                response.headers()[header::CACHE_CONTROL],
                "public, max-age=300"
            );
            let body = to_bytes(response.into_body(), ASSETLINKS_LIMIT)
                .await
                .unwrap();
            assert_eq!(serde_json::from_slice::<Value>(&body).unwrap(), fixture);
        }
        for path in ["/.well-known/assetlinks.json/", "/oauth2/callback"] {
            assert_eq!(
                get_path(&router, path).await.status(),
                StatusCode::NOT_FOUND
            );
        }
        request(&router, None, StatusCode::UNAUTHORIZED).await;
        assert_health(&router).await;
    }

    #[test]
    fn assetlinks_rejects_unreadable_invalid_or_oversized_documents() {
        let jwks = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("smoke-jwks.json");
        assert!(load_assetlinks(Some(jwks.join("assetlinks.json").as_os_str())).is_err());
        assert!(load_assetlinks(Some(jwks.as_os_str())).is_err());
        for input in [b"[".as_slice(), b"[]"] {
            assert!(read_assetlinks(input).is_err());
        }

        let fixture = assetlinks_fixture();
        for (field, invalid) in [
            (
                "/0/relation",
                json!(["delegate_permission/common.get_login_creds"]),
            ),
            (
                "/0/target",
                json!([
                    "android_app",
                    "io.calcifer.hibi.demo",
                    fixture[0]["target"]["sha256_cert_fingerprints"]
                ]),
            ),
            ("/0/target/namespace", json!("web")),
            ("/0/target/package_name", json!("invalid.package-name")),
            ("/0/target/sha256_cert_fingerprints", json!([])),
            (
                "/0/target/sha256_cert_fingerprints",
                json!(["not-a-fingerprint"]),
            ),
        ] {
            let mut document = fixture.clone();
            *document.pointer_mut(field).unwrap() = invalid;
            assert!(read_assetlinks(serde_json::to_vec(&document).unwrap().as_slice()).is_err());
        }

        let mut input = serde_json::to_vec(&fixture).unwrap();
        input.resize(ASSETLINKS_LIMIT, b' ');
        assert!(read_assetlinks(input.as_slice()).is_ok());
        input.push(b' ');
        assert_eq!(
            read_assetlinks(input.as_slice()),
            Err("HIBI_ASSETLINKS_FILE exceeds size limit")
        );
    }

    async fn assert_health(router: &Router) {
        let response = get_path(router, "/healthz").await;
        assert_eq!(response.status(), StatusCode::NO_CONTENT);
        assert!(!response.headers().contains_key("deprecation"));
        assert!(
            to_bytes(response.into_body(), 1024)
                .await
                .unwrap()
                .is_empty()
        );
    }

    #[tokio::test]
    async fn health_is_empty_and_does_not_require_a_token() {
        assert_health(&app(smoke_trust(), None)).await;
    }

    #[tokio::test]
    async fn time_requires_hibi_access_token_and_scope() {
        let signing = key();
        let other = key();
        let mut jwk = Jwk::from_encoding_key(&signing, Algorithm::RS256).unwrap();
        jwk.common.key_id = Some("fixture".into());
        let identity = Arc::new(CalciferOidc::new(ISSUER, JwkSet { keys: vec![jwk] }).unwrap());
        let router = app(identity.clone(), None);
        let mut header = Header::new(Algorithm::RS256);
        header.kid = Some("fixture".into());
        header.typ = Some("at+jwt".into());
        let now = jsonwebtoken::get_current_timestamp();
        let valid = json!({"iss":ISSUER,"aud":[AUDIENCE],"sub":"fixture", "client_id":CLIENT,
            "iat":now,"nbf":now,"exp":now+60,"scope":SCOPE});
        let signed = encode(&header, &valid, &signing).unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(
            header::AUTHORIZATION,
            format!("Bearer {signed}").parse().unwrap(),
        );
        let verified = identity.verify(&headers).expect("valid Hibi login");
        assert_eq!(verified.issuer, ISSUER);
        assert_eq!(verified.subject, "fixture");
        let body = request(&router, Some(signed), StatusCode::OK).await;
        let value = body["timestamp"].as_str().unwrap();
        let time = chrono::DateTime::parse_from_rfc3339(value).unwrap();
        assert_eq!(
            value,
            time.to_utc().to_rfc3339_opts(SecondsFormat::Millis, true)
        );
        assert!(Utc::now().timestamp().abs_diff(time.timestamp()) <= 2);
        request(&router, None, StatusCode::UNAUTHORIZED).await;
        for (claim, bad) in [
            ("iss", json!("https://other.example.test")),
            ("aud", json!(["elsewhere"])),
            ("aud", json!([AUDIENCE, "elsewhere"])),
            ("client_id", json!("another-app")),
            ("exp", json!(now - 1)),
            ("nbf", json!(now + 600)),
            ("iat", json!(now + 600)),
        ] {
            let mut claims = valid.clone();
            claims[claim] = bad;
            request(
                &router,
                Some(encode(&header, &claims, &signing).unwrap()),
                StatusCode::UNAUTHORIZED,
            )
            .await;
        }
        request(
            &router,
            Some(encode(&header, &valid, &other).unwrap()),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        let mut id_header = header.clone();
        id_header.typ = Some("JWT".into());
        request(
            &router,
            Some(encode(&id_header, &valid, &signing).unwrap()),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        for scope in [None, Some("other hibi.time.read.write")] {
            let mut claims = valid.clone();
            if let Some(scope) = scope {
                claims["scope"] = json!(scope);
            } else {
                claims.as_object_mut().unwrap().remove("scope");
            }
            request(
                &router,
                Some(encode(&header, &claims, &signing).unwrap()),
                StatusCode::FORBIDDEN,
            )
            .await;
        }
    }
}
