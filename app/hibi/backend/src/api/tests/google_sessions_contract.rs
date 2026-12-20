use super::*;

mod account_deletion_contract;

use crate::{
    google_auth::{GOOGLE_ISSUER, GoogleVerifier},
    google_sessions::{self, LinkWindow},
};

const SERVER: &str = "123456789-fixture-server.apps.googleusercontent.com";
const ANDROID: &str = "123456789-fixture-android.apps.googleusercontent.com";
const SIGN_IN: &str = "/api/v1/auth/google/session";
const CHALLENGE: &str = "/api/v1/auth/google/challenge";
const LINK: &str = "/api/v1/auth/google/link";
const LINK_CHALLENGE: &str = "/api/v1/auth/google/link/challenge";
const REFRESH: &str = "/api/v1/auth/session/refresh";
const REVOKE: &str = "/api/v1/auth/session/revoke";
const ACCOUNT: &str = "/api/v1/account";

fn google_key() -> (Arc<GoogleVerifier>, EncodingKey) {
    let signer = key();
    let mut jwk = Jwk::from_encoding_key(&signer, Algorithm::RS256).unwrap();
    jwk.common.key_id = Some("synthetic-google".into());
    let verifier = GoogleVerifier::new(SERVER, ANDROID).unwrap();
    verifier
        .set_keys(
            JwkSet { keys: vec![jwk] },
            jsonwebtoken::get_current_timestamp() + 100,
        )
        .unwrap();
    (Arc::new(verifier), signer)
}

fn legacy_key() -> (Arc<dyn LoginIdentityProvider>, EncodingKey) {
    let signer = key();
    let mut jwk = Jwk::from_encoding_key(&signer, Algorithm::RS256).unwrap();
    jwk.common.key_id = Some("fixture".into());
    (
        Arc::new(CalciferOidc::new(ISSUER, JwkSet { keys: vec![jwk] }).unwrap()),
        signer,
    )
}

fn assertion(key: &EncodingKey, nonce: &str, subject: &str) -> String {
    let mut header = Header::new(Algorithm::RS256);
    header.kid = Some("synthetic-google".into());
    let now = jsonwebtoken::get_current_timestamp();
    encode(
        &header,
        &json!({
            "iss": "accounts.google.com", "aud": SERVER, "azp": ANDROID,
            "sub": subject, "nonce": nonce, "iat": now, "exp": now + 60,
            "email": "same@example.test"
        }),
        key,
    )
    .unwrap()
}

const WEB: &str = "123456789-fixture-deletion.apps.googleusercontent.com";
const WEB_LOGIN: &str = "/api/v1/account-deletion/web/login";
const WEB_CALLBACK: &str = "/api/v1/account-deletion/web/callback";
const WEB_SESSION: &str = "/api/v1/account-deletion/web/session";

fn deletion_assertion(
    key: &EncodingKey,
    nonce: &str,
    subject: &str,
    presenter: Option<&str>,
) -> String {
    let mut header = Header::new(Algorithm::RS256);
    header.kid = Some("synthetic-google".into());
    let now = jsonwebtoken::get_current_timestamp();
    let mut claims = json!({"iss": GOOGLE_ISSUER, "aud": WEB, "sub": subject,
        "nonce": nonce, "iat": now, "exp": now + 60});
    if let Some(presenter) = presenter {
        claims["azp"] = json!(presenter);
    }
    encode(&header, &claims, key).unwrap()
}

type Exchanges = Arc<std::sync::Mutex<std::collections::HashMap<String, (String, String)>>>;

fn web_config(google: &GoogleVerifier) -> (crate::deletion_web::Config, Exchanges) {
    use aws_lc_rs::digest::{SHA256, digest};
    use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
    let pending = Exchanges::default();
    let fixture = pending.clone();
    let config = crate::deletion_web::Config::fixture(
        google.deletion_web_audience(WEB).unwrap(),
        move |code, verifier| {
            let (challenge, assertion) = fixture.lock().unwrap().remove(code)?;
            (challenge == URL_SAFE_NO_PAD.encode(digest(&SHA256, verifier.as_bytes())))
                .then_some(assertion)
        },
    );
    (config, pending)
}

struct BrowserLogin {
    cookie: String,
    state: String,
    nonce: String,
    challenge: String,
}

fn response_cookie(response: &Response, name: &str) -> String {
    response
        .headers()
        .get_all(header::SET_COOKIE)
        .iter()
        .find_map(|value| {
            value
                .to_str()
                .unwrap()
                .split(';')
                .next()
                .filter(|pair| pair.starts_with(name))
        })
        .unwrap()
        .to_owned()
}

async fn browser_call(
    router: &Router,
    method: &str,
    path: &str,
    origin: Option<&str>,
    cookie: Option<&str>,
) -> Response {
    let mut request = Request::builder().method(method).uri(path);
    if let Some(origin) = origin {
        request = request.header(header::ORIGIN, origin);
    }
    if let Some(cookie) = cookie {
        request = request.header(header::COOKIE, cookie);
    }
    router
        .clone()
        .oneshot(request.body(Body::empty()).unwrap())
        .await
        .unwrap()
}

