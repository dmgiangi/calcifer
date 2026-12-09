//! Browser and OAuth/OIDC contracts over real loopback HTTP.

use super::{Browser, Reply, Server, base, csrf, fixture, listen, query, serve};
use crate::{
    browser_sessions::random,
    forward_auth::PATH as FORWARD_AUTH,
    google::CALLBACK as GOOGLE_CALLBACK,
    keys::{SigningKey, fixture_pem},
};
use axum::{
    Form, Json, Router,
    extract::State,
    http::StatusCode,
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use jsonwebtoken::{
    Algorithm, DecodingKey, Validation, decode, decode_header, get_current_timestamp, jwk::Jwk,
};
use openidconnect::{PkceCodeChallenge, PkceCodeVerifier, reqwest::Method, url::Url};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::{BTreeSet, HashMap},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};
use tokio::task::JoinHandle;

const EMAIL: &str = "admin@example.test";
const SUBJECT: &str = "user:admin";
const PASSWORD: &str = "fixture-password";
const APP: &str = "fixture-app";
const APP_SECRET: &str = "fixture-app-secret";
const APP_CALLBACK: &str = "https://app.example.test/callback";
const GRAFANA_CALLBACK: &str = "https://grafana.example.test/login/generic_oauth";
const GOOGLE_START: &str = "/oauth2/authorization/google";
const GOOGLE_ID: &str = "fixture-google";
const GOOGLE_SECRET: &str = "fixture-google-secret";
const MACHINE_SECRET: &str = "fixture-machine-secret";
const SCOPES: &str = "openid profile email";
const PROFILES: [(&str, &str, &[&str]); 2] = [
    (
        "home-assistant",
        "https://home.example.test/auth/oidc/callback",
        &["client_secret_post"],
    ),
    (
        "homepage",
        "https://homepage.example.test/api/auth/callback/homepage-oidc",
        &["client_secret_basic", "client_secret_post"],
    ),
];

fn catalog() -> String {
    let registration = |id: &str, callback: &str, audience: &str, methods: &[&str]| {
        json!({
            "id": id, "secret": APP_SECRET, "redirect-uris": [callback], "audience": audience,
            "scopes": SCOPES.split_whitespace().collect::<Vec<_>>(), "grant-types": ["authorization_code"],
            "authentication-methods": methods, "require-proof-key": true,
        })
    };
    let app = registration(
        APP,
        APP_CALLBACK,
        "fixture-resource",
        &["client_secret_post"],
    );
    let mut denied = app.clone();
    denied["id"] = json!("fixture-denied");
    denied["allowed-groups"] = json!(["guest"]);
    let mut step_up = app.clone();
    step_up["id"] = json!("fixture-google-only");
    step_up["required-authentication-method"] = json!("google");
    let mut clients = json!({"app": app, "denied": denied, "step-up": step_up});
    for (id, callback, methods) in PROFILES {
        clients[id] = registration(id, callback, id, methods);
    }
    json!({"identity": {
        "groups": ["admin", "guest"],
        "users": {"admin": {"email": EMAIL, "canonical-subject": SUBJECT,
            "groups": ["admin"], "authentication-methods": ["password", "google"]}},
        "clients": clients,
    }})
    .to_string()
}

async fn setup(google_online: bool) -> (Server, GoogleStub) {
    setup_with_catalog(google_online, &catalog()).await
}

async fn setup_with_catalog(google_online: bool, catalog: &str) -> (Server, GoogleStub) {
    let listener = listen().await;
    let origin = base(&listener);
    let provider = GoogleStub::start(format!("{origin}{GOOGLE_CALLBACK}"), google_online).await;
    let hash = bcrypt::hash(PASSWORD, 4).unwrap();
    let config = fixture(
        catalog,
        &[
            ("AUTH_ISSUER", &origin),
            ("GRAFANA_OIDC_REDIRECT_URI", GRAFANA_CALLBACK),
            ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
            ("AUTH_LOCAL_LOGIN_PASSWORD_HASH", &hash),
            ("GOOGLE_CLIENT_ID", GOOGLE_ID),
            ("GOOGLE_CLIENT_SECRET", GOOGLE_SECRET),
            ("GRAFANA_API_CLIENT_SECRET", MACHINE_SECRET),
        ],
    );
    (serve(config, listener, Some(provider.port)).await, provider)
}

struct GoogleStub {
    state: Arc<Provider>,
    port: u16,
    task: JoinHandle<()>,
}

struct Provider {
    origin: String,
    callback: String,
    online: AtomicBool,
    key: SigningKey,
    codes: Mutex<HashMap<String, (String, String)>>,
}

impl GoogleStub {
    async fn start(callback: String, online: bool) -> Self {
        let listener = listen().await;
        let port = listener.local_addr().unwrap().port();
        let state = Arc::new(Provider {
            origin: base(&listener),
            callback,
            online: AtomicBool::new(online),
            key: SigningKey::from_pem(fixture_pem()).unwrap(),
            codes: Mutex::default(),
        });
        let router = Router::new()
            .route(
                "/.well-known/openid-configuration",
                get(Provider::discovery),
            )
            .route("/jwks", get(Provider::jwks))
            .route("/token", post(Provider::token))
            .with_state(Arc::clone(&state));
        let task = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        Self { state, port, task }
    }

