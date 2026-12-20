use crate::{
    google_auth::{DeletionWebAudience, GOOGLE_ISSUER, GoogleVerifier},
    google_keys,
};
use aws_lc_rs::{digest, rand};
use axum::{
    Json, Router,
    extract::{Query, State, rejection::QueryRejection},
    http::{HeaderMap, StatusCode, header},
    middleware,
    response::{IntoResponse, Response},
    routing::get,
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::Deserialize;
use serde_json::json;
use sqlx::{PgPool, types::Uuid};
use std::{
    fs::File,
    io::Read,
    path::Path,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

const LOGIN: &str = "/api/v1/account-deletion/web/login";
const CALLBACK: &str = "/api/v1/account-deletion/web/callback";
const SESSION: &str = "/api/v1/account-deletion/web/session";
const AUTHORIZATION_URL: &str = "https://accounts.google.com/o/oauth2/v2/auth";
const TOKEN_URL: &str = "https://oauth2.googleapis.com/token";
const REDIRECT_URI: &str = "https://api.hibi.calcifer.tech/api/v1/account-deletion/web/callback";
const PORTAL: &str = "https://hibi.calcifer.tech/delete-account";
const PORTAL_FAILED: &str = "https://hibi.calcifer.tech/delete-account?login=failed";
pub(crate) const ORIGIN: &str = "https://hibi.calcifer.tech";
const FLOW_COOKIE: &str = "__Host-hibi-delete-login";
const GRANT_COOKIE: &str = "__Host-hibi-delete-session";
const LOGIN_SECONDS: i32 = 180;
const GRANT_SECONDS: i32 = 300;
const REQUESTS_PER_MINUTE: u32 = 120;

type Exchange = dyn Fn(&str, &str) -> Result<String, Error> + Send + Sync;

pub(crate) struct Config {
    audience: DeletionWebAudience,
    exchange: Arc<Exchange>,
}

impl Config {
    pub(crate) fn new(
        audience: DeletionWebAudience,
        path: &Path,
        proxy: &str,
    ) -> Result<Self, &'static str> {
        const INVALID: &str = "invalid HIBI_GOOGLE_DELETION_WEB_CLIENT_SECRET_FILE";
        let mut secret = String::new();
        File::open(path)
            .map_err(|_| INVALID)?
            .take(1025)
            .read_to_string(&mut secret)
            .map_err(|_| INVALID)?;
        if secret.len() > 1024 {
            return Err(INVALID);
        }
        secret.truncate(secret.trim_end_matches(['\r', '\n']).len());
        if secret.is_empty() || !secret.bytes().all(|byte| byte.is_ascii_graphic()) {
            return Err(INVALID);
        }
        let client_id = audience.client_id().to_owned();
        let agent = google_keys::Config::new(proxy)?.agent();
        Ok(Self {
            audience,
            exchange: Arc::new(move |code, verifier| {
                exchange_code(&agent, &client_id, &secret, code, verifier)
            }),
        })
    }

    #[cfg(test)]
    pub(crate) fn fixture(
        audience: DeletionWebAudience,
        exchange: impl Fn(&str, &str) -> Option<String> + Send + Sync + 'static,
    ) -> Self {
        Self {
            audience,
            exchange: Arc::new(move |code, verifier| exchange(code, verifier).ok_or(Error::Denied)),
        }
    }
}

fn exchange_code(
    agent: &ureq::Agent,
    client_id: &str,
    secret: &str,
    code: &str,
    verifier: &str,
) -> Result<String, Error> {
    #[derive(Deserialize)]
    struct TokenResponse {
        id_token: String,
    }

    let response = agent
        .post(TOKEN_URL)
        .send_form([
            ("client_id", client_id),
            ("client_secret", secret),
            ("code", code),
            ("code_verifier", verifier),
            ("redirect_uri", REDIRECT_URI),
            ("grant_type", "authorization_code"),
        ])
        .map_err(|error| match error {
            ureq::Error::StatusCode(400) => Error::Denied,
            _ => Error::Unavailable,
        })?;
    if response.status() != StatusCode::OK {
        return Err(Error::Unavailable);
    }
    let mut bytes = Vec::new();
    response
        .into_body()
        .into_reader()
        .take(32769)
        .read_to_end(&mut bytes)
        .map_err(|_| Error::Unavailable)?;
    if bytes.len() > 32768 {
        return Err(Error::Unavailable);
    }
    let response: TokenResponse = serde_json::from_slice(&bytes).map_err(|_| Error::Unavailable)?;
    Ok(response.id_token)
}

#[derive(Clone)]
struct Web {
    pool: PgPool,
    google: Arc<GoogleVerifier>,
    audience: Arc<DeletionWebAudience>,
    exchange: Arc<Exchange>,
    logins: Arc<Budget>,
    callbacks: Arc<Budget>,
}

struct Budget(Mutex<(Instant, u32)>);

impl Budget {
    fn new() -> Self {
        Self(Mutex::new((Instant::now(), 0)))
    }

    fn admit(&self) -> Result<(), Error> {
        let mut window = self.0.lock().map_err(|_| Error::Unavailable)?;
        if window.0.elapsed() >= Duration::from_secs(60) {
            *window = (Instant::now(), 0);
        }
        if window.1 >= REQUESTS_PER_MINUTE {
            return Err(Error::RateLimited);
        }
        window.1 += 1;
        Ok(())
    }
}

pub(crate) fn router(pool: PgPool, google: Arc<GoogleVerifier>, config: Config) -> Router {
    Router::new()
        .route(LOGIN, get(login))
        .route(CALLBACK, get(callback))
        .route(SESSION, get(session))
        .layer(middleware::map_response(private_response))
        .with_state(Web {
            pool,
            google,
            audience: Arc::new(config.audience),
            exchange: config.exchange,
            logins: Arc::new(Budget::new()),
            callbacks: Arc::new(Budget::new()),
        })
}

async fn private_response(mut response: Response) -> Response {
    response.headers_mut().insert(
        header::REFERRER_POLICY,
        header::HeaderValue::from_static("no-referrer"),
    );
    crate::api::no_store(response).await
}

pub(crate) fn portal_origin(headers: &HeaderMap) -> bool {
    let mut values = headers.get_all(header::ORIGIN).iter();
    values.next().is_some_and(|origin| origin == ORIGIN) && values.next().is_none()
}

pub(crate) fn cors(headers: &mut HeaderMap, allowed: bool) {
    headers.insert(header::VARY, header::HeaderValue::from_static("Origin"));
    if allowed {
        headers.insert(
            header::ACCESS_CONTROL_ALLOW_ORIGIN,
            header::HeaderValue::from_static(ORIGIN),
        );
        headers.insert(
            header::ACCESS_CONTROL_ALLOW_CREDENTIALS,
            header::HeaderValue::from_static("true"),
        );
    }
}

#[derive(Debug)]
enum Error {
    Denied,
    RateLimited,
    Unavailable,
}

impl From<sqlx::Error> for Error {
    fn from(_: sqlx::Error) -> Self {
        Self::Unavailable
    }
}

impl IntoResponse for Error {
    fn into_response(self) -> Response {
        let (status, error) = match self {
            Self::Denied => (StatusCode::UNAUTHORIZED, "unauthorized"),
            Self::RateLimited => (StatusCode::TOO_MANY_REQUESTS, "rate_limited"),
            Self::Unavailable => (
                StatusCode::SERVICE_UNAVAILABLE,
                "account_deletion_unavailable",
            ),
        };
        let mut response = (status, Json(json!({"error": error}))).into_response();
        if status == StatusCode::UNAUTHORIZED {
            response.headers_mut().insert(
                header::WWW_AUTHENTICATE,
                header::HeaderValue::from_static("Bearer"),
            );
        }
        response
    }
}

fn secret(prefix: &str) -> Result<String, Error> {
    let mut bytes = [0_u8; 32];
    rand::fill(&mut bytes).map_err(|_| Error::Unavailable)?;
    Ok(format!("{prefix}{}", URL_SAFE_NO_PAD.encode(bytes)))
}

fn secret_digest(value: &str) -> digest::Digest {
    digest::digest(&digest::SHA256, value.as_bytes())
}

const GRANT_PREFIX: &str = "hibi_d_";

pub(crate) async fn grant_account<'c>(
    database: impl sqlx::PgExecutor<'c>,
    credential: &str,
) -> Result<Option<Uuid>, sqlx::Error> {
    let Some(value) = credential.strip_prefix(GRANT_PREFIX) else {
        return Ok(None);
    };
    if !valid_secret(value) {
        return Ok(None);
    }
    sqlx::query_scalar(
        "SELECT g.account_id FROM hibi_deletion_web_grants g JOIN accounts a ON a.id = g.account_id
         WHERE g.grant_digest = $1 AND g.expires_at > clock_timestamp() AND a.retired_at IS NULL",
    )
    .bind(secret_digest(credential).as_ref())
    .fetch_optional(database)
    .await
}

