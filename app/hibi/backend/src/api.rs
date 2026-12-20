use crate::{LoginIdentityProvider, VerifiedLogin, session_store};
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

pub(super) mod deletion;
mod invitations;
mod shopping;
mod spaces;

#[derive(Clone)]
struct Api {
    legacy: Option<Arc<dyn LoginIdentityProvider>>,
    pool: PgPool,
    deletion: Option<Arc<dyn deletion::Journal>>,
}

pub(super) fn router(identity: Arc<dyn LoginIdentityProvider>, pool: PgPool) -> Router {
    resource_router(Some(identity), pool, None)
}

#[cfg(test)]
pub(crate) fn session_router(pool: PgPool) -> Router {
    resource_router(None, pool, None)
}

pub(super) fn google_router(
    pool: PgPool,
    journal: Option<Arc<crate::deletion_journal::Store>>,
) -> Router {
    resource_router(
        None,
        pool,
        journal.map(|journal| -> Arc<dyn deletion::Journal> { journal }),
    )
}

fn resource_router(
    legacy: Option<Arc<dyn LoginIdentityProvider>>,
    pool: PgPool,
    deletion: Option<Arc<dyn deletion::Journal>>,
) -> Router {
    let mut resources = Router::new();
    if legacy.is_none() {
        resources = resources.route(crate::PATH, axum::routing::get(session_time));
    }
    let mut account = post(bootstrap);
    if deletion.is_some() {
        account = account
            .delete(deletion::delete)
            .options(deletion::preflight);
    }
    resources
        .route("/api/v1/account", account)
        .merge(spaces::routes())
        .merge(invitations::routes())
        .merge(shopping::routes())
        .layer(DefaultBodyLimit::max(4096))
        .layer(middleware::map_response(no_store))
        .with_state(Api {
            legacy,
            pool,
            deletion,
        })
}

pub(crate) async fn no_store(mut response: Response) -> Response {
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response
}

#[derive(Debug)]
pub(super) enum ApiError {
    Unauthorized,
    Database,
    SpaceNotFound,
    InvalidSpaceName,
    SpaceNameConflict,
    InvitationUnavailable,
    AlreadyMember,
    CodeUnavailable,
    ShoppingNotFound,
    InvalidShoppingInput,
    InvalidDeletionRequest,
    DeletionUnavailable,
    InsufficientTimeScope,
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
                    Self::ShoppingNotFound => (StatusCode::NOT_FOUND, "shopping_not_found"),
                    Self::InvalidShoppingInput => {
                        (StatusCode::BAD_REQUEST, "invalid_shopping_input")
                    }
                    Self::InvalidDeletionRequest => {
                        (StatusCode::BAD_REQUEST, "invalid_account_deletion_request")
                    }
                    Self::DeletionUnavailable => (
                        StatusCode::SERVICE_UNAVAILABLE,
                        "account_deletion_unavailable",
                    ),
                    Self::InsufficientTimeScope => (StatusCode::FORBIDDEN, "insufficient_scope"),
                    Self::Unauthorized => unreachable!(),
                };
                (status, Json(json!({"error": code}))).into_response()
            }
        }
    }
}

impl Api {
    async fn account(&self, headers: &HeaderMap) -> Result<Uuid, ApiError> {
        if let Some(legacy) = &self.legacy {
            let login = legacy.verify(headers).ok_or(ApiError::Unauthorized)?;
            return Ok(resolve_account(&self.pool, &login).await?);
        }
        let access = session_access(&self.pool, headers).await?;
        Ok(access.account_id)
    }
}

async fn session_access(
    pool: &PgPool,
    headers: &HeaderMap,
) -> Result<session_store::SessionAccess, ApiError> {
    let token = crate::bearer(headers).ok_or(ApiError::Unauthorized)?;
    session_store::authorize(pool, token)
        .await
        .map_err(|_| ApiError::Database)?
        .ok_or(ApiError::Unauthorized)
}

