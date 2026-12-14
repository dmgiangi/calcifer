#[cfg(test)]
use crate::LoginIdentityProvider;
use crate::{
    google_auth::{GOOGLE_ISSUER, GoogleVerifier},
    session_store,
};
use aws_lc_rs::{
    digest::{SHA256, digest},
    rand,
};
#[cfg(test)]
use axum::http::HeaderMap;
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, State, rejection::JsonRejection},
    http::{StatusCode, header},
    middleware,
    response::{IntoResponse, Response},
    routing::post,
};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::{Value, json};
use sqlx::{Acquire, PgPool, Postgres, Transaction, types::Uuid};
use std::{fmt::Write, sync::Arc};

const CHALLENGE_SECONDS: i64 = 180;
#[cfg(test)]
const LEGACY_PROOF_SECONDS: u64 = 300;

#[cfg(test)]
pub(crate) struct LinkWindow {
    pub(crate) legacy: Arc<dyn LoginIdentityProvider>,
    pub(crate) expires_at: u64,
}

#[derive(Clone)]
struct GoogleSessions {
    pool: PgPool,
    google: Arc<GoogleVerifier>,
    open_signup: bool,
    #[cfg(test)]
    linking: Option<Arc<LinkWindow>>,
}

fn routes() -> Router<GoogleSessions> {
    Router::new()
        .route("/api/v1/auth/google/challenge", post(challenge))
        .route("/api/v1/auth/google/session", post(sign_in))
        .route("/api/v1/auth/session/refresh", post(refresh))
        .route("/api/v1/auth/session/revoke", post(revoke))
}

fn with_auth(routes: Router<GoogleSessions>, state: GoogleSessions) -> Router {
    routes
        .layer(DefaultBodyLimit::max(12_288))
        .layer(middleware::map_response(crate::api::no_store))
        .with_state(state)
}

#[cfg(any(test, feature = "android-test-fixture"))]
pub(crate) fn router(pool: PgPool, google: Arc<GoogleVerifier>) -> Router {
    router_with_signup(pool, google, false)
}

pub(crate) fn router_with_signup(
    pool: PgPool,
    google: Arc<GoogleVerifier>,
    open_signup: bool,
) -> Router {
    with_auth(
        routes(),
        GoogleSessions {
            pool,
            google,
            open_signup,
            #[cfg(test)]
            linking: None,
        },
    )
}

// Retain the historical linking rehearsal, but never expose it in a built binary.
#[cfg(test)]
pub(crate) fn linking_router(
    pool: PgPool,
    google: Arc<GoogleVerifier>,
    window: LinkWindow,
) -> Router {
    with_auth(
        routes()
            .route("/api/v1/auth/google/link/challenge", post(link_challenge))
            .route("/api/v1/auth/google/link", post(link)),
        GoogleSessions {
            pool,
            google,
            open_signup: false,
            linking: Some(Arc::new(window)),
        },
    )
}

#[derive(Debug)]
enum AuthError {
    Denied,
    Unavailable,
    InvalidRequest(StatusCode),
}

fn parse<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, AuthError> {
    body.map(|Json(value)| value)
        .map_err(|rejection| AuthError::InvalidRequest(rejection.status()))
}

impl From<sqlx::Error> for AuthError {
    fn from(_: sqlx::Error) -> Self {
        Self::Unavailable
    }
}

impl From<session_store::SessionError> for AuthError {
    fn from(_: session_store::SessionError) -> Self {
        Self::Unavailable
    }
}