    async fn begin(&self, browser: &Browser, base: &str) -> HashMap<String, String> {
        let fields = redirect_params(
            browser.get(base, GOOGLE_START).await,
            &format!("{}/authorize", self.state.origin),
        );
        assert_eq!(fields["redirect_uri"], self.state.callback);
        assert_eq!(fields["client_id"], GOOGLE_ID);
        assert_eq!(fields["code_challenge_method"], "S256");
        fields
    }

    fn mint_code(&self, fields: &HashMap<String, String>, overrides: Value) -> String {
        let now = get_current_timestamp();
        let mut claims = json!({"iss": self.state.origin, "aud": GOOGLE_ID, "sub": "upstream-not-canonical",
            "iat": now, "exp": now + 120, "email": EMAIL, "email_verified": true, "nonce": fields["nonce"]});
        claims
            .as_object_mut()
            .unwrap()
            .extend(overrides.as_object().unwrap().clone());
        let id_token = self.state.key.sign(&claims).unwrap();
        let code = random().unwrap();
        self.state
            .codes
            .lock()
            .unwrap()
            .insert(code.clone(), (fields["code_challenge"].clone(), id_token));
        code
    }
}

impl Drop for GoogleStub {
    fn drop(&mut self) {
        self.task.abort();
    }
}

type ProviderReply = (StatusCode, Json<Value>);

#[derive(Deserialize)]
struct GoogleExchange {
    grant_type: String,
    client_id: String,
    client_secret: String,
    redirect_uri: String,
    code_verifier: String,
    code: String,
}

impl Provider {
    fn available(&self, body: Value) -> ProviderReply {
        if self.online.load(Ordering::Relaxed) {
            (StatusCode::OK, Json(body))
        } else {
            (StatusCode::SERVICE_UNAVAILABLE, Json(json!({})))
        }
    }

    async fn discovery(State(provider): State<Arc<Self>>) -> ProviderReply {
        let origin = &provider.origin;
        provider.available(json!({
            "issuer": origin, "authorization_endpoint": format!("{origin}/authorize"),
            "token_endpoint": format!("{origin}/token"), "jwks_uri": format!("{origin}/jwks"),
            "response_types_supported": ["code"], "subject_types_supported": ["public"],
            "id_token_signing_alg_values_supported": ["RS256"],
        }))
    }

    async fn jwks(State(provider): State<Arc<Self>>) -> ProviderReply {
        provider.available(json!(provider.key.jwks()))
    }

    async fn token(
        State(provider): State<Arc<Self>>,
        Form(form): Form<GoogleExchange>,
    ) -> ProviderReply {
        if !provider.online.load(Ordering::Relaxed) {
            return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({})));
        }
        let record = provider.codes.lock().unwrap().remove(&form.code);
        if let Some((challenge, id_token)) = record
            && form.grant_type == "authorization_code"
            && form.client_id == GOOGLE_ID
            && form.client_secret == GOOGLE_SECRET
            && form.redirect_uri == provider.callback
            && PkceCodeChallenge::from_code_verifier_sha256(&PkceCodeVerifier::new(
                form.code_verifier,
            ))
            .as_str()
                == challenge
        {
            return (
                StatusCode::OK,
                Json(
                    json!({"access_token": "fixture-google-access", "token_type": "Bearer", "id_token": id_token}),
                ),
            );
        }
        (
            StatusCode::BAD_REQUEST,
            Json(json!({"error": "invalid_grant"})),
        )
    }
}

fn redirect(reply: Reply, base: &str, path: &str) {
    assert_eq!(reply.status, 302, "redirect to {path}");
    let target = Url::parse(base)
        .unwrap()
        .join(reply.header("location"))
        .unwrap();
    assert_eq!(target.as_str(), format!("{base}{path}"));
}

fn redirect_params(reply: Reply, destination: &str) -> HashMap<String, String> {
    assert_eq!(reply.status, 302, "redirect to {destination}");
    let mut target = Url::parse(reply.header("location")).unwrap();
    let fields = target.query_pairs().into_owned().collect();
    target.set_query(None);
    assert_eq!(target.as_str(), destination);
    fields
}

fn google_callback(code: &str, state: &str) -> String {
    format!(
        "{GOOGLE_CALLBACK}?{}",
        query(&[("code", code), ("state", state)])
    )
}

async fn log_in_as(browser: &Browser, base: &str, username: &str, password: &str) -> Reply {
    let (name, token) = csrf(browser, base).await;
    browser
        .post(
            base,
            "/login",
            &[
                ("username", username),
                ("password", password),
                (&name, &token),
            ],
        )
        .await
}

async fn password_login(browser: &Browser, base: &str) -> Reply {
    log_in_as(browser, base, EMAIL, PASSWORD).await
}