fn valid_secret(value: &str) -> bool {
    value.len() == 43
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

fn cookie<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    let mut found = None;
    for header in headers.get_all(header::COOKIE) {
        for entry in header.to_str().ok()?.split(';') {
            if let Some((key, value)) = entry.trim().split_once('=')
                && key == name
                && found.replace(value).is_some()
            {
                return None;
            }
        }
    }
    found
}

pub(crate) fn grant(headers: &HeaderMap) -> Option<&str> {
    portal_origin(headers)
        .then(|| cookie(headers, GRANT_COOKIE))
        .flatten()
}

fn set_cookie(response: &mut Response, name: &str, value: &str, max_age: i32, same_site: &str) {
    response.headers_mut().append(
        header::SET_COOKIE,
        format!(
            "{name}={value}; Path=/; Max-Age={max_age}; Secure; HttpOnly; SameSite={same_site}"
        )
        .parse()
        .expect("internal cookie values are ASCII"),
    );
}

pub(crate) fn clear_grant(response: &mut Response) {
    set_cookie(response, GRANT_COOKIE, "", 0, "Strict");
}

fn redirect(location: &str) -> Response {
    (StatusCode::SEE_OTHER, [(header::LOCATION, location)]).into_response()
}

async fn login(State(web): State<Web>, method: axum::http::Method) -> Result<Response, Error> {
    if method != axum::http::Method::GET {
        return Ok(StatusCode::METHOD_NOT_ALLOWED.into_response());
    }
    web.logins.admit()?;
    let state = secret("")?;
    let nonce = secret("")?;
    let browser = secret("")?;
    let verifier = secret("")?;
    let challenge = URL_SAFE_NO_PAD.encode(secret_digest(&verifier));
    sqlx::query(
        "WITH expired AS (DELETE FROM hibi_deletion_web_logins WHERE state_digest IN (
             SELECT state_digest FROM hibi_deletion_web_logins
             WHERE expires_at <= clock_timestamp() ORDER BY expires_at
             LIMIT 128 FOR UPDATE SKIP LOCKED
         )) INSERT INTO hibi_deletion_web_logins (state_digest, browser_digest, pkce_verifier, nonce_digest, expires_at)
            VALUES ($1, $2, $3, $4, clock_timestamp() + $5 * interval '1 second')",
    )
    .bind(secret_digest(&state).as_ref())
    .bind(secret_digest(&browser).as_ref())
    .bind(verifier)
    .bind(secret_digest(&nonce).as_ref())
    .bind(LOGIN_SECONDS)
    .execute(&web.pool)
    .await?;
    let mut destination = url::Url::parse(AUTHORIZATION_URL).expect("fixed Google URL");
    destination.query_pairs_mut().extend_pairs([
        ("client_id", web.audience.client_id()),
        ("redirect_uri", REDIRECT_URI),
        ("response_type", "code"),
        ("scope", "openid"),
        ("prompt", "select_account"),
        ("state", &state),
        ("nonce", &nonce),
        ("code_challenge", &challenge),
        ("code_challenge_method", "S256"),
    ]);
    let mut response = redirect(destination.as_str());
    set_cookie(&mut response, FLOW_COOKIE, &browser, LOGIN_SECONDS, "Lax");
    clear_grant(&mut response);
    Ok(response)
}

