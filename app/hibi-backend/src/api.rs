use crate::{LoginIdentityProvider, VerifiedLogin};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, State},
    http::{HeaderMap, StatusCode, header},
    middleware,
    response::{IntoResponse, Response},
    routing::post,
};
use serde_json::{Value, json};
use sqlx::{PgPool, types::Uuid};
use std::sync::Arc;

mod invitations;
mod spaces;

#[derive(Clone)]
struct Api {
    identity: Arc<dyn LoginIdentityProvider>,
    pool: PgPool,
}

pub(super) fn router(identity: Arc<dyn LoginIdentityProvider>, pool: PgPool) -> Router {
    Router::new()
        .route("/api/v1/account", post(bootstrap))
        .merge(spaces::routes())
        .merge(invitations::routes())
        .layer(DefaultBodyLimit::max(4096))
        .layer(middleware::map_response(no_store))
        .with_state(Api { identity, pool })
}

async fn no_store(mut response: Response) -> Response {
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

#[derive(Debug)]
enum ApiError {
    Unauthorized,
    Database,
    SpaceNotFound,
    InvalidSpaceName,
    SpaceNameConflict,
    InvitationUnavailable,
    AlreadyMember,
    CodeUnavailable,
}

impl From<sqlx::Error> for ApiError {
    fn from(_: sqlx::Error) -> Self {
        Self::Database
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        match self {
            Self::Unauthorized => (
                StatusCode::UNAUTHORIZED,
                [(header::WWW_AUTHENTICATE, "Bearer")],
                Json(json!({"error": "unauthorized"})),
            )
                .into_response(),
            error => {
                let (status, code) = match error {
                    Self::Database => (StatusCode::SERVICE_UNAVAILABLE, "database_unavailable"),
                    Self::SpaceNotFound => (StatusCode::NOT_FOUND, "space_not_found"),
                    Self::InvalidSpaceName => (StatusCode::BAD_REQUEST, "invalid_space_name"),
                    Self::SpaceNameConflict => (StatusCode::CONFLICT, "space_name_conflict"),
                    Self::InvitationUnavailable => {
                        (StatusCode::NOT_FOUND, "invitation_unavailable")
                    }
                    Self::AlreadyMember => (StatusCode::CONFLICT, "already_member"),
                    Self::CodeUnavailable => (
                        StatusCode::SERVICE_UNAVAILABLE,
                        "invitation_code_unavailable",
                    ),
                    Self::Unauthorized => unreachable!(),
                };
                (status, Json(json!({"error": code}))).into_response()
            }
        }
    }
}

impl Api {
    async fn account(&self, headers: &HeaderMap) -> Result<Uuid, ApiError> {
        let login = self
            .identity
            .verify(headers)
            .ok_or(ApiError::Unauthorized)?;
        Ok(resolve_account(&self.pool, &login).await?)
    }
}

async fn bootstrap(State(api): State<Api>, headers: HeaderMap) -> Result<Json<Value>, ApiError> {
    let account_id = api.account(&headers).await?;
    Ok(Json(json!({"account_id": account_id.to_string()})))
}

async fn lookup_account(pool: &PgPool, login: &VerifiedLogin) -> Result<Option<Uuid>, sqlx::Error> {
    sqlx::query_scalar("SELECT account_id FROM login_identities WHERE issuer = $1 AND subject = $2")
        .bind(&login.issuer)
        .bind(&login.subject)
        .fetch_optional(pool)
        .await
}

async fn resolve_account(pool: &PgPool, login: &VerifiedLogin) -> Result<Uuid, sqlx::Error> {
    if let Some(id) = lookup_account(pool, login).await? {
        return Ok(id);
    }
    let mut tx = pool.begin().await?;
    let provisional: Uuid = sqlx::query_scalar("INSERT INTO accounts DEFAULT VALUES RETURNING id")
        .fetch_one(&mut *tx)
        .await?;
    let inserted = sqlx::query("INSERT INTO login_identities (issuer, subject, account_id) VALUES ($1, $2, $3) ON CONFLICT (issuer, subject) DO NOTHING")
        .bind(&login.issuer).bind(&login.subject).bind(provisional).execute(&mut *tx).await?;
    if inserted.rows_affected() == 1 {
        tx.commit().await?;
        return Ok(provisional);
    }
    // The unique index waited for the winner; discard the unused account before reading again.
    tx.rollback().await?;
    lookup_account(pool, login)
        .await?
        .ok_or(sqlx::Error::RowNotFound)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{AUDIENCE, CLIENT, CalciferOidc, database, tests::key};
    use axum::{
        body::{Body, to_bytes},
        http::Request,
    };
    use jsonwebtoken::{
        Algorithm, EncodingKey, Header, encode,
        jwk::{Jwk, JwkSet},
    };
    use sqlx::postgres::PgConnectOptions;
    use tower::ServiceExt;

    const ISSUER: &str = "https://issuer.example.test";

    fn fixture_router(pool: PgPool) -> (Router, EncodingKey) {
        let signing = key();
        let mut jwk = Jwk::from_encoding_key(&signing, Algorithm::RS256).unwrap();
        jwk.common.key_id = Some("fixture".into());
        let identity = Arc::new(CalciferOidc::new(ISSUER, JwkSet { keys: vec![jwk] }).unwrap());
        (router(identity, pool), signing)
    }

    async fn fixture_pool(schema: &str, create_schema: &'static str) -> PgPool {
        let config =
            std::env::var("HIBI_TEST_DATABASE_URL").expect("configure disposable PostgreSQL");
        let options: PgConnectOptions = config.parse().expect("valid fixture configuration");
        let admin = database::open(options.clone()).await.unwrap();
        sqlx::raw_sql(create_schema).execute(&admin).await.unwrap();
        let pool = database::open(options.options([("search_path", schema)]))
            .await
            .unwrap();
        database::migrate(&pool).await.unwrap();
        pool
    }

    fn bearer(signing: &EncodingKey, subject: &str, instance: &str) -> String {
        let mut header = Header::new(Algorithm::RS256);
        header.kid = Some("fixture".into());
        header.typ = Some("at+jwt".into());
        let now = jsonwebtoken::get_current_timestamp();
        encode(
            &header,
            &json!({"iss": ISSUER, "aud": [AUDIENCE], "sub": subject,
            "client_id": CLIENT, "iat": now, "nbf": now, "exp": now + 60,
            "jti": instance, "email": "shared@example.test",
            "roles": if subject == "unrelated" { json!(["admin"]) } else { json!([]) }}),
            signing,
        )
        .unwrap()
    }

    async fn call(
        router: &Router,
        method: &str,
        path: &str,
        bearer: Option<&str>,
        body: Option<Value>,
    ) -> (StatusCode, Value) {
        let mut request = Request::builder().method(method).uri(path);
        if let Some(bearer) = bearer {
            request = request.header(header::AUTHORIZATION, format!("Bearer {bearer}"));
        }
        let request_body = if let Some(body) = body {
            request = request.header(header::CONTENT_TYPE, "application/json");
            Body::from(body.to_string())
        } else {
            Body::empty()
        };
        let response = router
            .clone()
            .oneshot(request.body(request_body).unwrap())
            .await
            .unwrap();
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        let status = response.status();
        let body = to_bytes(response.into_body(), 32768).await.unwrap();
        let payload = if body.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&body).unwrap()
        };
        (status, payload)
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_account_bootstrap() {
        let pool = fixture_pool("hibi_account_test", "CREATE SCHEMA hibi_account_test").await;
        let (router, signing) = fixture_router(pool.clone());
        let path = "/api/v1/account";
        let (denied, _) = call(&router, "POST", path, Some("invalid"), None).await;
        assert_eq!(denied, StatusCode::UNAUTHORIZED);
        let empty: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts")
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(empty, 0);

        let first = bearer(&signing, "first", "original");
        let a = call(&router, "POST", path, Some(&first), None);
        let b = call(&router, "POST", path, Some(&first), None);
        let (a, b) = tokio::join!(a, b);
        assert_eq!(a.0, StatusCode::OK);
        assert_eq!(a, b);
        let renewed = bearer(&signing, "first", "renewed");
        assert_eq!(call(&router, "POST", path, Some(&renewed), None).await, a);
        let second = bearer(&signing, "second", "original");
        let (status, other) = call(&router, "POST", path, Some(&second), None).await;
        assert_eq!(status, StatusCode::OK);
        assert_ne!(a.1["account_id"], other["account_id"]);
        let counts: (i64, i64) = sqlx::query_as(
            "SELECT (SELECT count(*) FROM accounts), (SELECT count(*) FROM login_identities)",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(counts, (2, 2));
    }

    const SPACES: &str = "/api/v1/spaces";

    async fn create_space(router: &Router, bearer: &str, name: &str) -> (StatusCode, Value) {
        call(
            router,
            "POST",
            SPACES,
            Some(bearer),
            Some(json!({"name": name})),
        )
        .await
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_space_creation_scope_and_history() {
        let pool = fixture_pool("hibi_spaces_test", "CREATE SCHEMA hibi_spaces_test").await;
        let (router, signing) = fixture_router(pool.clone());
        let a = bearer(&signing, "alice", "fixture");
        let b = bearer(&signing, "bob", "fixture");
        let c = bearer(&signing, "carol", "fixture");
        let (first, duplicate) = tokio::join!(
            create_space(&router, &a, " Casa "),
            create_space(&router, &a, "casa")
        );
        let (created, conflict) = if first.0 == StatusCode::CREATED {
            (first, duplicate)
        } else {
            (duplicate, first)
        };
        assert_eq!(created.0, StatusCode::CREATED);
        assert_eq!(
            conflict,
            (
                StatusCode::CONFLICT,
                json!({"error": "space_name_conflict"})
            )
        );
        let id = created.1["id"].as_str().unwrap();
        let detail = format!("{SPACES}/{id}");
        let leave = format!("{detail}/leave");
        assert_eq!(
            call(&router, "GET", &detail, Some(&a), None).await,
            (StatusCode::OK, created.1.clone())
        );
        assert_eq!(
            call(&router, "GET", &detail, Some(&b), None).await.0,
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            call(&router, "GET", SPACES, Some(&b), None).await.1,
            json!({"spaces": []})
        );
        let second = create_space(&router, &b, "Casa").await;
        assert_eq!(second.0, StatusCode::CREATED);
        assert_ne!(second.1["id"], id);

        // Seed membership as a fixture until the invitation route is added.
        let c_id = call(&router, "POST", "/api/v1/account", Some(&c), None)
            .await
            .1;
        let c_id = Uuid::parse_str(c_id["account_id"].as_str().unwrap()).unwrap();
        let id = Uuid::parse_str(id).unwrap();
        sqlx::query("INSERT INTO space_memberships (space_id, account_id) VALUES ($1, $2)")
            .bind(id)
            .bind(c_id)
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(
            create_space(&router, &c, " CaSa ").await.0,
            StatusCode::CONFLICT
        );
        let (left_a, left_c) = tokio::join!(
            call(&router, "POST", &leave, Some(&a), None),
            call(&router, "POST", &leave, Some(&c), None)
        );
        assert_eq!(left_a.0, StatusCode::NO_CONTENT);
        assert_eq!(left_c.0, StatusCode::NO_CONTENT);
        assert_eq!(
            call(&router, "GET", &detail, Some(&a), None).await.0,
            StatusCode::NOT_FOUND
        );
        let periods: i64 = sqlx::query_scalar(
            "SELECT count(*) FROM space_memberships WHERE space_id = $1 AND left_at >= joined_at",
        )
        .bind(id)
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(periods, 2);
        let recreated = create_space(&router, &a, "Casa").await;
        assert_eq!(recreated.0, StatusCode::CREATED);
        assert_ne!(recreated.1["id"], created.1["id"]);
    }

    async fn issue_invite(router: &Router, path: &str, actor: &str) -> (String, String) {
        let (status, response) = call(router, "POST", path, Some(actor), None).await;
        assert_eq!(status, StatusCode::CREATED);
        (
            response["id"].as_str().expect("invitation ID").to_owned(),
            response["code"]
                .as_str()
                .expect("invitation code")
                .to_owned(),
        )
    }

    async fn accept_invite(
        router: &Router,
        actor: Option<&str>,
        code: &str,
    ) -> (StatusCode, Value) {
        call(
            router,
            "POST",
            "/api/v1/invitations/accept",
            actor,
            Some(json!({"code": code})),
        )
        .await
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_invitation_membership_flow() {
        let pool = fixture_pool("hibi_invite_test", "CREATE SCHEMA hibi_invite_test").await;
        let (router, signing) = fixture_router(pool.clone());
        let a = bearer(&signing, "alice", "fixture");
        let b = bearer(&signing, "bob", "fixture");
        let unrelated = bearer(&signing, "unrelated", "fixture");
        let (status, space) = create_space(&router, &a, "Casa").await;
        assert_eq!(status, StatusCode::CREATED);
        assert_eq!(
            create_space(&router, &b, "Casa").await.0,
            StatusCode::CREATED
        );
        let id = space["id"].as_str().unwrap();
        let invitations = format!("{SPACES}/{id}/invitations");
        let leave = format!("{SPACES}/{id}/leave");

        let (invite_id, code) = issue_invite(&router, &invitations, &a).await;
        assert_eq!(code.len(), 48);
        let metadata_only = call(&router, "GET", &invitations, Some(&a), None).await.1;
        assert_eq!(metadata_only["invitations"][0]["id"], invite_id);
        assert!(metadata_only["invitations"][0].get("code").is_none());
        let digest = aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA256, code.as_bytes());
        let matching_digest: bool =
            sqlx::query_scalar("SELECT code_digest = $2 FROM space_invitations WHERE id = $1")
                .bind(Uuid::parse_str(&invite_id).unwrap())
                .bind(digest.as_ref())
                .fetch_one(&pool)
                .await
                .unwrap();
        assert!(matching_digest);
        assert_eq!(
            accept_invite(&router, None, &code).await.0,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            accept_invite(&router, Some(&a), &code).await.0,
            StatusCode::CONFLICT
        );
        assert_eq!(
            accept_invite(
                &router,
                Some(&b),
                &format!(" {} ", code.to_ascii_uppercase())
            )
            .await,
            (StatusCode::OK, space.clone())
        );
        assert_eq!(
            accept_invite(&router, Some(&unrelated), &code).await.0,
            StatusCode::NOT_FOUND
        );
        let bob_spaces = call(&router, "GET", SPACES, Some(&b), None).await.1;
        assert_eq!(bob_spaces["spaces"].as_array().unwrap().len(), 2);
        assert_eq!(
            call(&router, "GET", &invitations, Some(&unrelated), None)
                .await
                .0,
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            call(&router, "POST", &invitations, Some(&unrelated), None)
                .await
                .0,
            StatusCode::NOT_FOUND
        );

        let (from_b, revoked_code) = issue_invite(&router, &invitations, &b).await;
        assert_eq!(
            call(
                &router,
                "DELETE",
                &format!("{invitations}/{from_b}"),
                Some(&a),
                None
            )
            .await
            .0,
            StatusCode::NO_CONTENT
        );
        assert_eq!(
            accept_invite(&router, Some(&unrelated), &revoked_code)
                .await
                .0,
            StatusCode::NOT_FOUND
        );
        let (expired_id, expired_code) = issue_invite(&router, &invitations, &b).await;
        sqlx::query("UPDATE space_invitations SET issued_at = clock_timestamp() - interval '2 hours', expires_at = clock_timestamp() - interval '1 hour' WHERE id = $1")
            .bind(Uuid::parse_str(&expired_id).unwrap()).execute(&pool).await.unwrap();
        assert_eq!(
            accept_invite(&router, Some(&unrelated), &expired_code)
                .await
                .0,
            StatusCode::NOT_FOUND
        );

        for _ in 0..2 {
            assert_eq!(
                call(&router, "POST", &leave, Some(&a), None).await.0,
                StatusCode::NO_CONTENT
            );
            assert_eq!(
                call(&router, "POST", &invitations, Some(&a), None).await.0,
                StatusCode::NOT_FOUND
            );
            let (_, rejoin) = issue_invite(&router, &invitations, &b).await;
            assert_eq!(
                accept_invite(&router, Some(&a), &rejoin).await.0,
                StatusCode::OK
            );
        }
        assert_eq!(
            call(&router, "POST", &leave, Some(&a), None).await.0,
            StatusCode::NO_CONTENT
        );
        let (_, revoked_on_leave) = issue_invite(&router, &invitations, &b).await;
        assert_eq!(
            call(&router, "POST", &leave, Some(&b), None).await.0,
            StatusCode::NO_CONTENT
        );
        assert_eq!(
            accept_invite(&router, Some(&a), &revoked_on_leave).await.0,
            StatusCode::NOT_FOUND
        );
        let count: i64 = sqlx::query_scalar(
            "SELECT count(*) FROM space_memberships WHERE space_id = $1 AND left_at >= joined_at",
        )
        .bind(Uuid::parse_str(id).unwrap())
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(count, 4);
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_invitation_races() {
        let pool = fixture_pool("hibi_invite_race", "CREATE SCHEMA hibi_invite_race").await;
        let (router, signing) = fixture_router(pool);
        let a = bearer(&signing, "alice", "fixture");
        let b = bearer(&signing, "bob", "fixture");
        let c = bearer(&signing, "carol", "fixture");
        for (index, name) in ["Redeem", "Revoke", "Leave"].into_iter().enumerate() {
            let space = create_space(&router, &a, name).await.1;
            let id = space["id"].as_str().unwrap();
            let invitations = format!("{SPACES}/{id}/invitations");
            let (invite, code) = issue_invite(&router, &invitations, &a).await;
            match index {
                0 => {
                    let (one, two) = tokio::join!(
                        accept_invite(&router, Some(&b), &code),
                        accept_invite(&router, Some(&c), &code)
                    );
                    assert!(matches!(
                        (one.0, two.0),
                        (StatusCode::OK, StatusCode::NOT_FOUND)
                            | (StatusCode::NOT_FOUND, StatusCode::OK)
                    ));
                }
                1 => {
                    let revoke = format!("{invitations}/{invite}");
                    let (one, two) = tokio::join!(
                        accept_invite(&router, Some(&b), &code),
                        call(&router, "DELETE", &revoke, Some(&a), None)
                    );
                    assert!(matches!(
                        (one.0, two.0),
                        (StatusCode::OK, StatusCode::NOT_FOUND)
                            | (StatusCode::NOT_FOUND, StatusCode::NO_CONTENT)
                    ));
                }
                _ => {
                    let leave = format!("{SPACES}/{id}/leave");
                    let (one, two) = tokio::join!(
                        accept_invite(&router, Some(&b), &code),
                        call(&router, "POST", &leave, Some(&a), None)
                    );
                    assert_eq!(two.0, StatusCode::NO_CONTENT);
                    let visible =
                        call(&router, "GET", &format!("{SPACES}/{id}"), Some(&b), None).await;
                    assert_eq!(visible.0, one.0);
                    assert_eq!(
                        accept_invite(&router, Some(&c), &code).await.0,
                        StatusCode::NOT_FOUND
                    );
                }
            }
        }
    }
}