async fn session_time(State(api): State<Api>, headers: HeaderMap) -> Response {
    let mut response = match session_access(&api.pool, &headers).await {
        Ok(access) if access.time_read => crate::timestamp().into_response(),
        Ok(_) => ApiError::InsufficientTimeScope.into_response(),
        Err(err) => err.into_response(),
    };
    crate::deprecate_time(&mut response);
    response
}

async fn bootstrap(State(api): State<Api>, headers: HeaderMap) -> Result<Json<Value>, ApiError> {
    let account_id = api.account(&headers).await?;
    Ok(Json(json!({"account_id": account_id.to_string()})))
}

pub(super) async fn lookup_account(
    pool: &PgPool,
    login: &VerifiedLogin,
) -> Result<Option<Uuid>, sqlx::Error> {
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

    mod google_sessions_contract;
    mod shopping_contract;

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
        let pool = database::open(
            options
                .options([("search_path", schema)])
                .application_name(schema),
        )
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
        call_with_json(
            router,
            method,
            path,
            bearer,
            body.map(|body| body.to_string()),
        )
        .await
    }

    async fn call_with_json(
        router: &Router,
        method: &str,
        path: &str,
        bearer: Option<&str>,
        body: Option<String>,
    ) -> (StatusCode, Value) {
        let response = raw_call(router, method, path, bearer, body).await;
        let status = response.status();
        let body = to_bytes(response.into_body(), 32768).await.unwrap();
        let payload = if body.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&body).unwrap()
        };
        (status, payload)
    }

    async fn raw_call(
        router: &Router,
        method: &str,
        path: &str,
        bearer: Option<&str>,
        body: Option<String>,
    ) -> Response {
        let mut request = Request::builder().method(method).uri(path);
        if let Some(bearer) = bearer {
            request = request.header(header::AUTHORIZATION, format!("Bearer {bearer}"));
        }
        let request_body = if let Some(body) = body {
            request = request.header(header::CONTENT_TYPE, "application/json");
            Body::from(body)
        } else {
            Body::empty()
        };
        let response = router
            .clone()
            .oneshot(request.body(request_body).unwrap())
            .await
            .unwrap();
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
        response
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

    fn shopping_path(space: &Value) -> String {
        format!("{SPACES}/{}/shopping/carts", space["id"].as_str().unwrap())
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_shopping_membership_scope_and_cascade() {
        let pool = fixture_pool("hibi_shopping_scope", "CREATE SCHEMA hibi_shopping_scope").await;
        let (router, signing) = fixture_router(pool.clone());
        let alice = bearer(&signing, "alice", "fixture");
        let bob = bearer(&signing, "bob", "fixture");
        let outsider = bearer(&signing, "unrelated", "fixture");
        let (status, space) = create_space(&router, &alice, "Casa").await;
        assert_eq!(status, StatusCode::CREATED);
        let (status, other_space) = create_space(&router, &alice, "Office").await;
        assert_eq!(status, StatusCode::CREATED);
        let space_id = space["id"].as_str().unwrap();
        let carts = shopping_path(&space);
        let other_carts = shopping_path(&other_space);
        let not_found = (
            StatusCode::NOT_FOUND,
            json!({"error": "shopping_not_found"}),
        );
        assert_eq!(
            call(&router, "GET", &carts, None, None).await.0,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            call(&router, "GET", &carts, Some(&bob), None).await,
            not_found
        );
        assert_eq!(
            call(&router, "GET", &carts, Some(&alice), None).await,
            (StatusCode::OK, json!({"carts": []}))
        );
        let (_, code) =
            issue_invite(&router, &format!("{SPACES}/{space_id}/invitations"), &alice).await;
        assert_eq!(
            accept_invite(&router, Some(&bob), &code).await.0,
            StatusCode::OK
        );

        let (status, mut cart) = call(
            &router,
            "POST",
            &carts,
            Some(&alice),
            Some(json!({"name": " Market　"})),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        let cart_id = Uuid::parse_str(cart["id"].as_str().unwrap()).unwrap();
        assert_eq!(
            cart,
            json!({"id": cart_id.to_string(), "name": "Market", "items": []})
        );
        let (status, second_cart) = call(
            &router,
            "POST",
            &carts,
            Some(&bob),
            Some(json!({"name": "Market"})),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        assert_eq!(second_cart["name"], cart["name"]);
        assert_ne!(second_cart["id"], cart["id"]);
        let cart_path = format!("{carts}/{cart_id}");
        let items = format!("{cart_path}/items");
        let (status, item) = call(
            &router,
            "POST",
            &items,
            Some(&alice),
            Some(json!({
                "name": " Apples ", "quantity": " 2 kg　", "note": " Green "
            })),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        let item_id = Uuid::parse_str(item["id"].as_str().unwrap()).unwrap();
        assert_eq!(
            item,
            json!({"id": item_id.to_string(), "name": "Apples", "quantity": "2 kg", "note": "Green"})
        );
        let (status, second_item) = call(
            &router,
            "POST",
            &items,
            Some(&alice),
            Some(json!({"name": "Apples"})),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        let second_id = second_item["id"].as_str().unwrap();
        assert_ne!(second_id, item_id.to_string());
        assert_eq!(
            second_item,
            json!({"id": second_id, "name": "Apples", "quantity": null, "note": null})
        );
        let item_path = format!("{items}/{item_id}");

        // A fresh router reads the same data from PostgreSQL in creation order.
        let (reader, reader_signing) = fixture_router(pool.clone());
        let reader_bob = bearer(&reader_signing, "bob", "reader");
        cart["items"] = json!([item, second_item]);
        assert_eq!(
            call(&reader, "GET", &carts, Some(&reader_bob), None).await,
            (StatusCode::OK, json!({"carts": [&cart, &second_cart]}))
        );
        assert_eq!(
            call(&router, "GET", &other_carts, Some(&alice), None).await,
            (StatusCode::OK, json!({"carts": []}))
        );

        let wrong_cart = format!("{other_carts}/{cart_id}");
        let missing_cart = format!("{carts}/{}", Uuid::nil());
        let wrong_item = format!(
            "{carts}/{}/items/{item_id}",
            second_cart["id"].as_str().unwrap()
        );
        for (method, path, body) in [
            (
                "GET",
                format!("{SPACES}/{}/shopping/carts", Uuid::nil()),
                None,
            ),
            ("DELETE", wrong_cart.clone(), None),
            (
                "POST",
                format!("{wrong_cart}/items"),
                Some(json!({"name": "Other"})),
            ),
            ("DELETE", format!("{wrong_cart}/items/{item_id}"), None),
            ("DELETE", wrong_item, None),
            ("DELETE", missing_cart, None),
            ("DELETE", format!("{items}/invalid-id"), None),
        ] {
            assert_eq!(
                call(&router, method, &path, Some(&alice), body).await,
                not_found,
                "{method} {path}"
            );
        }

        assert_eq!(
            call(&router, "DELETE", &item_path, Some(&bob), None).await,
            (StatusCode::NO_CONTENT, Value::Null)
        );
        assert_eq!(
            call(&router, "DELETE", &item_path, Some(&bob), None).await,
            not_found
        );
        assert_eq!(
            call(
                &router,
                "POST",
                &format!("{SPACES}/{space_id}/leave"),
                Some(&bob),
                None
            )
            .await
            .0,
            StatusCode::NO_CONTENT
        );
        let remaining_item = format!("{items}/{second_id}");
        for actor in [&bob, &outsider] {
            for (method, path, body) in [
                ("GET", &carts, None),
                ("POST", &carts, Some(json!({"name": "Denied"}))),
                ("DELETE", &cart_path, None),
                ("POST", &items, Some(json!({"name": "Denied"}))),
                ("DELETE", &remaining_item, None),
            ] {
                assert_eq!(
                    call(&router, method, path, Some(actor), body).await,
                    not_found,
                    "{method} {path}"
                );
            }
        }
        cart["items"] = json!([second_item]);
        assert_eq!(
            call(&router, "GET", &carts, Some(&alice), None).await,
            (StatusCode::OK, json!({"carts": [cart, &second_cart]}))
        );
        assert_eq!(
            call(&router, "DELETE", &cart_path, Some(&alice), None).await,
            (StatusCode::NO_CONTENT, Value::Null)
        );
        assert_eq!(
            call(&router, "GET", &carts, Some(&alice), None).await,
            (StatusCode::OK, json!({"carts": [second_cart]}))
        );
        let remaining: i64 =
            sqlx::query_scalar("SELECT count(*) FROM shopping_items WHERE cart_id = $1")
                .bind(cart_id)
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(remaining, 0, "cart deletion must cascade in the database");
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_shopping_input_validation() {
        let pool = fixture_pool("hibi_shopping_input", "CREATE SCHEMA hibi_shopping_input").await;
        let (router, signing) = fixture_router(pool);
        let alice = bearer(&signing, "alice", "fixture");
        let (_, space) = create_space(&router, &alice, "Casa").await;
        let carts = shopping_path(&space);
        let invalid = (
            StatusCode::BAD_REQUEST,
            json!({"error": "invalid_shopping_input"}),
        );
        for body in [
            None,
            Some(json!({})),
            Some(json!({"name": "　 "})),
            Some(json!({"name": "Market\n"})),
            Some(json!({"name": "🥕".repeat(121)})),
        ] {
            assert_eq!(
                call(&router, "POST", &carts, Some(&alice), body).await,
                invalid
            );
        }
        let (status, cart) = call(
            &router,
            "POST",
            &carts,
            Some(&alice),
            Some(json!({"name": "Market"})),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        let items = format!("{carts}/{}/items", cart["id"].as_str().unwrap());
        for body in [
            json!({"name": " "}),
            json!({"name": "🥕".repeat(121)}),
            json!({"name": "Carrots", "quantity": 2}),
            json!({"name": "Carrots", "quantity": "量".repeat(61)}),
            json!({"name": "Carrots", "quantity": "\u{0085}2"}),
            json!({"name": "Carrots", "note": "🥕".repeat(281)}),
            json!({"name": "Carrots", "note": "first\u{007f}second"}),
        ] {
            assert_eq!(
                call(&router, "POST", &items, Some(&alice), Some(body)).await,
                invalid
            );
        }
        assert_eq!(
            call_with_json(&router, "POST", &items, Some(&alice), Some("{".into())).await,
            invalid
        );
        // This valid request exceeds the general API body limit only because of JSON escaping.
        let escaped_carrot = r"\ud83e\udd55";
        let body = format!(
            r#"{{"name":"　{} ","quantity":" {} ","note":" {}　"}}"#,
            escaped_carrot.repeat(120),
            escaped_carrot.repeat(60),
            escaped_carrot.repeat(280)
        );
        let (status, item) =
            call_with_json(&router, "POST", &items, Some(&alice), Some(body)).await;
        assert_eq!(status, StatusCode::CREATED);
        assert_eq!(item["name"], "🥕".repeat(120));
        assert_eq!(item["quantity"], "🥕".repeat(60));
        assert_eq!(item["note"], "🥕".repeat(280));
        let (status, empty) = call(
            &router,
            "POST",
            &items,
            Some(&alice),
            Some(json!({
                "name": "Milk", "quantity": "　 ", "note": null
            })),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        assert!(empty["quantity"].is_null());
        assert!(empty["note"].is_null());
        assert_eq!(
            call(&router, "GET", &carts, Some(&alice), None).await,
            (
                StatusCode::OK,
                json!({"carts": [{"id": cart["id"], "name": "Market", "items": [item, empty]}]})
            )
        );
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
