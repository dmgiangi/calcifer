use super::*;

mod browser_acceptance;
mod recovery;

use crate::api::deletion::{CommitPolicy, Journal, JournalResult, Plan};
use std::sync::{
    Mutex,
    atomic::{AtomicBool, Ordering},
};

type RecordedPlan = (Uuid, Option<Uuid>, Vec<Uuid>);

#[derive(Default)]
struct FixtureJournal {
    fail: AtomicBool,
    fail_complete: AtomicBool,
    records: Mutex<Vec<RecordedPlan>>,
}

impl Journal for FixtureJournal {
    fn record<'a>(
        &'a self,
        _: &'a mut sqlx::PgConnection,
        operation: Uuid,
        plan: &'a Plan,
    ) -> JournalResult<'a> {
        Box::pin(async move {
            if self.fail.load(Ordering::Relaxed) {
                return Err(ApiError::DeletionUnavailable);
            }
            self.records
                .lock()
                .unwrap()
                .push((operation, plan.account, plan.spaces.clone()));
            Ok(())
        })
    }

    fn complete(&self, operation: Uuid) -> JournalResult<'_> {
        Box::pin(async move {
            if self.fail_complete.load(Ordering::Relaxed) {
                return Err(ApiError::DeletionUnavailable);
            }
            assert!(
                self.records
                    .lock()
                    .unwrap()
                    .iter()
                    .any(|row| row.0 == operation)
            );
            Ok(())
        })
    }
}

fn fixture(pool: &PgPool, signup: bool) -> (Router, EncodingKey, Arc<FixtureJournal>, Exchanges) {
    let (google, signer) = google_key();
    let (config, exchanges) = web_config(&google);
    let journal = Arc::new(FixtureJournal::default());
    let router = google_router(pool.clone(), Some(CommitPolicy::Journal(journal.clone())))
        .merge(google_sessions::router_with_signup(
            pool.clone(),
            google.clone(),
            signup,
        ))
        .merge(crate::deletion_web::router(pool.clone(), google, config));
    (router, signer, journal, exchanges)
}

async fn sign_in(router: &Router, signer: &EncodingKey, subject: &str) -> (StatusCode, Value) {
    let proof = fresh_proof(router, signer, subject).await;
    post(router, SIGN_IN, None, json!({"id_token": proof})).await
}