#[tokio::test]
async fn password_outlet_and_session_rotation_work_while_google_is_offline() {
    let (server, provider) = setup(false).await;
    let base = &server.base;
    let browser = Browser::new();
    let get = |path| browser.get(base, path);
    redirect(get("/").await, base, "/login");
    for path in ["/login", "/login.js", "/google-mark.svg"] {
        assert_eq!(get(path).await.status, 200, "static {path}");
    }
    assert_eq!(
        get("/login/config").await.json(200)["passwordEnabled"],
        true
    );
    assert_eq!(get(GOOGLE_START).await.status, 503);

    let reply = get("/login/csrf").await;
    assert_eq!(reply.header("cache-control"), "no-store");
    let anonymous_cookie = reply.header("set-cookie").split(';').next().unwrap();
    let fields = reply.json(200);
    let original = (
        fields["parameterName"].as_str().unwrap(),
        fields["token"].as_str().unwrap(),
    );
    let [user, password] = [("username", EMAIL), ("password", PASSWORD)];
    assert_eq!(
        browser.post(base, "/login", &[user, password]).await.status,
        403
    );
    let login = browser
        .post(base, "/login", &[user, password, original])
        .await;
    redirect(login, base, "/");
    redirect(get("/").await, base, "/session");
    assert_eq!(get("/session").await.status, 200);
    let old_session = Browser::new()
        .send(
            Method::GET,
            base,
            "/session",
            None,
            &[("Cookie", anonymous_cookie)],
        )
        .await;
    redirect(old_session, base, "/login");
    assert_eq!(browser.post(base, "/logout", &[original]).await.status, 403);
    let (name, token) = csrf(&browser, base).await;
    redirect(
        browser.post(base, "/logout", &[(&name, &token)]).await,
        base,
        "/login?logout",
    );
    redirect(get("/session").await, base, "/login");
    redirect(get("/").await, base, "/login");

    provider.state.online.store(true, Ordering::Relaxed);
    provider.begin(&browser, base).await;
}

#[tokio::test]
async fn google_requires_verified_catalog_email_nonce_and_bound_one_time_state() {
    let (server, provider) = setup(true).await;
    let base = &server.base;
    for (case, claims, expected) in [
        ("verified catalog user", json!({}), 302),
        ("unverified email", json!({"email_verified": false}), 403),
        (
            "no verified-email evidence",
            json!({"email_verified": null}),
            403,
        ),
        (
            "unknown catalog email",
            json!({"email": "not-in-catalog@example.test"}),
            403,
        ),
        ("wrong nonce", json!({"nonce": "wrong-nonce"}), 403),
    ] {
        let browser = Browser::new();
        let fields = provider.begin(&browser, base).await;
        let code = provider.mint_code(&fields, claims);
        let callback = google_callback(&code, &fields["state"]);
        let wrong_state = google_callback(&code, "wrong");
        assert_eq!(
            browser.get(base, &wrong_state).await.status,
            403,
            "wrong state"
        );
        assert_eq!(
            Browser::new().get(base, &callback).await.status,
            403,
            "wrong browser"
        );
        assert!(provider.state.codes.lock().unwrap().contains_key(&code));
        let reply = browser.get(base, &callback).await;
        assert_eq!(reply.status, expected, "{case}");
        assert!(!provider.state.codes.lock().unwrap().contains_key(&code));
        assert_eq!(
            browser.get(base, &callback).await.status,
            403,
            "callback replay"
        );
        let root = if expected == 302 {
            "/session"
        } else {
            "/login"
        };
        redirect(browser.get(base, "/").await, base, root);
    }
}

#[derive(Clone, Copy)]
struct Authorization<'a> {
    client: &'a str,
    callback: &'a str,
    scope: &'a str,
    challenge: Option<&'a str>,
    prompt: Option<&'a str>,
}

impl<'a> Authorization<'a> {
    const STATE: &str = "contract-state";
    const NONCE: &str = "contract-nonce";

    fn app(challenge: &'a PkceCodeChallenge) -> Self {
        Self {
            client: APP,
            callback: APP_CALLBACK,
            scope: SCOPES,
            challenge: Some(challenge.as_str()),
            prompt: None,
        }
    }

    fn path(self) -> String {
        let mut fields = vec![
            ("client_id", self.client),
            ("redirect_uri", self.callback),
            ("scope", self.scope),
            ("response_type", "code"),
            ("state", Self::STATE),
            ("nonce", Self::NONCE),
        ];
        if let Some(challenge) = self.challenge {
            fields.extend([
                ("code_challenge", challenge),
                ("code_challenge_method", "S256"),
            ]);
        }
        if let Some(prompt) = self.prompt {
            fields.push(("prompt", prompt));
        }
        format!("/oauth2/authorize?{}", query(&fields))
    }

    async fn request(self, browser: &Browser, base: &str) -> Reply {
        browser
            .send(
                Method::GET,
                base,
                &self.path(),
                None,
                &[("Accept", "text/html")],
            )
            .await
    }

    async fn code(self, browser: &Browser, base: &str) -> String {
        let mut params = redirect_params(self.request(browser, base).await, self.callback);
        assert_eq!(params["state"], Self::STATE);
        params
            .remove("code")
            .filter(|code| !code.is_empty())
            .expect("registered callback receives a code")
    }

    async fn exchange(
        self,
        browser: &Browser,
        base: &str,
        code: &str,
        verifier: &PkceCodeVerifier,
        method: &str,
    ) -> Reply {
        let mut form = vec![
            ("grant_type", "authorization_code"),
            ("redirect_uri", self.callback),
            ("code", code),
            ("code_verifier", verifier.secret()),
        ];
        match method {
            "client_secret_basic" => {
                token_with_basic(browser, base, self.client, APP_SECRET, &form).await
            }
            "client_secret_post" => {
                form.extend([("client_id", self.client), ("client_secret", APP_SECRET)]);
                browser.post(base, "/oauth2/token", &form).await
            }
            _ => panic!("unexpected fixture client authentication method"),
        }
    }
}