async fn web_login(router: &Router) -> BrowserLogin {
    let response = browser_call(router, "GET", WEB_LOGIN, None, None).await;
    assert_eq!(response.status(), StatusCode::SEE_OTHER);
    assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
    assert_eq!(response.headers()[header::REFERRER_POLICY], "no-referrer");
    assert!(
        response.headers()[header::SET_COOKIE]
            .to_str()
            .unwrap()
            .ends_with("Secure; HttpOnly; SameSite=Lax")
    );
    let target = url::Url::parse(response.headers()[header::LOCATION].to_str().unwrap()).unwrap();
    assert_eq!(target.host_str(), Some("accounts.google.com"));
    let mut params: std::collections::HashMap<_, _> = target.query_pairs().into_owned().collect();
    assert_eq!(params["response_type"], "code");
    assert_eq!(params["scope"], "openid");
    assert_eq!(params["client_id"], WEB);
    assert_eq!(
        params["redirect_uri"],
        format!("https://api.hibi.calcifer.tech{WEB_CALLBACK}")
    );
    assert_eq!(params["code_challenge_method"], "S256");
    assert!(!params.contains_key("code_verifier"));
    BrowserLogin {
        cookie: response_cookie(&response, "__Host-hibi-delete-login="),
        state: params.remove("state").unwrap(),
        nonce: params.remove("nonce").unwrap(),
        challenge: params.remove("code_challenge").unwrap(),
    }
}

async fn browser_callback(
    router: &Router,
    login: &BrowserLogin,
    code: &str,
    cookie: Option<&str>,
) -> Response {
    browser_call(
        router,
        "GET",
        &format!("{WEB_CALLBACK}?state={}&code={code}", login.state),
        None,
        cookie,
    )
    .await
}