async fn fresh_proof(router: &Router, signer: &EncodingKey, subject: &str) -> String {
    assertion(signer, &nonce(router, CHALLENGE, None).await, subject)
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn portal_confirmation_deletes_with_an_exact_origin_cookie_and_clears_it() {
    use crate::deletion_web::ORIGIN;
    let pool = fixture_pool("portal_confirmation", "CREATE SCHEMA portal_confirmation").await;
    let (router, signer, journal, exchanges) = fixture(&pool, true);
    assert_eq!(
        sign_in(&router, &signer, "web-only").await.0,
        StatusCode::OK
    );
    let cookie = web_grant(&router, &exchanges, &signer, "web-only").await;
    for (origin, expected) in [
        (ORIGIN, StatusCode::NO_CONTENT),
        ("https://other.example.test", StatusCode::FORBIDDEN),
    ] {
        let request = Request::builder()
            .method("OPTIONS")
            .uri(ACCOUNT)
            .header(header::ORIGIN, origin)
            .header(header::ACCESS_CONTROL_REQUEST_METHOD, "DELETE")
            .body(Body::empty())
            .unwrap();
        let response = router.clone().oneshot(request).await.unwrap();
        assert_eq!(response.status(), expected);
        assert_eq!(
            response
                .headers()
                .get(header::ACCESS_CONTROL_ALLOW_CREDENTIALS)
                .is_some(),
            origin == ORIGIN
        );
    }
    assert!(journal.records.lock().unwrap().is_empty());
    let response = browser_call(&router, "DELETE", ACCOUNT, Some(ORIGIN), Some(&cookie)).await;
    assert_eq!(response.status(), StatusCode::NO_CONTENT);
    assert_eq!(
        response.headers()[header::ACCESS_CONTROL_ALLOW_ORIGIN],
        ORIGIN
    );
    assert_eq!(
        response.headers()[header::ACCESS_CONTROL_ALLOW_CREDENTIALS],
        "true"
    );
    assert!(
        response.headers()[header::SET_COOKIE]
            .to_str()
            .unwrap()
            .contains("Max-Age=0; Secure; HttpOnly; SameSite=Strict")
    );
    assert_eq!(
        browser_call(&router, "GET", WEB_SESSION, Some(ORIGIN), Some(&cookie))
            .await
            .status(),
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(journal.records.lock().unwrap().len(), 1);
}

async fn account_id(router: &Router, credential: &str) -> Uuid {
    let (status, body) = call(router, "POST", ACCOUNT, Some(credential), None).await;
    assert_eq!(status, StatusCode::OK);
    uuid(&body, "account_id")
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn deletion_reports_success_only_after_commit_and_journal_completion() {
    let pool = fixture_pool(
        "deletion_commit_failures",
        "CREATE SCHEMA deletion_commit_failures",
    )
    .await;
    let (router, signer, journal, _) = fixture(&pool, true);
    let (status, alice) = sign_in(&router, &signer, "alice").await;
    assert_eq!(status, StatusCode::OK);
    let alice = access(&alice);
    let alice_id = account_id(&router, alice).await;
    let (space, _, _) = populate_space(&router, &pool, alice, "Rollback space").await;
    let space_path = format!("{SPACES}/{space}");

    journal.fail.store(true, Ordering::Relaxed);
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(alice), None).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert!(journal.records.lock().unwrap().is_empty());
    assert_eq!(account_id(&router, alice).await, alice_id);
    journal.fail.store(false, Ordering::Relaxed);

    sqlx::raw_sql(
        "CREATE FUNCTION fail_account_retirement() RETURNS trigger LANGUAGE plpgsql AS $$
             BEGIN RAISE EXCEPTION 'synthetic deferred commit failure'; END $$;
         CREATE CONSTRAINT TRIGGER fail_account_retirement AFTER UPDATE OF retired_at ON accounts
         DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_account_retirement();",
    )
    .execute(&pool)
    .await
    .unwrap();
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(alice), None).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(account_id(&router, alice).await, alice_id);
    assert_eq!(
        call(&router, "GET", &space_path, Some(alice), None).await.0,
        StatusCode::OK
    );
    {
        let records = journal.records.lock().unwrap();
        assert_eq!(records.len(), 1);
        assert_eq!(
            (records[0].1, records[0].2.as_slice()),
            (Some(alice_id), &[space][..])
        );
    }
    sqlx::query("DROP TRIGGER fail_account_retirement ON accounts")
        .execute(&pool)
        .await
        .unwrap();

    let (status, bob) = sign_in(&router, &signer, "bob").await;
    assert_eq!(status, StatusCode::OK);
    let bob = access(&bob);
    let bob_id = account_id(&router, bob).await;
    journal.fail_complete.store(true, Ordering::Relaxed);
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(bob), None).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(
        call(&router, "POST", ACCOUNT, Some(bob), None).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(bob), None).await.0,
        StatusCode::UNAUTHORIZED
    );
    {
        let records = journal.records.lock().unwrap();
        assert_eq!(records.len(), 2);
        assert_eq!(records[1].1, Some(bob_id));
        assert_ne!(records[1].0, records[0].0);
    }
    let (status, registered) = sign_in(&router, &signer, "bob").await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(account_id(&router, access(&registered)).await, bob_id);
}

fn uuid(value: &Value, field: &str) -> Uuid {
    Uuid::parse_str(value[field].as_str().unwrap()).unwrap()
}

fn access(value: &Value) -> &str {
    value["access_token"].as_str().unwrap()
}

async fn create_named(router: &Router, path: &str, credential: &str, name: &str) -> Value {
    let (status, result) = post(router, path, Some(credential), json!({"name": name})).await;
    assert_eq!(status, StatusCode::CREATED);
    result
}