#[tokio::test]
async fn authorization_resumes_login_enforces_policy_and_steps_up_to_google() {
    let (server, provider) = setup(true).await;
    let base = &server.base;
    let browser = Browser::new();
    let (challenge, _) = PkceCodeChallenge::new_random_sha256();
    let authorize = Authorization {
        scope: "openid",
        ..Authorization::app(&challenge)
    };
    let path = authorize.path();
    redirect(authorize.request(&browser, base).await, base, "/login");
    redirect(password_login(&browser, base).await, base, &path);
    authorize.code(&browser, base).await;

    for (request, error) in [
        (
            Authorization {
                scope: "openid offline_access",
                ..authorize
            },
            "invalid_scope",
        ),
        (
            Authorization {
                client: "fixture-denied",
                ..authorize
            },
            "access_denied",
        ),
    ] {
        let params = redirect_params(request.request(&browser, base).await, APP_CALLBACK);
        assert_eq!(params["error"], error);
        assert!(!params.contains_key("code"));
    }

    let restricted = Authorization {
        client: "fixture-google-only",
        ..authorize
    };
    let silent = Authorization {
        prompt: Some("none"),
        ..restricted
    };
    assert_eq!(
        silent.request(&browser, base).await.status,
        401,
        "silent request cannot step up"
    );
    redirect(restricted.request(&browser, base).await, base, GOOGLE_START);
    let fields = provider.begin(&browser, base).await;
    let code = provider.mint_code(&fields, json!({}));
    let reply = browser
        .get(base, &google_callback(&code, &fields["state"]))
        .await;
    redirect(reply, base, &restricted.path());
    restricted.code(&browser, base).await;
}

async fn jwk(browser: &Browser, base: &str) -> Value {
    let jwks = browser.get(base, "/oauth2/jwks").await.json(200);
    let keys = jwks["keys"].as_array().unwrap();
    assert_eq!(keys.len(), 1);
    keys[0].clone()
}

fn claims(key: &Value, jwt: &Value, issuer: &str, audience: &str, subject: &str) -> Value {
    let jwt = jwt.as_str().unwrap();
    assert_eq!(
        decode_header(jwt).unwrap().kid.as_deref(),
        key["kid"].as_str()
    );
    let jwk: Jwk = serde_json::from_value(key.clone()).unwrap();
    let mut validation = Validation::new(Algorithm::RS256);
    validation.set_issuer(&[issuer]);
    validation.set_audience(&[audience]);
    let claims = decode::<Value>(jwt, &DecodingKey::from_jwk(&jwk).unwrap(), &validation)
        .unwrap()
        .claims;
    assert_eq!(claims["iss"], issuer);
    assert_eq!(claims["sub"], subject);
    assert!(claims["aud"] == audience || claims["aud"] == json!([audience]));
    claims
}

async fn bearer(browser: &Browser, base: &str, path: &str, token: &Value) -> Reply {
    let auth = format!("Bearer {}", token.as_str().unwrap());
    browser
        .send(Method::GET, base, path, None, &[("Authorization", &auth)])
        .await
}

async fn token_with_basic(
    browser: &Browser,
    base: &str,
    client: &str,
    secret: &str,
    form: &[(&str, &str)],
) -> Reply {
    let auth = format!("Basic {}", STANDARD.encode(format!("{client}:{secret}")));
    browser
        .send(
            Method::POST,
            base,
            "/oauth2/token",
            Some(form),
            &[("Authorization", &auth)],
        )
        .await
}

fn verified_email(profile: &Value) {
    assert_eq!(profile["email"], EMAIL);
    assert_eq!(profile["email_verified"], true);
}

