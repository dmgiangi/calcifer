use super::*;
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
        google_sessions::router(pool.clone(), verifier, None).merge(session_router(pool.clone()));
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

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn linking_requires_both_proofs_and_preserves_the_legacy_shopping_account() {
    let pool = fixture_pool("google_link_contract", "CREATE SCHEMA google_link_contract").await;
    let (google, signer) = google_key();
    let (legacy, legacy_signer) = legacy_key();
    let router = google_sessions::router(
        pool.clone(),
        google.clone(),
        Some(LinkWindow {
            legacy: legacy.clone(),
            expires_at: jsonwebtoken::get_current_timestamp() + 120,
        }),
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

    let cutover =
        google_sessions::router(pool.clone(), google, None).merge(session_router(pool.clone()));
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