#[derive(Deserialize)]
struct AuthorizationResponse {
    state: String,
    code: Option<String>,
    error: Option<String>,
}

async fn callback(
    State(web): State<Web>,
    method: axum::http::Method,
    headers: HeaderMap,
    query: Result<Query<AuthorizationResponse>, QueryRejection>,
) -> Response {
    if method != axum::http::Method::GET {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }
    let result = match query {
        Ok(Query(query)) => finish(&web, &headers, query).await,
        Err(_) => Err(Error::Denied),
    };
    match result {
        Ok(value) => {
            let mut response = redirect(PORTAL);
            set_cookie(&mut response, FLOW_COOKIE, "", 0, "Lax");
            set_cookie(&mut response, GRANT_COOKIE, &value, GRANT_SECONDS, "Strict");
            response
        }
        Err(Error::Denied) => redirect(PORTAL_FAILED),
        Err(error) => error.into_response(),
    }
}

async fn finish(
    web: &Web,
    headers: &HeaderMap,
    query: AuthorizationResponse,
) -> Result<String, Error> {
    web.callbacks.admit()?;
    let browser = cookie(headers, FLOW_COOKIE)
        .filter(|s| valid_secret(s))
        .ok_or(Error::Denied)?;
    if !valid_secret(&query.state) {
        return Err(Error::Denied);
    }
    let (verifier, nonce_digest): (String, Vec<u8>) = sqlx::query_as(
        "DELETE FROM hibi_deletion_web_logins WHERE state_digest = $1 AND browser_digest = $2
         AND expires_at > clock_timestamp() RETURNING pkce_verifier, nonce_digest",
    )
    .bind(secret_digest(&query.state).as_ref())
    .bind(secret_digest(browser).as_ref())
    .fetch_optional(&web.pool)
    .await?
    .ok_or(Error::Denied)?;
    let code = query
        .code
        .filter(|s| !s.is_empty() && s.len() <= 4096 && s.bytes().all(|b| b.is_ascii_graphic()))
        .filter(|_| query.error.is_none())
        .ok_or(Error::Denied)?;
    let exchange = web.exchange.clone();
    let assertion = tokio::task::spawn_blocking(move || exchange(&code, &verifier))
        .await
        .map_err(|_| Error::Unavailable)??;
    let assertion = web
        .google
        .verify_deletion_web(&assertion, &web.audience)
        .ok_or(Error::Denied)?;
    if secret_digest(&assertion.nonce).as_ref() != nonce_digest {
        return Err(Error::Denied);
    }
    let mut tx = web.pool.begin().await?;
    let account_id: Option<Uuid> = sqlx::query_scalar(
        "SELECT a.id FROM accounts a JOIN login_identities i ON i.account_id = a.id
         WHERE i.issuer = $1 AND i.subject = $2 AND a.retired_at IS NULL FOR SHARE OF a",
    )
    .bind(GOOGLE_ISSUER)
    .bind(&assertion.subject)
    .fetch_optional(&mut *tx)
    .await?;
    let Some(account_id) = account_id else {
        tx.commit().await?;
        return Err(Error::Denied);
    };
    let deletion_token = secret(GRANT_PREFIX)?;
    sqlx::query(
        "WITH expired AS (DELETE FROM hibi_deletion_web_grants WHERE grant_digest IN (
             SELECT grant_digest FROM hibi_deletion_web_grants
             WHERE expires_at <= clock_timestamp() ORDER BY expires_at
             LIMIT 128 FOR UPDATE SKIP LOCKED
         )) INSERT INTO hibi_deletion_web_grants (grant_digest, account_id, expires_at)
            VALUES ($1, $2, clock_timestamp() + $3 * interval '1 second')",
    )
    .bind(secret_digest(&deletion_token).as_ref())
    .bind(account_id)
    .bind(GRANT_SECONDS)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    Ok(deletion_token)
}

async fn session(State(web): State<Web>, headers: HeaderMap) -> Response {
    let allowed = portal_origin(&headers);
    let result = async {
        let value = grant(&headers).ok_or(Error::Denied)?;
        grant_account(&web.pool, value)
            .await?
            .ok_or(Error::Denied)?;
        Ok::<_, Error>(StatusCode::NO_CONTENT)
    }
    .await;
    let mut response = result.into_response();
    cors(response.headers_mut(), allowed);
    response
}