#[tokio::test]
async fn per_user_password_flow_binds_credentials_claims_and_client_policy() {
    use crate::config::tests::fixture_argon_hash;

    let mut catalog: Value = serde_json::from_str(&catalog()).unwrap();
    let users = &mut catalog["identity"]["users"];
    users["admin"]["local-username"] = json!(EMAIL);
    users["admin"]["password-hash-env"] = json!("FIXTURE_ADMIN_HASH");
    users["google-viewer"] = json!({"canonical-subject": "user:google-viewer",
        "email": "viewer@example.test", "groups": ["guest"], "authentication-methods": ["google"]});
    for (name, reference, group) in [
        ("Local-Alpha", "FIXTURE_ALPHA_HASH", "alpha"),
        ("Local-Beta", "FIXTURE_BETA_HASH", "beta"),
    ] {
        users[group] = json!({"canonical-subject": format!("user:{group}"), "groups": [group],
            "authentication-methods": ["password"], "local-username": name, "password-hash-env": reference});
    }
    catalog["identity"]["groups"] = json!(["admin", "guest", "alpha", "beta"]);
    let clients = &mut catalog["identity"]["clients"];
    for (id, group, google) in [
        ("fixture-alpha", "alpha", false),
        ("fixture-beta", "beta", false),
        ("fixture-alpha-google", "alpha", true),
        ("fixture-viewer", "guest", true),
    ] {
        let mut client = clients["app"].clone();
        client["id"] = json!(id);
        client["allowed-groups"] = json!([group]);
        if google {
            client["required-authentication-method"] = json!("google");
        }
        clients[id] = client;
    }
    let password = || random().unwrap();
    let (alpha, beta, admin, wrong) = (password(), password(), password(), password());
    let alpha_hash = fixture_argon_hash(alpha.as_bytes());
    let beta_hash = fixture_argon_hash(beta.as_bytes());
    let admin_hash = bcrypt::hash(&admin, 4).unwrap();
    let listener = listen().await;
    let origin = base(&listener);
    let provider = GoogleStub::start(format!("{origin}{GOOGLE_CALLBACK}"), false).await;
    let config = fixture(
        &catalog.to_string(),
        &[
            ("AUTH_ISSUER", &origin),
            ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
            ("FIXTURE_ADMIN_HASH", &admin_hash),
            ("FIXTURE_ALPHA_HASH", &alpha_hash),
            ("FIXTURE_BETA_HASH", &beta_hash),
            ("GOOGLE_CLIENT_ID", GOOGLE_ID),
            ("GOOGLE_CLIENT_SECRET", GOOGLE_SECRET),
        ],
    );
    let server = serve(config, listener, Some(provider.port)).await;
    let base = &server.base;
    let browser = Browser::new();
    assert_eq!(browser.get(base, GOOGLE_START).await.status, 503);
    let (challenge, verifier) = PkceCodeChallenge::new_random_sha256();
    let alpha_request = Authorization {
        client: "fixture-alpha",
        ..Authorization::app(&challenge)
    };
    redirect(alpha_request.request(&browser, base).await, base, "/login");
    for (name, candidate) in [
        ("local-alpha", &wrong),
        ("local-alpha", &beta),
        ("local-beta", &alpha),
        ("unknown", &alpha),
        ("viewer@example.test", &alpha),
    ] {
        let failure = log_in_as(&browser, base, name, candidate).await;
        assert_eq!(failure.header("cache-control"), "no-store");
        assert!(failure.body.is_empty() && !failure.headers.contains_key("set-cookie"));
        redirect(failure, base, "/login?error");
        redirect(alpha_request.request(&browser, base).await, base, "/login");
    }
    let key = jwk(&browser, base).await;
    for (name, password, subject, group, client, other) in [
        (
            "LOCAL-ALPHA",
            &alpha,
            "user:alpha",
            "alpha",
            "fixture-alpha",
            "fixture-beta",
        ),
        (
            "local-beta",
            &beta,
            "user:beta",
            "beta",
            "fixture-beta",
            "fixture-alpha",
        ),
    ] {
        let browser = Browser::new();
        let request = Authorization {
            client,
            ..alpha_request
        };
        redirect(request.request(&browser, base).await, base, "/login");
        redirect(
            log_in_as(&browser, base, name, password).await,
            base,
            &request.path(),
        );
        let profiles = flow_profiles(request, &browser, base, &key, &verifier, subject).await;
        for profile in profiles {
            assert_eq!(profile["groups"], json!([group]));
            assert_eq!(profile["roles"], json!([group]));
            assert!(profile.get("email").is_none() && profile.get("email_verified").is_none());
        }
        let denied = Authorization {
            client: other,
            ..request
        };
        assert_denied(denied, &browser, base).await;
        if group == "alpha" {
            assert_denied(
                Authorization {
                    client: "fixture-alpha-google",
                    ..request
                },
                &browser,
                base,
            )
            .await;
        }
    }
    let request = Authorization::app(&challenge);
    redirect(
        log_in_as(&browser, base, EMAIL, &admin).await,
        base,
        &alpha_request.path(),
    );
    let local = flow_profiles(request, &browser, base, &key, &verifier, SUBJECT).await;
    let google = Authorization {
        client: "fixture-google-only",
        ..request
    };
    redirect(google.request(&browser, base).await, base, GOOGLE_START);
    provider.state.online.store(true, Ordering::Relaxed);
    complete_google(&provider, &browser, base, json!({}), &google.path()).await;
    google.code(&browser, base).await;
    let upstream = flow_profiles(request, &browser, base, &key, &verifier, SUBJECT).await;
    for profile in local.into_iter().chain(upstream) {
        assert_eq!(profile["groups"], json!(["admin"]));
        assert_eq!(profile["roles"], json!(["admin"]));
        verified_email(&profile);
    }
    let viewer = Browser::new();
    let request = Authorization {
        client: "fixture-viewer",
        ..request
    };
    redirect(request.request(&viewer, base).await, base, "/login");
    complete_google(
        &provider,
        &viewer,
        base,
        json!({"email":"viewer@example.test"}),
        &request.path(),
    )
    .await;
    for profile in flow_profiles(
        request,
        &viewer,
        base,
        &key,
        &verifier,
        "user:google-viewer",
    )
    .await
    {
        assert_eq!(profile["groups"], json!(["guest"]));
        assert_eq!(profile["email_verified"], true);
    }
}