async fn assert_purged(pool: &PgPool, space: Uuid, cart: Uuid) {
    let counts: (i64, i64, i64, i64, i64, i64, i64) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM spaces WHERE id = $1),
                (SELECT count(*) FROM space_memberships WHERE space_id = $1),
                (SELECT count(*) FROM space_invitations WHERE space_id = $1),
                (SELECT count(*) FROM shopping_carts WHERE space_id = $1),
                (SELECT count(*) FROM shopping_items WHERE cart_id = $2),
                (SELECT count(*) FROM shopping_cart_positions WHERE space_id = $1),
                (SELECT count(*) FROM shopping_item_archive WHERE space_id = $1)",
    )
    .bind(space)
    .bind(cart)
    .fetch_one(pool)
    .await
    .unwrap();
    assert_eq!(counts, (0, 0, 0, 0, 0, 0, 0));
}

async fn populate_space(
    router: &Router,
    pool: &PgPool,
    token: &str,
    name: &str,
) -> (Uuid, Uuid, String) {
    let space = uuid(&create_named(router, SPACES, token, name).await, "id");
    let (_, invite) = issue_invite(router, &format!("{SPACES}/{space}/invitations"), token).await;
    let carts = format!("{SPACES}/{space}/shopping/carts");
    let cart = uuid(&create_named(router, &carts, token, "Market").await, "id");
    let items = format!("{carts}/{cart}/items");
    let archived = create_named(router, &items, token, "Archived").await;
    let item = uuid(&archived, "id");
    assert_eq!(
        call(
            router,
            "DELETE",
            &format!("{items}/{item}"),
            Some(token),
            None
        )
        .await
        .0,
        StatusCode::NO_CONTENT
    );
    create_named(router, &items, token, "Live").await;
    let account = account_id(router, token).await;
    sqlx::query("INSERT INTO shopping_cart_positions (space_id, cart_id, account_id, position) VALUES ($1, $2, $3, 1)")
        .bind(space).bind(cart).bind(account).execute(pool).await.unwrap();
    (space, cart, invite)
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn database_only_deletion_commits_without_enrolling_a_journal() {
    let schema = "database_only_deletion";
    let pool = fixture_pool(schema, "CREATE SCHEMA database_only_deletion").await;
    let (google, signer) = google_key();
    let router = google_router(pool.clone(), Some(CommitPolicy::DatabaseOnly)).merge(
        google_sessions::router_with_signup(pool.clone(), google, true),
    );
    let (StatusCode::OK, first) = sign_in(&router, &signer, "database-only").await else {
        panic!("first sign-in failed");
    };
    let (StatusCode::OK, second) = sign_in(&router, &signer, "database-only").await else {
        panic!("second sign-in failed");
    };
    let active = access(&first);
    let id = account_id(&router, active).await;
    let (departed, cart, _) = populate_space(&router, &pool, active, "Departed").await;
    assert_eq!(
        call(
            &router,
            "POST",
            &format!("{SPACES}/{departed}/leave"),
            Some(active),
            None
        )
        .await
        .0,
        StatusCode::NO_CONTENT
    );
    assert_purged(&pool, departed, cart).await;
    let (space, cart, _) = populate_space(&router, &pool, active, "Retired").await;
    assert_eq!(
        call(
            &google_router(pool.clone(), None),
            "DELETE",
            ACCOUNT,
            Some(active),
            None
        )
        .await
        .0,
        StatusCode::METHOD_NOT_ALLOWED
    );
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, None, None).await.0,
        StatusCode::UNAUTHORIZED
    );
    sqlx::raw_sql(
        "CREATE FUNCTION fail_database_only_delete() RETURNS trigger LANGUAGE plpgsql AS $$
             BEGIN RAISE EXCEPTION 'synthetic deferred commit failure'; END $$;
         CREATE CONSTRAINT TRIGGER fail_database_only_delete AFTER UPDATE OF retired_at ON accounts
         DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_database_only_delete();",
    )
    .execute(&pool)
    .await
    .unwrap();
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(active), None).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(account_id(&router, active).await, id);
    assert_eq!(
        call(
            &router,
            "GET",
            &format!("{SPACES}/{space}"),
            Some(active),
            None
        )
        .await
        .0,
        StatusCode::OK
    );
    sqlx::query("DROP TRIGGER fail_database_only_delete ON accounts")
        .execute(&pool)
        .await
        .unwrap();
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(active), None).await.0,
        StatusCode::NO_CONTENT
    );
    assert_purged(&pool, space, cart).await;
    for session in [&first, &second] {
        assert_eq!(
            call(&router, "POST", ACCOUNT, Some(access(session)), None)
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            post(
                &router,
                REFRESH,
                None,
                json!({"refresh_token": session["refresh_token"]})
            )
            .await
            .0,
            StatusCode::UNAUTHORIZED
        );
    }
    let (StatusCode::OK, fresh) = sign_in(&router, &signer, "database-only").await else {
        panic!("fresh sign-in failed");
    };
    assert_ne!(account_id(&router, access(&fresh)).await, id);
    assert!(!crate::deletion_journal::managed(&pool).await.unwrap());
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn deletion_retires_account_and_cleans_spaces_without_touching_other_members() {
    let pool = fixture_pool(
        "account_deletion_full",
        "CREATE SCHEMA account_deletion_full",
    )
    .await;
    let (router, signer, journal, exchanges) = fixture(&pool, false);
    for subject in ["alice", "bob", "guest"] {
        admit(&pool, subject, None, false).await;
    }
    let (_, a) = sign_in(&router, &signer, "alice").await;
    let (_, a2) = sign_in(&router, &signer, "alice").await;
    let (_, a3) = sign_in(&router, &signer, "alice").await;
    let (_, b) = sign_in(&router, &signer, "bob").await;
    let (_, g) = sign_in(&router, &signer, "guest").await;
    let alice = access(&a);
    let bob = access(&b);
    let guest = access(&g);
    let alice_id = account_id(&router, alice).await;
    let bob_id = account_id(&router, bob).await;
    let (orphan, orphan_cart, old_code) = populate_space(&router, &pool, alice, "Orphan").await;
    let (shared, shared_cart, join) = populate_space(&router, &pool, alice, "Shared").await;
    let (unrelated, unrelated_cart, _) = populate_space(&router, &pool, bob, "Unrelated").await;
    assert_eq!(
        accept_invite(&router, Some(bob), &join).await.0,
        StatusCode::OK
    );
    let (_, pending) =
        issue_invite(&router, &format!("{SPACES}/{shared}/invitations"), alice).await;
    let items = format!("{SPACES}/{shared}/shopping/carts/{shared_cart}/items");
    let (_, private) = post(
        &router,
        &items,
        Some(alice),
        json!({"name":"Personal text","quantity":"Personal quantity","note":"Personal note"}),
    )
    .await;
    let catalog = create_named(&router, &items, alice, "Bread").await;
    let keep = create_named(&router, &items, bob, "Other member's item").await;
    let bob_archived = create_named(&router, &items, bob, "Keep archive").await;
    let historical = uuid(&bob_archived, "id");
    assert_eq!(
        call(
            &router,
            "DELETE",
            &format!("{items}/{historical}"),
            Some(alice),
            None
        )
        .await
        .0,
        StatusCode::NO_CONTENT
    );
    sqlx::query(
        "UPDATE shopping_items SET catalog_product_source = 'catalog', catalog_draft_product = 'present',
         catalog_resolved_product_id = 'bread', catalog_reported_product_id = 'bread',
         quantity = '500 g', catalog_quantity_milli = 500000, catalog_quantity_unit = 'gram',
         note = 'Personal note' WHERE id = $1",
    ).bind(uuid(&catalog,"id")).execute(&pool).await.unwrap();
    let web = web_grant(&router, &exchanges, &signer, "alice").await;
    let expired = web_grant(&router, &exchanges, &signer, "bob").await;
    let origin = crate::deletion_web::ORIGIN;
    assert_eq!(
        browser_call(
            &router,
            "DELETE",
            ACCOUNT,
            Some("https://other.example.test"),
            Some(&web)
        )
        .await
        .status(),
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(
            &router,
            "DELETE",
            ACCOUNT,
            web.split_once('=').map(|(_, value)| value),
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    sqlx::query("UPDATE hibi_deletion_web_grants SET expires_at = now() WHERE account_id = $1")
        .bind(bob_id)
        .execute(&pool)
        .await
        .unwrap();
    assert_eq!(
        browser_call(&router, "DELETE", ACCOUNT, Some(origin), Some(&expired))
            .await
            .status(),
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(
            &router,
            "DELETE",
            ACCOUNT,
            Some(a["refresh_token"].as_str().unwrap()),
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    let sign_in_proof = fresh_proof(&router, &signer, "alice").await;
    assert_eq!(
        call(&router, "DELETE", ACCOUNT, Some(&sign_in_proof), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    for (path, body) in [
        (ACCOUNT.to_string(), Some(Value::Null)),
        (
            ACCOUNT.to_string(),
            Some(json!({"account_id": bob_id.to_string()})),
        ),
        (format!("{ACCOUNT}?account_id={bob_id}"), None),
    ] {
        assert_eq!(
            call(&router, "DELETE", &path, Some(alice), body).await.0,
            StatusCode::BAD_REQUEST
        );
    }
    assert!(journal.records.lock().unwrap().is_empty());

    let (_, rival_invite) =
        issue_invite(&router, &format!("{SPACES}/{unrelated}/invitations"), bob).await;
    let (native, browser, late_refresh, late_sign_in, invite_race, late_shop) = tokio::join!(
        call(&router, "DELETE", ACCOUNT, Some(alice), None),
        browser_call(&router, "DELETE", ACCOUNT, Some(origin), Some(&web)),
        post(
            &router,
            REFRESH,
            None,
            json!({"refresh_token": a2["refresh_token"]})
        ),
        post(&router, SIGN_IN, None, json!({"id_token": sign_in_proof})),
        accept_invite(&router, Some(alice), &rival_invite),
        post(
            &router,
            &items,
            Some(alice),
            json!({"name":"Racing text","note":"Racing note"})
        ),
    );
    let mut statuses = [native.0, browser.status()];
    statuses.sort_unstable();
    assert_eq!(statuses, [StatusCode::NO_CONTENT, StatusCode::UNAUTHORIZED]);
    assert!(matches!(
        invite_race.0,
        StatusCode::OK | StatusCode::UNAUTHORIZED
    ));
    assert!(matches!(
        late_shop.0,
        StatusCode::CREATED | StatusCode::NOT_FOUND | StatusCode::UNAUTHORIZED
    ));
    for response in [&a, &a2, &a3, &late_refresh.1, &late_sign_in.1] {
        if let Some(credential) = response["access_token"].as_str() {
            assert_eq!(
                call(&router, "POST", ACCOUNT, Some(credential), None)
                    .await
                    .0,
                StatusCode::UNAUTHORIZED
            );
            assert_eq!(
                post(
                    &router,
                    REFRESH,
                    None,
                    json!({"refresh_token": response["refresh_token"]})
                )
                .await
                .0,
                StatusCode::UNAUTHORIZED
            );
        }
    }
    assert_eq!(
        browser_call(&router, "DELETE", ACCOUNT, Some(origin), Some(&web))
            .await
            .status(),
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        sign_in(&router, &signer, "alice").await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(account_id(&router, bob).await, bob_id);
    assert_eq!(
        accept_invite(&router, Some(guest), &old_code).await.0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        accept_invite(&router, Some(guest), &pending).await.0,
        StatusCode::NOT_FOUND
    );
    assert_purged(&pool, orphan, orphan_cart).await;
    let rows: (i64, i64, i64, i64, i64, i64, i64) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM accounts WHERE id = $1 AND retired_at IS NOT NULL),
                (SELECT count(*) FROM hibi_google_admissions WHERE subject = 'alice'),
                (SELECT count(*) FROM login_identities WHERE account_id = $1),
                (SELECT count(*) FROM hibi_sessions WHERE account_id = $1),
                (SELECT count(*) FROM shopping_cart_positions WHERE account_id = $1),
                (SELECT count(*) FROM space_memberships WHERE account_id = $1 AND left_at IS NULL),
                (SELECT count(*) FROM shopping_item_archive WHERE created_by = $1)",
    )
    .bind(alice_id)
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(rows, (1, 0, 0, 0, 0, 0, 0));
    for (value, expected) in [
        (&private, ("Item", None, None)),
        (&catalog, ("Bread", Some("500 g"), Some("bread"))),
        (&keep, ("Other member's item", None, None)),
    ] {
        let (name, quantity, note, reported, resolved): (String, Option<String>, Option<String>, Option<String>, Option<String>) = sqlx::query_as(
            "SELECT name, quantity, note, catalog_reported_product_id, catalog_resolved_product_id FROM shopping_items WHERE id = $1",
        ).bind(uuid(value,"id")).fetch_one(&pool).await.unwrap();
        assert_eq!(
            (name.as_str(), quantity.as_deref(), resolved.as_deref()),
            expected
        );
        assert!(note.is_none() && reported.is_none());
    }
    let preserved: (Uuid, Uuid, String) = sqlx::query_as(
        "SELECT created_by, removed_by, name FROM shopping_item_archive WHERE id = $1",
    )
    .bind(historical)
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(preserved, (bob_id, alice_id, "Keep archive".into()));
    assert_eq!(
        call(
            &router,
            "GET",
            &format!("{SPACES}/{unrelated}/shopping/carts"),
            Some(bob),
            None
        )
        .await
        .1["carts"][0]["id"],
        unrelated_cart.to_string()
    );
    {
        let records = journal.records.lock().unwrap();
        assert_eq!(records.len(), 1);
        assert_eq!(
            (records[0].1, records[0].2.as_slice()),
            (Some(alice_id), &[orphan][..])
        );
    }
    let (open, signer, _, _) = fixture(&pool, true);
    let (status, fresh) = sign_in(&open, &signer, "alice").await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(account_id(&open, access(&fresh)).await, alice_id);
    assert_eq!(
        call(&open, "GET", SPACES, Some(access(&fresh)), None)
            .await
            .1,
        json!({"spaces": []})
    );
}

#[tokio::test]
#[ignore = "requires a disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn deletion_last_departure_purges_all_children_atomically() {
    let pool = fixture_pool(
        "account_deletion_leave",
        "CREATE SCHEMA account_deletion_leave",
    )
    .await;
    let (router, signer, journal, _) = fixture(&pool, true);
    let (_, a) = sign_in(&router, &signer, "alice").await;
    let (_, b) = sign_in(&router, &signer, "bob").await;
    let alice = access(&a);
    let bob = access(&b);
    let (space, cart, invite) = populate_space(&router, &pool, alice, "Shared").await;
    assert_eq!(
        accept_invite(&router, Some(bob), &invite).await.0,
        StatusCode::OK
    );
    let (_, pending) = issue_invite(&router, &format!("{SPACES}/{space}/invitations"), alice).await;
    let leave = format!("{SPACES}/{space}/leave");
    assert_eq!(
        call(&router, "POST", &leave, Some(alice), None).await.0,
        StatusCode::NO_CONTENT
    );
    assert!(journal.records.lock().unwrap().is_empty());
    let prior = call(
        &router,
        "GET",
        &format!("{SPACES}/{space}/shopping/carts"),
        Some(bob),
        None,
    )
    .await;
    journal.fail.store(true, Ordering::Relaxed);
    assert_eq!(
        call(&router, "POST", &leave, Some(bob), None).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(
        call(
            &router,
            "GET",
            &format!("{SPACES}/{space}/shopping/carts"),
            Some(bob),
            None
        )
        .await,
        prior
    );
    journal.fail.store(false, Ordering::Relaxed);
    let (left, joined) = tokio::join!(
        call(&router, "POST", &leave, Some(bob), None),
        accept_invite(&router, Some(alice), &pending),
    );
    assert_eq!(left.0, StatusCode::NO_CONTENT);
    if joined.0 == StatusCode::OK {
        assert_eq!(
            call(&router, "POST", &leave, Some(alice), None).await.0,
            StatusCode::NO_CONTENT
        );
    } else {
        assert_eq!(joined.0, StatusCode::NOT_FOUND);
    }
    assert_purged(&pool, space, cart).await;
    assert_ne!(
        account_id(&router, alice).await,
        account_id(&router, bob).await
    );
    let records = journal.records.lock().unwrap();
    assert_eq!(records.len(), 1);
    assert_eq!(
        (records[0].1, records[0].2.as_slice()),
        (None, &[space][..])
    );
}