async fn web_grant(
    router: &Router,
    exchanges: &Exchanges,
    signer: &EncodingKey,
    subject: &str,
) -> String {
    let login = web_login(router).await;
    exchanges.lock().unwrap().insert(
        login.state.clone(),
        (
            login.challenge.clone(),
            deletion_assertion(signer, &login.nonce, subject, Some(WEB)),
        ),
    );
    let response = browser_callback(router, &login, &login.state, Some(&login.cookie)).await;
    assert_eq!(
        response.headers()[header::LOCATION],
        "https://hibi.calcifer.tech/delete-account"
    );
    assert!(
        response
            .headers()
            .get_all(header::SET_COOKIE)
            .iter()
            .any(|value| value
                .to_str()
                .unwrap()
                .ends_with("Secure; HttpOnly; SameSite=Strict"))
    );
    response_cookie(&response, "__Host-hibi-delete-session=")
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn deletion_web_requires_bound_browser_pkce_nonce_audience_and_account() {
    use crate::deletion_web::ORIGIN;
    let pool = fixture_pool(
        "deletion_web_contract",
        "CREATE SCHEMA deletion_web_contract",
    )
    .await;
    let (google, signer) = google_key();
    assert!(google.deletion_web_audience(SERVER).is_err());
    assert!(google.deletion_web_audience(ANDROID).is_err());
    let account = legacy_account(&pool, "fixture-account").await;
    sqlx::query(
        "INSERT INTO login_identities (issuer, subject, account_id) VALUES ($1, 'bound', $2)",
    )
    .bind(GOOGLE_ISSUER)
    .bind(account)
    .execute(&pool)
    .await
    .unwrap();
    for signup in [false, true] {
        let (config, exchanges) = web_config(&google);
        let router = crate::deletion_web::router(pool.clone(), google.clone(), config)
            .merge(google_sessions::router_with_signup(
                pool.clone(),
                google.clone(),
                signup,
            ))
            .merge(session_router(pool.clone()));
        let fail = "https://hibi.calcifer.tech/delete-account?login=failed";
        for case in [
            "wrong browser",
            "wrong state",
            "expired",
            "wrong verifier",
            "wrong audience",
            "wrong presenter",
            "wrong nonce",
            "unbound",
        ] {
            let login = web_login(&router).await;
            let code = login.state.clone();
            let other = web_login(&router).await;
            let proof = match case {
                "wrong audience" => assertion(&signer, &login.nonce, "bound"),
                "wrong presenter" => {
                    deletion_assertion(&signer, &login.nonce, "bound", Some(ANDROID))
                }
                "wrong nonce" => deletion_assertion(&signer, &other.nonce, "bound", None),
                "unbound" => deletion_assertion(&signer, &login.nonce, "unbound", None),
                _ => deletion_assertion(&signer, &login.nonce, "bound", None),
            };
            exchanges.lock().unwrap().insert(
                code.clone(),
                (
                    if case == "wrong verifier" {
                        other.challenge.clone()
                    } else {
                        login.challenge.clone()
                    },
                    proof,
                ),
            );
            if case == "expired" {
                let digest =
                    aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA256, login.state.as_bytes());
                sqlx::query("UPDATE hibi_deletion_web_logins SET expires_at = now() WHERE state_digest = $1")
                    .bind(digest.as_ref()).execute(&pool).await.unwrap();
            }
            let response = browser_callback(
                &router,
                if case == "wrong state" {
                    &other
                } else {
                    &login
                },
                &code,
                Some(if case == "wrong browser" {
                    &other.cookie
                } else {
                    &login.cookie
                }),
            )
            .await;
            assert_eq!(response.headers()[header::LOCATION], fail, "{case}");
            assert!(!response.headers().contains_key(header::SET_COOKIE));
        }
        let login = web_login(&router).await;
        exchanges.lock().unwrap().insert(
            login.state.clone(),
            (
                login.challenge.clone(),
                deletion_assertion(&signer, &login.nonce, "bound", None),
            ),
        );
        let (first, second) = tokio::join!(
            browser_callback(&router, &login, &login.state, Some(&login.cookie)),
            browser_callback(&router, &login, &login.state, Some(&login.cookie))
        );
        let (success, replay) = if first.headers()[header::LOCATION] == fail {
            (second, first)
        } else {
            (first, second)
        };
        assert_eq!(replay.headers()[header::LOCATION], fail);
        let cookie = response_cookie(&success, "__Host-hibi-delete-session=");
        for (origin, status) in [
            (Some(ORIGIN), StatusCode::NO_CONTENT),
            (None, StatusCode::UNAUTHORIZED),
            (Some("https://other.example.test"), StatusCode::UNAUTHORIZED),
        ] {
            let status_response =
                browser_call(&router, "GET", WEB_SESSION, origin, Some(&cookie)).await;
            assert_eq!(status_response.status(), status);
            assert_eq!(
                status_response
                    .headers()
                    .get(header::ACCESS_CONTROL_ALLOW_CREDENTIALS)
                    .is_some(),
                origin == Some(ORIGIN)
            );
        }
        assert_eq!(
            browser_call(
                &router,
                "GET",
                &format!("{SPACES}/{account}/shopping/carts"),
                Some(ORIGIN),
                Some(&cookie)
            )
            .await
            .status(),
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            browser_call(&router, "POST", ACCOUNT, Some(ORIGIN), Some(&cookie))
                .await
                .status(),
            StatusCode::UNAUTHORIZED
        );
        let rows: (i64, i64, i64, i64) = sqlx::query_as(
            "SELECT (SELECT count(*) FROM accounts), (SELECT count(*) FROM login_identities),
             (SELECT count(*) FROM hibi_google_admissions), (SELECT count(*) FROM hibi_sessions)",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(rows, (1, 2, 0, 0));
    }
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn deletion_web_limits_login_requests_and_retires_the_old_exchange() {
    let pool = fixture_pool("deletion_web_limits", "CREATE SCHEMA deletion_web_limits").await;
    let (google, _) = google_key();
    let (config, _) = web_config(&google);
    let router = crate::deletion_web::router(pool, google, config);
    for (path, status) in [
        (
            "/api/v1/account-deletion/web/challenge",
            StatusCode::NOT_FOUND,
        ),
        (WEB_SESSION, StatusCode::METHOD_NOT_ALLOWED),
    ] {
        assert_eq!(
            browser_call(&router, "POST", path, None, None)
                .await
                .status(),
            status
        );
    }
    for _ in 0..120 {
        assert_eq!(
            browser_call(&router, "GET", WEB_LOGIN, None, None)
                .await
                .status(),
            StatusCode::SEE_OTHER
        );
    }
    assert_eq!(
        browser_call(&router, "GET", WEB_LOGIN, None, None)
            .await
            .status(),
        StatusCode::TOO_MANY_REQUESTS
    );
}

async fn nonce(router: &Router, path: &str, legacy: Option<&str>) -> String {
    let response = raw_call(router, "POST", path, legacy, None).await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
    let body: Value =
        serde_json::from_slice(&to_bytes(response.into_body(), 4096).await.unwrap()).unwrap();
    body["nonce"].as_str().unwrap().into()
}

async fn post(
    router: &Router,
    path: &str,
    token: Option<&str>,
    json: Value,
) -> (StatusCode, Value) {
    call(router, "POST", path, token, Some(json)).await
}

async fn admit(pool: &PgPool, subject: &str, account: Option<Uuid>, time_read: bool) {
    sqlx::query("INSERT INTO hibi_google_admissions (subject, existing_account_id, time_read) VALUES ($1, $2, $3)")
        .bind(subject).bind(account).bind(time_read).execute(pool).await.unwrap();
}

async fn legacy_account(pool: &PgPool, subject: &str) -> Uuid {
    resolve_account(
        pool,
        &VerifiedLogin {
            issuer: ISSUER.into(),
            subject: subject.into(),
            scope: String::new(),
            issued_at: 0,
        },
    )
    .await
    .unwrap()
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn authenticates_only_admitted_subjects_and_enforces_opaque_session_permissions() {
    let pool = fixture_pool(
        "google_session_contract",
        "CREATE SCHEMA google_session_contract",
    )
    .await;
    let (verifier, signer) = google_key();
    let router =
        google_sessions::router(pool.clone(), verifier).merge(session_router(pool.clone()));
    admit(&pool, "approved", None, true).await;
    admit(&pool, "ordinary", None, false).await;
    assert_eq!(
        call(&router, "POST", LINK_CHALLENGE, None, None).await.0,
        StatusCode::NOT_FOUND
    );

    // A rejected session consumes a verified nonce, even if the subject is approved later.
    let denied = assertion(
        &signer,
        &nonce(&router, CHALLENGE, None).await,
        "unapproved",
    );
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": denied}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let accounts: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(accounts, 0);
    admit(&pool, "unapproved", None, false).await;
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": denied}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );

    let expired = nonce(&router, CHALLENGE, None).await;
    sqlx::query("UPDATE hibi_google_challenges SET expires_at = now() WHERE nonce_hash = $1")
        .bind(aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA256, expired.as_bytes()).as_ref())
        .execute(&pool)
        .await
        .unwrap();
    let expired = assertion(&signer, &expired, "approved");
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": expired}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );

    let first_jwt = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "approved");
    let second_jwt = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "approved");
    assert_eq!(
        call(&router, "POST", ACCOUNT, Some(&first_jwt), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let (first, second) = tokio::join!(
        post(&router, SIGN_IN, None, json!({"id_token": first_jwt})),
        post(&router, SIGN_IN, None, json!({"id_token": second_jwt}))
    );
    assert_eq!((first.0, second.0), (StatusCode::OK, StatusCode::OK));
    let count: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(count, 1);
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": first_jwt}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let access = first.1["access_token"].as_str().unwrap();
    let old_refresh = first.1["refresh_token"].as_str().unwrap();
    let time = raw_call(&router, "GET", crate::PATH, Some(access), None).await;
    assert_eq!(time.status(), StatusCode::OK);
    assert_eq!(time.headers()["deprecation"], "@1796601600");
    assert_eq!(
        call(&router, "POST", ACCOUNT, Some(old_refresh), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        post(&router, REFRESH, None, json!({"refresh_token": access}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let (ok, next) = post(
        &router,
        REFRESH,
        None,
        json!({"refresh_token": old_refresh}),
    )
    .await;
    assert_eq!(ok, StatusCode::OK);
    assert_eq!(
        post(
            &router,
            REFRESH,
            None,
            json!({"refresh_token": old_refresh})
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    let next_access = next["access_token"].as_str().unwrap();
    assert_eq!(
        post(&router, REVOKE, None, json!({"refresh_token": old_refresh}))
            .await
            .0,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        call(&router, "POST", ACCOUNT, Some(next_access), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(
            &router,
            "POST",
            ACCOUNT,
            second.1["access_token"].as_str(),
            None
        )
        .await
        .0,
        StatusCode::OK
    );

    let ordinary_jwt = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "ordinary");
    let ordinary = post(&router, SIGN_IN, None, json!({"id_token": ordinary_jwt})).await;
    assert_eq!(ordinary.0, StatusCode::OK);
    let ordinary_access = ordinary.1["access_token"].as_str();
    assert_eq!(
        call(&router, "POST", ACCOUNT, ordinary_access, None)
            .await
            .0,
        StatusCode::OK
    );
    assert_eq!(
        call(&router, "GET", crate::PATH, ordinary_access, None).await,
        (StatusCode::FORBIDDEN, json!({"error":"insufficient_scope"}))
    );
}

fn code_digest(code: &str) -> aws_lc_rs::digest::Digest {
    aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA256, code.as_bytes())
}

async fn install_code(pool: &PgPool, code: &str) -> Result<(), sqlx::Error> {
    sqlx::query(
        "INSERT INTO hibi_google_activation_codes (code_digest, expires_at)
         VALUES ($1, statement_timestamp() + interval '15 minutes')",
    )
    .bind(code_digest(code).as_ref())
    .execute(pool)
    .await?;
    Ok(())
}

async fn activation(router: &Router, assertion: &str, code: Value) -> (StatusCode, Value) {
    post(
        router,
        SIGN_IN,
        None,
        json!({"id_token": assertion, "activation_code": code}),
    )
    .await
}

fn denied() -> (StatusCode, Value) {
    (StatusCode::UNAUTHORIZED, json!({"error":"unauthorized"}))
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn open_signup_is_idempotent_and_cannot_restore_a_removed_admission() {
    let pool = fixture_pool("google_open_signup", "CREATE SCHEMA google_open_signup").await;
    let (verifier, signer) = google_key();
    let router = google_sessions::router_with_signup(pool.clone(), verifier.clone(), true)
        .merge(session_router(pool.clone()));
    let first = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "alice");
    let retry = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "alice");
    let (alice, concurrent) = tokio::join!(
        post(&router, SIGN_IN, None, json!({"id_token": first})),
        post(&router, SIGN_IN, None, json!({"id_token": retry}))
    );
    assert_eq!((alice.0, concurrent.0), (StatusCode::OK, StatusCode::OK));
    let alice_access = alice.1["access_token"].as_str();
    let account = call(&router, "POST", ACCOUNT, alice_access, None).await;
    assert_eq!(account.0, StatusCode::OK);
    assert_eq!(
        call(
            &router,
            "POST",
            ACCOUNT,
            concurrent.1["access_token"].as_str(),
            None
        )
        .await,
        account
    );
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": first})).await,
        denied()
    );
    let (status, space) = call(
        &router,
        "POST",
        "/api/v1/spaces",
        alice_access,
        Some(json!({"name":"Alice's space"})),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let carts = format!(
        "/api/v1/spaces/{}/shopping/carts",
        space["id"].as_str().unwrap()
    );
    assert_eq!(
        call(
            &router,
            "POST",
            &carts,
            alice_access,
            Some(json!({"name":"Alice's cart"}))
        )
        .await
        .0,
        StatusCode::CREATED
    );

    // Assertions from these distinct subjects deliberately share the same email.
    let bob = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "bob");
    let (status, bob) = post(&router, SIGN_IN, None, json!({"id_token": bob})).await;
    assert_eq!(status, StatusCode::OK);
    let bob_access = bob["access_token"].as_str();
    assert_ne!(
        call(&router, "POST", ACCOUNT, bob_access, None).await,
        account
    );
    assert_eq!(
        call(&router, "GET", "/api/v1/spaces", bob_access, None).await,
        (StatusCode::OK, json!({"spaces": []}))
    );
    assert_eq!(
        call(&router, "GET", &carts, bob_access, None).await.0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        call(&router, "GET", crate::PATH, bob_access, None).await.0,
        StatusCode::FORBIDDEN
    );
    let invalid = assertion(&signer, "never-issued", "unknown");
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": invalid})).await,
        denied()
    );

    let code = "ba".repeat(32);
    install_code(&pool, &code).await.unwrap();
    let with_code = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "carol");
    assert_eq!(activation(&router, &with_code, json!(code)).await, denied());
    let code_unused = sqlx::query_scalar::<_, bool>(
        "SELECT consumed_at IS NULL FROM hibi_google_activation_codes",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert!(code_unused);

    let private = google_sessions::router(pool.clone(), verifier);
    let new_subject = assertion(&signer, &nonce(&private, CHALLENGE, None).await, "carol");
    assert_eq!(
        post(&private, SIGN_IN, None, json!({"id_token": new_subject})).await,
        denied()
    );
    let returning = assertion(&signer, &nonce(&private, CHALLENGE, None).await, "bob");
    assert_eq!(
        post(&private, SIGN_IN, None, json!({"id_token": returning}))
            .await
            .0,
        StatusCode::OK
    );
    sqlx::query("DELETE FROM hibi_google_admissions WHERE subject = 'alice'")
        .execute(&pool)
        .await
        .unwrap();
    let revoked = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "alice");
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": revoked})).await,
        denied()
    );
    let counts: (i64, i64) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM accounts), (SELECT count(*) FROM hibi_google_admissions)",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(counts, (2, 1));
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn owner_activation_is_atomic_and_creates_a_fresh_google_only_account() {
    let pool = fixture_pool(
        "google_activation_contract",
        "CREATE SCHEMA google_activation_contract",
    )
    .await;
    let (verifier, signer) = google_key();
    let router =
        google_sessions::router(pool.clone(), verifier).merge(session_router(pool.clone()));
    // Even an identical subject string under Calcifer is not the Google identity.
    let old = legacy_account(&pool, "owner").await;
    let space: Uuid = sqlx::query_scalar(
        "INSERT INTO spaces (name, name_key) VALUES ('Legacy', 'legacy') RETURNING id",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    sqlx::query("INSERT INTO space_memberships (space_id, account_id) VALUES ($1, $2)")
        .bind(space)
        .bind(old)
        .execute(&pool)
        .await
        .unwrap();
    let cart: Uuid = sqlx::query_scalar(
        "INSERT INTO shopping_carts (space_id, name) VALUES ($1, 'Old cart') RETURNING id",
    )
    .bind(space)
    .fetch_one(&pool)
    .await
    .unwrap();
    let code = "0a".repeat(32);
    install_code(&pool, &code).await.unwrap();

    // Fail session issuance after provisioning worked; none of it should commit.
    sqlx::query(
        "ALTER TABLE hibi_sessions ADD CONSTRAINT reject_fixture CHECK (subject <> 'owner')",
    )
    .execute(&pool)
    .await
    .unwrap();
    let jwt = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "owner");
    assert_eq!(
        activation(&router, &jwt, json!(code)).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    let state: (i64, i64, i64, bool) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM accounts), (SELECT count(*) FROM login_identities),
                (SELECT count(*) FROM hibi_google_admissions), consumed_at IS NULL
         FROM hibi_google_activation_codes",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(state, (1, 1, 0, true));
    sqlx::query("ALTER TABLE hibi_sessions DROP CONSTRAINT reject_fixture")
        .execute(&pool)
        .await
        .unwrap();

    let jwt = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "owner");
    let (status, session) = activation(&router, &jwt, json!(code)).await;
    assert_eq!(status, StatusCode::OK);
    let access = session["access_token"].as_str();
    let (status, account) = call(&router, "POST", ACCOUNT, access, None).await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(account["account_id"], old.to_string());
    assert_eq!(
        call(&router, "GET", "/api/v1/spaces", access, None).await,
        (StatusCode::OK, json!({"spaces": []}))
    );
    assert_eq!(
        call(
            &router,
            "GET",
            &format!("/api/v1/spaces/{space}/shopping/carts"),
            access,
            None
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        call(&router, "GET", crate::PATH, access, None).await.0,
        StatusCode::FORBIDDEN
    );
    let preserved: (bool, bool, bool, bool) = sqlx::query_as(
        "SELECT EXISTS (SELECT 1 FROM login_identities WHERE issuer = $1 AND subject = 'owner' AND account_id = $2),
                EXISTS (SELECT 1 FROM space_memberships WHERE space_id = $3 AND account_id = $2 AND left_at IS NULL),
                EXISTS (SELECT 1 FROM shopping_carts WHERE id = $4 AND space_id = $3 AND name = 'Old cart'),
                EXISTS (SELECT 1 FROM hibi_google_admissions WHERE subject = 'owner' AND existing_account_id IS NULL AND NOT time_read)",
    ).bind(ISSUER).bind(old).bind(space).bind(cart).fetch_one(&pool).await.unwrap();
    assert_eq!(preserved, (true, true, true, true));

    assert_eq!(activation(&router, &jwt, json!(code)).await, denied());
    let fresh = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "owner");
    assert_eq!(activation(&router, &fresh, json!(code)).await, denied());
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": fresh})).await,
        denied()
    );
    let fresh = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "owner");
    let (status, returning) = post(&router, SIGN_IN, None, json!({"id_token": fresh})).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        call(
            &router,
            "POST",
            ACCOUNT,
            returning["access_token"].as_str(),
            None
        )
        .await,
        (StatusCode::OK, account)
    );
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn owner_activation_denies_bad_proofs_and_existing_subjects_without_fallback() {
    let pool = fixture_pool(
        "google_activation_denials",
        "CREATE SCHEMA google_activation_denials",
    )
    .await;
    let (verifier, signer) = google_key();
    let router =
        google_sessions::router(pool.clone(), verifier).merge(session_router(pool.clone()));
    let old = legacy_account(&pool, "legacy").await;
    admit(&pool, "legacy-admitted", Some(old), false).await;
    admit(&pool, "otherwise-approved", None, true).await;
    sqlx::query("INSERT INTO login_identities (issuer, subject, account_id) VALUES ($1, 'already-bound', $2)")
        .bind(GOOGLE_ISSUER).bind(old).execute(&pool).await.unwrap();
    let code = "1b".repeat(32);
    let expired = "2c".repeat(32);
    sqlx::query(
        "INSERT INTO hibi_google_activation_codes (code_digest, issued_at, expires_at)
         VALUES ($1, now() - interval '16 minutes', now() - interval '1 minute')",
    )
    .bind(code_digest(&expired).as_ref())
    .execute(&pool)
    .await
    .unwrap();
    install_code(&pool, &code).await.unwrap();
    for invalid in [
        Value::Null,
        json!(42),
        json!({}),
        json!(""),
        json!("A".repeat(64)),
        json!("é".repeat(32)),
        json!("3d".repeat(32)),
        json!(expired),
    ] {
        let jwt = assertion(
            &signer,
            &nonce(&router, CHALLENGE, None).await,
            "otherwise-approved",
        );
        assert_eq!(activation(&router, &jwt, invalid).await, denied());
    }
    for subject in ["legacy-admitted", "otherwise-approved", "already-bound"] {
        let jwt = assertion(&signer, &nonce(&router, CHALLENGE, None).await, subject);
        assert_eq!(activation(&router, &jwt, json!(code)).await, denied());
    }
    let issued = nonce(&router, CHALLENGE, None).await;
    let wrong_signer = assertion(&key(), &issued, "new-owner");
    assert_eq!(
        activation(&router, &wrong_signer, json!(code)).await,
        denied()
    );
    let unissued = assertion(&signer, &"4e".repeat(32), "new-owner");
    assert_eq!(activation(&router, &unissued, json!(code)).await, denied());
    let expired_nonce = nonce(&router, CHALLENGE, None).await;
    sqlx::query("UPDATE hibi_google_challenges SET expires_at = now() WHERE nonce_hash = $1")
        .bind(code_digest(&expired_nonce).as_ref())
        .execute(&pool)
        .await
        .unwrap();
    let jwt = assertion(&signer, &expired_nonce, "new-owner");
    assert_eq!(activation(&router, &jwt, json!(code)).await, denied());
    let counts: (i64, i64, i64, i64, i64) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM accounts), (SELECT count(*) FROM login_identities),
                (SELECT count(*) FROM hibi_google_admissions), (SELECT count(*) FROM hibi_sessions),
                (SELECT count(*) FROM hibi_google_activation_codes WHERE consumed_at IS NOT NULL)",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(counts, (1, 2, 2, 0, 0));
    let jwt = assertion(&signer, &issued, "new-owner");
    assert_eq!(
        activation(&router, &jwt, json!(code)).await.0,
        StatusCode::OK
    );
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn owner_activation_serializes_competing_subjects_and_bounds_operator_issuance() {
    let schema = "google_activation_race";
    let pool = fixture_pool(schema, "CREATE SCHEMA google_activation_race").await;
    let (verifier, signer) = google_key();
    let router = google_sessions::router(pool.clone(), verifier);
    let code = "5f".repeat(32);
    let next = "6a".repeat(32);
    let too_long = sqlx::query(
        "INSERT INTO hibi_google_activation_codes (code_digest, expires_at)
         VALUES ($1, statement_timestamp() + interval '16 minutes')",
    )
    .bind(code_digest(&next).as_ref())
    .execute(&pool)
    .await;
    assert!(
        too_long
            .unwrap_err()
            .as_database_error()
            .unwrap()
            .is_check_violation()
    );
    install_code(&pool, &code).await.unwrap();
    assert!(
        install_code(&pool, &next)
            .await
            .unwrap_err()
            .as_database_error()
            .unwrap()
            .code()
            .as_deref()
            == Some("23P01")
    );

    let first = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "one");
    let second = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "two");
    let mut lock = pool.begin().await.unwrap();
    sqlx::query("SELECT 1 FROM hibi_google_activation_codes WHERE code_digest = $1 FOR UPDATE")
        .bind(code_digest(&code).as_ref())
        .fetch_one(&mut *lock)
        .await
        .unwrap();
    let (first, second, ()) = tokio::join!(
        activation(&router, &first, json!(code)),
        activation(&router, &second, json!(code)),
        async {
            tokio::time::timeout(std::time::Duration::from_secs(5), async {
                loop {
                    let waiting: i64 = sqlx::query_scalar(
                        "SELECT count(*) FROM pg_stat_activity WHERE application_name = $1 AND wait_event_type = 'Lock'",
                    ).bind(schema).fetch_one(&pool).await.unwrap();
                    if waiting == 2 { break; }
                    tokio::time::sleep(std::time::Duration::from_millis(10)).await;
                }
            }).await.expect("both activation requests must contend for the operator code");
            lock.rollback().await.unwrap();
        },
    );
    match (first, second) {
        ((StatusCode::OK, _), rejected) | (rejected, (StatusCode::OK, _)) => {
            assert_eq!(rejected, denied())
        }
        _ => panic!("exactly one activation must succeed"),
    }
    let counts: (i64, i64, i64, i64, i64) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM accounts), (SELECT count(*) FROM login_identities),
                (SELECT count(*) FROM hibi_google_admissions), (SELECT count(*) FROM hibi_sessions),
                (SELECT count(*) FROM hibi_google_activation_codes WHERE consumed_at IS NOT NULL)",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(counts, (1, 1, 1, 1, 1));
    assert!(
        install_code(&pool, &code)
            .await
            .unwrap_err()
            .as_database_error()
            .unwrap()
            .is_unique_violation()
    );
    install_code(&pool, &next).await.unwrap();
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn linking_requires_both_proofs_and_preserves_the_legacy_shopping_account() {
    let pool = fixture_pool("google_link_contract", "CREATE SCHEMA google_link_contract").await;
    let (google, signer) = google_key();
    let (legacy, legacy_signer) = legacy_key();
    let router = google_sessions::linking_router(
        pool.clone(),
        google.clone(),
        LinkWindow {
            legacy: legacy.clone(),
            expires_at: jsonwebtoken::get_current_timestamp() + 120,
        },
    )
    .merge(session_router(pool.clone()));
    let previous = legacy_account(&pool, "old-account").await;
    let other = legacy_account(&pool, "other-account").await;
    admit(&pool, "migrating", Some(previous), false).await;
    admit(&pool, "different", Some(other), false).await;
    admit(&pool, "conflicted", Some(previous), false).await;
    sqlx::query(
        "INSERT INTO login_identities (issuer, subject, account_id) VALUES ($1, 'conflicted', $2)",
    )
    .bind(GOOGLE_ISSUER)
    .bind(other)
    .execute(&pool)
    .await
    .unwrap();

    let space: Uuid = sqlx::query_scalar(
        "INSERT INTO spaces (name, name_key) VALUES ('Shared', 'shared') RETURNING id",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    sqlx::query("INSERT INTO space_memberships (space_id, account_id) VALUES ($1, $2)")
        .bind(space)
        .bind(previous)
        .execute(&pool)
        .await
        .unwrap();
    let cart: Uuid = sqlx::query_scalar(
        "INSERT INTO shopping_carts (space_id, name) VALUES ($1, 'Market') RETURNING id",
    )
    .bind(space)
    .fetch_one(&pool)
    .await
    .unwrap();
    sqlx::query("INSERT INTO shopping_cart_positions (space_id, account_id, cart_id, position) VALUES ($1, $2, $3, 1)")
        .bind(space).bind(previous).bind(cart).execute(&pool).await.unwrap();
    let item: Uuid = sqlx::query_scalar("INSERT INTO shopping_items (cart_id, name, quantity, note, created_by) VALUES ($1, 'Bread', '2 pieces', 'Wholegrain', $2) RETURNING id")
        .bind(cart).bind(previous).fetch_one(&pool).await.unwrap();
    sqlx::query("INSERT INTO shopping_item_archive (
        id, cart_id, name, created_at, space_id, removed_by, removal_cause,
        catalog_draft_product, catalog_draft_quantity, catalog_server_product, catalog_server_quantity
    ) VALUES (gen_random_uuid(), $1, 'Archived', now(), $2, $3, 'item_deleted', 'unknown', 'unknown', 'unknown', 'unknown')")
        .bind(cart).bind(space).bind(previous).execute(&pool).await.unwrap();
    sqlx::query("INSERT INTO space_invitations (space_id, created_by, code_digest, issued_at, expires_at) VALUES ($1, $2, $3, now(), now() + interval '1 hour')")
        .bind(space).bind(previous).bind([1u8; 32].as_ref()).execute(&pool).await.unwrap();
    let shopping = format!("/api/v1/spaces/{space}/shopping/carts");
    let old_proof = bearer(&legacy_signer, "old-account", "old-proof");
    let other_proof = bearer(&legacy_signer, "other-account", "other-proof");
    let compatible = super::router(legacy, pool.clone());
    let (status, baseline) = call(&compatible, "GET", &shopping, Some(&old_proof), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        call(&router, "GET", &shopping, Some(&old_proof), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(&router, "POST", LINK_CHALLENGE, None, None).await.0,
        StatusCode::UNAUTHORIZED
    );
    let no_account_proof = bearer(&legacy_signer, "not-bound", "unlinked-legacy");
    assert_eq!(
        call(
            &router,
            "POST",
            LINK_CHALLENGE,
            Some(&no_account_proof),
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );

    let before_link = assertion(&signer, &nonce(&router, CHALLENGE, None).await, "migrating");
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": before_link}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let wrong_subject = assertion(
        &signer,
        &nonce(&router, LINK_CHALLENGE, Some(&old_proof)).await,
        "different",
    );
    assert_eq!(
        post(
            &router,
            LINK,
            Some(&old_proof),
            json!({"id_token": wrong_subject})
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    let conflict = assertion(
        &signer,
        &nonce(&router, LINK_CHALLENGE, Some(&old_proof)).await,
        "conflicted",
    );
    assert_eq!(
        post(
            &router,
            LINK,
            Some(&old_proof),
            json!({"id_token": conflict})
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );

    let linked = assertion(
        &signer,
        &nonce(&router, LINK_CHALLENGE, Some(&old_proof)).await,
        "migrating",
    );
    assert_eq!(
        post(
            &router,
            LINK,
            Some(&other_proof),
            json!({"id_token": linked})
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        post(&router, SIGN_IN, None, json!({"id_token": linked}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        post(&router, LINK, Some(&old_proof), json!({"id_token": linked}))
            .await
            .0,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        post(&router, LINK, Some(&old_proof), json!({"id_token": linked}))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let repeat = assertion(
        &signer,
        &nonce(&router, LINK_CHALLENGE, Some(&old_proof)).await,
        "migrating",
    );
    assert_eq!(
        post(&router, LINK, Some(&old_proof), json!({"id_token": repeat}))
            .await
            .0,
        StatusCode::NO_CONTENT
    );

    let cutover = google_sessions::router(pool.clone(), google).merge(session_router(pool.clone()));
    let after = assertion(
        &signer,
        &nonce(&cutover, CHALLENGE, None).await,
        "migrating",
    );
    let sign_in = post(&cutover, SIGN_IN, None, json!({"id_token": after})).await;
    assert_eq!(sign_in.0, StatusCode::OK);
    let access = sign_in.1["access_token"].as_str();
    assert_eq!(
        call(&cutover, "POST", ACCOUNT, access, None).await,
        (StatusCode::OK, json!({"account_id": previous.to_string()}))
    );
    assert_eq!(
        call(&cutover, "GET", &shopping, access, None).await,
        (StatusCode::OK, baseline)
    );
    assert_eq!(
        call(&cutover, "POST", LINK_CHALLENGE, Some(&old_proof), None)
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    let count: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(count, 2);
    let preserved: (bool, bool, bool, bool, bool) = sqlx::query_as(
        "SELECT EXISTS (SELECT 1 FROM shopping_carts WHERE id = $1 AND space_id = $2),
            EXISTS (SELECT 1 FROM shopping_items WHERE id = $3 AND created_by = $4 AND note = 'Wholegrain'),
            EXISTS (SELECT 1 FROM shopping_item_archive WHERE cart_id = $1 AND removed_by = $4),
            EXISTS (SELECT 1 FROM space_invitations WHERE space_id = $2 AND created_by = $4),
            EXISTS (SELECT 1 FROM shopping_cart_positions WHERE cart_id = $1 AND account_id = $4 AND position = 1)"
    ).bind(cart).bind(space).bind(item).bind(previous).fetch_one(&pool).await.unwrap();
    assert_eq!(preserved, (true, true, true, true, true));
}