#[tokio::test]
async fn google_only_hibi_member_cannot_authorize_admin_clients_or_use_local_login() {
    const MEMBER: &str = "member@example.test";
    const CALLBACK: &str = "https://hibi.example.test/oauth2/callback";
    const ZIGBEE_CALLBACK: &str = "https://zigbee.example.test/oauth2/callback";
    let mut catalog: Value = serde_json::from_str(&catalog()).unwrap();
    let identity = &mut catalog["identity"];
    identity["groups"]
        .as_array_mut()
        .unwrap()
        .push(json!("hibi-users"));
    identity["users"]["member"] = json!({
        "email": MEMBER, "canonical-subject": "user:fixture-hibi-member",
        "groups": ["hibi-users"], "authentication-methods": ["google"],
    });
    let clients = &mut identity["clients"];
    clients["hibi"] = json!({
        "id": "hibi-android", "redirect-uris": [CALLBACK], "scopes": ["openid", "hibi.time.read"],
        "grant-types": ["authorization_code"], "authentication-methods": ["none"],
        "require-proof-key": true, "audience": "hibi-api", "allowed-groups": ["hibi-users"],
    });
    let mut zigbee = clients["app"].clone();
    zigbee["id"] = json!("zigbee2mqtt");
    zigbee["redirect-uris"] = json!([ZIGBEE_CALLBACK]);
    zigbee["authentication-methods"] = json!(["client_secret_basic"]);
    clients["zigbee2mqtt"] = zigbee;

    let (server, provider) = setup_with_catalog(true, &catalog.to_string()).await;
    let base = &server.base;
    let (challenge, _) = PkceCodeChallenge::new_random_sha256();
    let request = Authorization {
        client: "hibi-android",
        callback: CALLBACK,
        scope: "openid hibi.time.read",
        ..Authorization::app(&challenge)
    };
    let browser = Browser::new();
    redirect(request.request(&browser, base).await, base, "/login");
    redirect(
        log_in_as(&browser, base, MEMBER, PASSWORD).await,
        base,
        "/login?error",
    );
    redirect(browser.get(base, "/session").await, base, "/login");
    complete_google(
        &provider,
        &browser,
        base,
        json!({"email": MEMBER}),
        &request.path(),
    )
    .await;
    request.code(&browser, base).await;

    for (client, callback) in PROFILES
        .map(|(id, callback, _)| (id, callback))
        .into_iter()
        .chain([
            ("zigbee2mqtt", ZIGBEE_CALLBACK),
            ("grafana", GRAFANA_CALLBACK),
        ])
    {
        assert_denied(
            Authorization {
                client,
                callback,
                scope: "openid",
                ..request
            },
            &browser,
            base,
        )
        .await;
    }
}

#[tokio::test]
async fn public_native_client_binds_pkce_redirect_identity_and_access_token() {
    const CLIENT: &str = "fixture-native";
    const PEER: &str = "fixture-native-peer";
    const CALLBACK: &str = "test.example.native:/oauth2/callback";
    const OTHER_CALLBACK: &str = "test.example.native:/oauth2/alternate";
    const AUDIENCE: &str = "fixture-native-resource";
    const SCOPE: &str = "openid sample.read";
    let registration = |id| {
        json!({
            "id": id, "redirect-uris": [CALLBACK, OTHER_CALLBACK],
            "scopes": ["openid", "sample.read", "sample.write"],
            "grant-types": ["authorization_code"], "authentication-methods": ["none"],
            "require-proof-key": true, "audience": AUDIENCE, "allowed-groups": ["members"],
        })
    };
    let user = |name, group, reference| {
        json!({"canonical-subject": format!("user:{name}"), "groups": [group],
            "authentication-methods": ["password"], "local-username": name,
            "password-hash-env": reference})
    };
    let catalog = json!({"identity": {
        "groups": ["admin", "members", "guests"],
        "users": {
            "member": user("member", "members", "MEMBER_HASH"),
            "denied": user("denied", "guests", "DENIED_HASH"),
        },
        "clients": {"native": registration(CLIENT), "peer": registration(PEER)},
    }});
    let listener = listen().await;
    let origin = base(&listener);
    let member = random().unwrap();
    let denied = random().unwrap();
    let member_hash = bcrypt::hash(&member, 4).unwrap();
    let denied_hash = bcrypt::hash(&denied, 4).unwrap();
    let server = serve(
        fixture(
            &catalog.to_string(),
            &[
                ("AUTH_ISSUER", &origin),
                ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
                ("MEMBER_HASH", &member_hash),
                ("DENIED_HASH", &denied_hash),
            ],
        ),
        listener,
        None,
    )
    .await;
    let base = &server.base;
    let browser = Browser::new();
    let discovery = browser
        .get(base, "/.well-known/openid-configuration")
        .await
        .json(200);
    assert!(
        discovery["token_endpoint_auth_methods_supported"]
            .as_array()
            .unwrap()
            .contains(&json!("none"))
    );
    let (challenge, verifier) = PkceCodeChallenge::new_random_sha256();
    let request = Authorization {
        client: CLIENT,
        callback: CALLBACK,
        scope: SCOPE,
        challenge: Some(challenge.as_str()),
        prompt: None,
    };
    let missing = Authorization {
        challenge: None,
        ..request
    };
    assert_eq!(
        redirect_params(missing.request(&browser, base).await, CALLBACK)["error"],
        "invalid_request"
    );
    assert_eq!(
        redirect_params(
            browser
                .get(base, &request.path().replace("=S256", "=plain"))
                .await,
            CALLBACK
        )["error"],
        "invalid_request"
    );
    let mismatched = Authorization {
        callback: "test.example.native:/oauth2/callback/",
        ..request
    };
    assert_eq!(mismatched.request(&browser, base).await.status, 400);
    redirect(request.request(&browser, base).await, base, "/login");
    redirect(
        log_in_as(&browser, base, "denied", &denied).await,
        base,
        &request.path(),
    );
    assert_denied(request, &browser, base).await;
    let browser = Browser::new();
    redirect(request.request(&browser, base).await, base, "/login");
    redirect(
        log_in_as(&browser, base, "member", &member).await,
        base,
        &request.path(),
    );
    let code = request.code(&browser, base).await;
    let exchange = async |id: &str, callback: &str, verifier: &str| {
        browser
            .post(
                base,
                "/oauth2/token",
                &[
                    ("grant_type", "authorization_code"),
                    ("client_id", id),
                    ("code", &code),
                    ("redirect_uri", callback),
                    ("code_verifier", verifier),
                ],
            )
            .await
    };
    assert_eq!(
        exchange(PEER, CALLBACK, verifier.secret()).await.json(400)["error"],
        "invalid_grant",
        "a different registered client cannot redeem the code"
    );
    for callback in [mismatched.callback, OTHER_CALLBACK] {
        assert_eq!(
            exchange(CLIENT, callback, verifier.secret())
                .await
                .json(400)["error"],
            "invalid_grant",
            "the code is bound to the exact redirect even when an alternate is registered"
        );
    }
    assert_eq!(
        exchange(CLIENT, CALLBACK, challenge.as_str())
            .await
            .json(400)["error"],
        "invalid_grant"
    );
    assert_eq!(
        browser
            .post(
                base,
                "/oauth2/token",
                &[("grant_type", "client_credentials"), ("client_id", CLIENT)]
            )
            .await
            .json(400)["error"],
        "unauthorized_client"
    );
    let tokens = exchange(CLIENT, CALLBACK, verifier.secret())
        .await
        .json(200);
    assert_eq!(
        exchange(CLIENT, CALLBACK, verifier.secret())
            .await
            .json(400)["error"],
        "invalid_grant"
    );
    let key = jwk(&browser, base).await;
    let access = claims(
        &key,
        &tokens["access_token"],
        &origin,
        AUDIENCE,
        "user:member",
    );
    assert_eq!(access["client_id"], CLIENT);
    assert_eq!(access["scope"], SCOPE);
    assert_eq!(tokens["scope"], SCOPE);
    assert!(access.get("email").is_none());
    assert_eq!(
        decode_header(tokens["access_token"].as_str().unwrap())
            .unwrap()
            .typ
            .as_deref(),
        Some("at+jwt")
    );
    let id = claims(&key, &tokens["id_token"], &origin, CLIENT, "user:member");
    assert_eq!(id["nonce"], Authorization::NONCE);
    assert!(id.get("client_id").is_none());
    assert!(id.get("scope").is_none());
    assert_eq!(
        decode_header(tokens["id_token"].as_str().unwrap())
            .unwrap()
            .typ
            .as_deref(),
        Some("JWT")
    );
}