impl IntoResponse for AuthError {
    fn into_response(self) -> Response {
        let (status, error) = match self {
            Self::Denied => (StatusCode::UNAUTHORIZED, "unauthorized"),
            Self::Unavailable => (
                StatusCode::SERVICE_UNAVAILABLE,
                "authentication_unavailable",
            ),
            Self::InvalidRequest(status) => (status, "invalid_authentication_request"),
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

#[derive(Serialize)]
struct Nonce {
    nonce: String,
    expires_in: i64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SignIn {
    id_token: String,
    #[serde(default, deserialize_with = "activation_code")]
    activation_code: ActivationCode,
}

#[derive(Default)]
enum ActivationCode {
    #[default]
    Absent,
    Invalid,
    Valid(aws_lc_rs::digest::Digest),
}

fn activation_code<'de, D: Deserializer<'de>>(input: D) -> Result<ActivationCode, D::Error> {
    // JSON null and all other non-string values are supplied but invalid.
    let value = Value::deserialize(input)?;
    let code = value.as_str().filter(|code| {
        code.len() == 64
            && code
                .bytes()
                .all(|byte| matches!(byte, b'0'..=b'9' | b'a'..=b'f'))
    });
    Ok(match code {
        Some(code) => ActivationCode::Valid(digest(&SHA256, code.as_bytes())),
        None => ActivationCode::Invalid,
    })
}

#[cfg(test)]
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LinkAssertion {
    id_token: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Refresh {
    refresh_token: String,
}

async fn new_nonce(pool: &PgPool, link_account_id: Option<Uuid>) -> Result<Json<Nonce>, AuthError> {
    let mut random = [0u8; 32];
    rand::fill(&mut random).map_err(|_| AuthError::Unavailable)?;
    let mut nonce = String::with_capacity(64);
    for byte in random {
        write!(nonce, "{byte:02x}").map_err(|_| AuthError::Unavailable)?;
    }
    sqlx::query(
        "WITH expired AS (DELETE FROM hibi_google_challenges WHERE nonce_hash IN (
            SELECT nonce_hash FROM hibi_google_challenges WHERE expires_at <= clock_timestamp()
            ORDER BY expires_at LIMIT 128 FOR UPDATE SKIP LOCKED
        )) INSERT INTO hibi_google_challenges (nonce_hash, expires_at, link_account_id)
           VALUES ($1, clock_timestamp() + $2 * interval '1 second', $3)",
    )
    .bind(digest(&SHA256, nonce.as_bytes()).as_ref())
    .bind(CHALLENGE_SECONDS)
    .bind(link_account_id)
    .execute(pool)
    .await?;
    Ok(Json(Nonce {
        nonce,
        expires_in: CHALLENGE_SECONDS,
    }))
}

async fn challenge(State(auth): State<GoogleSessions>) -> Result<Json<Nonce>, AuthError> {
    new_nonce(&auth.pool, None).await
}

#[cfg(test)]
async fn legacy_account(auth: &GoogleSessions, headers: &HeaderMap) -> Result<Uuid, AuthError> {
    let now = jsonwebtoken::get_current_timestamp();
    let proof = auth
        .linking
        .as_ref()
        .filter(|window| now < window.expires_at)
        .and_then(|window| window.legacy.verify(headers))
        .filter(|proof| proof.issued_at <= now && now - proof.issued_at <= LEGACY_PROOF_SECONDS)
        .ok_or(AuthError::Denied)?;
    crate::api::lookup_account(&auth.pool, &proof)
        .await?
        .ok_or(AuthError::Denied)
}

#[cfg(test)]
async fn link_challenge(
    State(auth): State<GoogleSessions>,
    headers: HeaderMap,
) -> Result<Json<Nonce>, AuthError> {
    let account_id = legacy_account(&auth, &headers).await?;
    let eligible: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM hibi_google_admissions WHERE existing_account_id = $1)",
    )
    .bind(account_id)
    .fetch_one(&auth.pool)
    .await?;
    if !eligible {
        return Err(AuthError::Denied);
    }
    new_nonce(&auth.pool, Some(account_id)).await
}

async fn consume_nonce(
    tx: &mut Transaction<'_, Postgres>,
    nonce: &str,
    link_account_id: Option<Uuid>,
) -> Result<(), AuthError> {
    let used = sqlx::query(
        "DELETE FROM hibi_google_challenges WHERE nonce_hash = $1 AND expires_at > clock_timestamp()
         AND link_account_id IS NOT DISTINCT FROM $2",
    )
    .bind(digest(&SHA256, nonce.as_bytes()).as_ref()).bind(link_account_id)
    .execute(&mut **tx).await?;
    if used.rows_affected() == 1 {
        Ok(())
    } else {
        Err(AuthError::Denied)
    }
}

async fn binding(
    tx: &mut Transaction<'_, Postgres>,
    subject: &str,
) -> Result<Option<Uuid>, sqlx::Error> {
    sqlx::query_scalar("SELECT account_id FROM login_identities WHERE issuer = $1 AND subject = $2")
        .bind(GOOGLE_ISSUER)
        .bind(subject)
        .fetch_optional(&mut **tx)
        .await
}

async fn bind_identity(
    tx: &mut Transaction<'_, Postgres>,
    subject: &str,
    account: Uuid,
) -> Result<(), sqlx::Error> {
    sqlx::query("INSERT INTO login_identities (issuer, subject, account_id) VALUES ($1, $2, $3)")
        .bind(GOOGLE_ISSUER)
        .bind(subject)
        .bind(account)
        .execute(&mut **tx)
        .await?;
    Ok(())
}

// A denied activation rolls back this savepoint but burns the verified nonce,
// as a denied ordinary sign-in does.
async fn activate(
    tx: &mut Transaction<'_, Postgres>,
    subject: &str,
    code: &ActivationCode,
) -> Result<session_store::SessionCredentials, AuthError> {
    let ActivationCode::Valid(code) = code else {
        return Err(AuthError::Denied);
    };
    let code = code.as_ref();
    // Serialize uses of this approval, then check expiry again before consuming it.
    let available = sqlx::query(
        "SELECT 1 FROM hibi_google_activation_codes WHERE code_digest = $1 AND consumed_at IS NULL
         AND issued_at <= clock_timestamp() AND expires_at > clock_timestamp() FOR UPDATE",
    )
    .bind(code)
    .fetch_optional(&mut **tx)
    .await?;
    if available.is_none() {
        return Err(AuthError::Denied);
    }
    let admitted = sqlx::query(
        "INSERT INTO hibi_google_admissions (subject) VALUES ($1) ON CONFLICT (subject) DO NOTHING",
    )
    .bind(subject)
    .execute(&mut **tx)
    .await?;
    if admitted.rows_affected() != 1 {
        return Err(AuthError::Denied);
    }
    let account = sqlx::query_scalar("INSERT INTO accounts DEFAULT VALUES RETURNING id")
        .fetch_one(&mut **tx)
        .await?;
    bind_identity(tx, subject, account).await.map_err(|error| {
        if error
            .as_database_error()
            .is_some_and(|db| db.is_unique_violation())
        {
            AuthError::Denied
        } else {
            AuthError::Unavailable
        }
    })?;
    let consumed = sqlx::query(
        "WITH instant AS (SELECT clock_timestamp() AS now)
         UPDATE hibi_google_activation_codes SET consumed_at = instant.now FROM instant
         WHERE code_digest = $1 AND consumed_at IS NULL
           AND issued_at <= instant.now AND expires_at > instant.now",
    )
    .bind(code)
    .execute(&mut **tx)
    .await?;
    if consumed.rows_affected() != 1 {
        return Err(AuthError::Denied);
    }
    Ok(session_store::issue(tx, account, subject, false).await?)
}

async fn sign_in(
    State(auth): State<GoogleSessions>,
    body: Result<Json<SignIn>, JsonRejection>,
) -> Result<Json<session_store::SessionCredentials>, AuthError> {
    let body = parse(body)?;
    let assertion = auth
        .google
        .verify(&body.id_token)
        .ok_or(AuthError::Denied)?;
    let mut tx = auth.pool.begin().await?;
    consume_nonce(&mut tx, &assertion.nonce, None).await?;
    if !matches!(body.activation_code, ActivationCode::Absent) {
        if auth.open_signup {
            tx.commit().await?;
            return Err(AuthError::Denied);
        }
        let mut provisioning = tx.begin().await?;
        let result = activate(&mut provisioning, &assertion.subject, &body.activation_code).await;
        match result {
            Ok(_) => provisioning.commit().await?,
            Err(AuthError::Denied) => provisioning.rollback().await?,
            Err(error) => return Err(error),
        }
        tx.commit().await?;
        return result.map(Json);
    }
    if auth.open_signup {
        // Never re-admit a previously bound Google identity whose admission was removed.
        // A first-time admission participates in the same transaction as account creation.
        sqlx::query(
            "INSERT INTO hibi_google_admissions (subject)
             SELECT $2 WHERE NOT EXISTS (
                 SELECT 1 FROM login_identities WHERE issuer = $1 AND subject = $2
             ) ON CONFLICT (subject) DO NOTHING",
        )
        .bind(GOOGLE_ISSUER)
        .bind(&assertion.subject)
        .execute(&mut *tx)
        .await?;
    }
    let admission: Option<(Option<Uuid>, bool)> = sqlx::query_as(
        "SELECT existing_account_id, time_read FROM hibi_google_admissions WHERE subject = $1 FOR UPDATE",
    ).bind(&assertion.subject).fetch_optional(&mut *tx).await?;
    let Some((required_account, time_read)) = admission else {
        tx.commit().await?;
        return Err(AuthError::Denied);
    };
    let account = match (
        binding(&mut tx, &assertion.subject).await?,
        required_account,
    ) {
        (Some(account), None) => account,
        (Some(account), Some(required)) if account == required => account,
        (None, None) => {
            let account = sqlx::query_scalar("INSERT INTO accounts DEFAULT VALUES RETURNING id")
                .fetch_one(&mut *tx)
                .await?;
            bind_identity(&mut tx, &assertion.subject, account).await?;
            account
        }
        _ => {
            tx.commit().await?;
            return Err(AuthError::Denied);
        }
    };
    let credentials = session_store::issue(&mut tx, account, &assertion.subject, time_read).await?;
    tx.commit().await?;
    Ok(Json(credentials))
}

#[cfg(test)]
async fn link(
    State(auth): State<GoogleSessions>,
    headers: HeaderMap,
    body: Result<Json<LinkAssertion>, JsonRejection>,
) -> Result<StatusCode, AuthError> {
    let body = parse(body)?;
    let account = legacy_account(&auth, &headers).await?;
    let assertion = auth
        .google
        .verify(&body.id_token)
        .ok_or(AuthError::Denied)?;
    let mut tx = auth.pool.begin().await?;
    consume_nonce(&mut tx, &assertion.nonce, Some(account)).await?;
    let admitted: Option<Uuid> = sqlx::query_scalar(
        "SELECT existing_account_id FROM hibi_google_admissions WHERE subject = $1 FOR UPDATE",
    )
    .bind(&assertion.subject)
    .fetch_optional(&mut *tx)
    .await?
    .flatten();
    if admitted != Some(account) {
        tx.commit().await?;
        return Err(AuthError::Denied);
    }
    let allowed = match binding(&mut tx, &assertion.subject).await? {
        None => {
            bind_identity(&mut tx, &assertion.subject, account).await?;
            true
        }
        Some(bound) => bound == account,
    };
    tx.commit().await?;
    if allowed {
        Ok(StatusCode::NO_CONTENT)
    } else {
        Err(AuthError::Denied)
    }
}

async fn refresh(
    State(auth): State<GoogleSessions>,
    body: Result<Json<Refresh>, JsonRejection>,
) -> Result<Json<session_store::SessionCredentials>, AuthError> {
    let body = parse(body)?;
    let credentials = session_store::renew(&auth.pool, &body.refresh_token)
        .await?
        .ok_or(AuthError::Denied)?;
    Ok(Json(credentials))
}

async fn revoke(
    State(auth): State<GoogleSessions>,
    body: Result<Json<Refresh>, JsonRejection>,
) -> Result<StatusCode, AuthError> {
    let body = parse(body)?;
    session_store::revoke(&auth.pool, &body.refresh_token).await?;
    Ok(StatusCode::NO_CONTENT)
}