async fn assert_denied(request: Authorization<'_>, browser: &Browser, base: &str) {
    let params = redirect_params(request.request(browser, base).await, request.callback);
    assert_eq!(params["error"], "access_denied");
    assert!(!params.contains_key("code"));
}

async fn complete_google(
    provider: &GoogleStub,
    browser: &Browser,
    base: &str,
    claims: Value,
    target: &str,
) {
    let fields = provider.begin(browser, base).await;
    let code = provider.mint_code(&fields, claims);
    redirect(
        browser
            .get(base, &google_callback(&code, &fields["state"]))
            .await,
        base,
        target,
    );
}

async fn flow_profiles(
    request: Authorization<'_>,
    browser: &Browser,
    base: &str,
    key: &Value,
    verifier: &PkceCodeVerifier,
    subject: &str,
) -> [Value; 3] {
    let code = request.code(browser, base).await;
    let tokens = request
        .exchange(browser, base, &code, verifier, "client_secret_post")
        .await
        .json(200);
    let access = &tokens["access_token"];
    let info = bearer(browser, base, "/userinfo", access).await.json(200);
    assert_eq!(info["sub"], subject);
    [
        claims(key, access, base, "fixture-resource", subject),
        claims(key, &tokens["id_token"], base, request.client, subject),
        info,
    ]
}

#[tokio::test]
async fn discovery_oidc_tokens_userinfo_and_machine_forward_auth() {
    let (server, _provider) = setup(false).await;
    let base = &server.base;
    let browser = Browser::new();
    let metadata = browser
        .get(base, "/.well-known/openid-configuration")
        .await
        .json(200);
    assert_eq!(metadata["issuer"], base.as_str());
    for (name, path) in [
        ("authorization_endpoint", "/oauth2/authorize"),
        ("token_endpoint", "/oauth2/token"),
        ("userinfo_endpoint", "/userinfo"),
        ("jwks_uri", "/oauth2/jwks"),
    ] {
        assert_eq!(metadata[name], format!("{base}{path}"));
    }
    let grants = metadata["grant_types_supported"]
        .as_array()
        .unwrap()
        .iter()
        .map(|value| value.as_str().unwrap())
        .collect::<BTreeSet<_>>();
    assert_eq!(
        grants,
        BTreeSet::from(["authorization_code", "client_credentials"])
    );
    let key = jwk(&browser, base).await;
    assert_eq!(key["kid"], "calcifer-auth");
    assert_eq!(key["kty"], "RSA");
    for member in ["n", "e"] {
        assert!(!key[member].as_str().unwrap().is_empty());
    }
    for private in ["d", "p", "q", "dp", "dq", "qi", "oth"] {
        assert!(key.get(private).is_none(), "JWKS exposes {private}");
    }

    redirect(password_login(&browser, base).await, base, "/");
    let (challenge, verifier) = PkceCodeChallenge::new_random_sha256();
    let authorize = Authorization::app(&challenge);
    let invalid = Authorization {
        callback: "https://unregistered.example.test/callback",
        ..authorize
    };
    assert_eq!(invalid.request(&browser, base).await.status, 400);
    let missing_pkce = Authorization {
        challenge: None,
        ..authorize
    };
    assert_eq!(
        redirect_params(missing_pkce.request(&browser, base).await, APP_CALLBACK)["error"],
        "invalid_request"
    );

    let code = authorize.code(&browser, base).await;
    assert_eq!(
        browser
            .post(
                base,
                "/oauth2/token",
                &[
                    ("grant_type", "authorization_code"),
                    ("client_id", APP),
                    ("code", &code),
                    ("redirect_uri", APP_CALLBACK),
                    ("code_verifier", verifier.secret()),
                ],
            )
            .await
            .json(401)["error"],
        "invalid_client",
        "the confidential browser client cannot exchange without authentication"
    );
    let exchange =
        |code, verifier| authorize.exchange(&browser, base, code, verifier, "client_secret_post");
    let tokens = exchange(&code, &verifier).await.json(200);
    assert!(tokens.get("refresh_token").is_none());
    let scopes = tokens["scope"]
        .as_str()
        .unwrap()
        .split_whitespace()
        .collect::<BTreeSet<_>>();
    assert_eq!(scopes, SCOPES.split_whitespace().collect());
    let access = &tokens["access_token"];
    let identity = claims(&key, &tokens["id_token"], base, APP, SUBJECT);
    let access_claims = claims(&key, access, base, "fixture-resource", SUBJECT);
    for claim in [&identity, &access_claims] {
        assert_eq!(claim["roles"], json!(["admin"]));
        verified_email(claim);
    }
    assert_eq!(identity["nonce"], Authorization::NONCE);
    let userinfo = bearer(&browser, base, "/userinfo", access).await.json(200);
    assert_eq!(userinfo["sub"], SUBJECT);
    assert_eq!(userinfo["groups"], json!(["admin"]));
    assert_eq!(userinfo["roles"], json!(["admin"]));
    verified_email(&userinfo);
    assert_eq!(
        exchange(&code, &verifier).await.json(400)["error"],
        "invalid_grant",
        "single-use code"
    );
    let fresh = authorize.code(&browser, base).await;
    let (_, wrong) = PkceCodeChallenge::new_random_sha256();
    assert_eq!(
        exchange(&fresh, &wrong).await.json(400)["error"],
        "invalid_grant",
        "wrong PKCE verifier"
    );
    let refresh = browser
        .post(
            base,
            "/oauth2/token",
            &[
                ("grant_type", "refresh_token"),
                ("client_id", APP),
                ("client_secret", APP_SECRET),
                ("refresh_token", "not-issued"),
            ],
        )
        .await;
    assert_eq!(refresh.json(400)["error"], "unsupported_grant_type");

    async fn machine(browser: &Browser, base: &str, scope: &str) -> Reply {
        token_with_basic(
            browser,
            base,
            "grafana-api",
            MACHINE_SECRET,
            &[("grant_type", "client_credentials"), ("scope", scope)],
        )
        .await
    }
    assert_eq!(
        browser
            .post(
                base,
                "/oauth2/token",
                &[
                    ("grant_type", "client_credentials"),
                    ("client_id", "grafana-api"),
                    ("scope", "grafana.api"),
                ],
            )
            .await
            .json(401)["error"],
        "invalid_client",
        "the confidential machine client cannot exchange without authentication"
    );
    let invalid_credentials = browser
        .send(
            Method::POST,
            base,
            "/oauth2/token",
            Some(&[
                ("grant_type", "client_credentials"),
                ("scope", "grafana.api"),
            ]),
            &[("Authorization", "Basic invalid")],
        )
        .await;
    assert_eq!(invalid_credentials.json(401)["error"], "invalid_client");
    assert_eq!(
        machine(&browser, base, "openid").await.json(400)["error"],
        "invalid_scope"
    );
    let machine_reply = machine(&browser, base, "grafana.api").await;
    assert_eq!(machine_reply.header("cache-control"), "no-store");
    let machine_tokens = machine_reply.json(200);
    assert!(machine_tokens.get("refresh_token").is_none());
    let machine_token = &machine_tokens["access_token"];
    let machine_claims = claims(&key, machine_token, base, "grafana", "grafana-api");
    assert_eq!(machine_claims["roles"], json!(["service"]));
    let handoff = browser.get(base, FORWARD_AUTH).await;
    assert_eq!(handoff.status, 204);
    assert!(!handoff.headers.contains_key("x-webauth-user"));
    let forwarded = bearer(&browser, base, FORWARD_AUTH, machine_token).await;
    assert_eq!(forwarded.status, 204);
    assert_eq!(forwarded.header("x-webauth-user"), "service:grafana-api");
    assert_eq!(forwarded.header("x-webauth-role"), "Admin");
    assert_eq!(
        bearer(&browser, base, FORWARD_AUTH, access).await.status,
        403
    );
}

#[tokio::test]
async fn configured_application_profiles_share_sso_and_get_canonical_userinfo() {
    let (server, _provider) = setup(false).await;
    let base = &server.base;
    let browser = Browser::new();
    let key = jwk(&browser, base).await;
    redirect(password_login(&browser, base).await, base, "/");
    for (client, callback, methods) in PROFILES {
        for method in methods {
            let (challenge, verifier) = PkceCodeChallenge::new_random_sha256();
            let request = Authorization {
                client,
                callback,
                ..Authorization::app(&challenge)
            };
            let code = request.code(&browser, base).await;
            let tokens = request
                .exchange(&browser, base, &code, &verifier, method)
                .await
                .json(200);
            claims(&key, &tokens["id_token"], base, client, SUBJECT);
            let profile = bearer(&browser, base, "/userinfo", &tokens["access_token"])
                .await
                .json(200);
            assert_eq!(profile["sub"], SUBJECT);
            verified_email(&profile);
        }
    }
}
