use super::*;
use crate::{database, deletion_journal::Store, deletion_web::ORIGIN};
use std::{
    io::Write,
    process::{Command, Stdio},
};
use url::Url;

async fn database(root: &Url, name: &str, create: &'static str) -> (Url, PgPool) {
    let admin = database::open(root.as_str().parse().unwrap())
        .await
        .unwrap();
    sqlx::query(create).execute(&admin).await.unwrap();
    let mut url = root.clone();
    url.set_path(name);
    let pool = database::open(url.as_str().parse().unwrap()).await.unwrap();
    (url, pool)
}

fn dump(url: &Url) -> Vec<u8> {
    let result = Command::new("pg_dump")
        .args(["-Fc", "--dbname", url.as_str()])
        .output()
        .unwrap();
    assert!(
        result.status.success(),
        "could not take the disposable pre-deletion dump"
    );
    result.stdout
}

fn restore(url: &Url, bytes: &[u8]) {
    let mut restore = Command::new("pg_restore")
        .args([
            "--no-privileges",
            "--no-owner",
            "--exit-on-error",
            "--dbname",
            url.as_str(),
        ])
        .stdin(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    restore.stdin.take().unwrap().write_all(bytes).unwrap();
    assert!(
        restore.wait().unwrap().success(),
        "could not restore the disposable pre-deletion dump"
    );
}

fn router(
    pool: &PgPool,
    journal: &Arc<Store>,
    google: &Arc<GoogleVerifier>,
) -> (Router, Exchanges) {
    let (config, exchanges) = web_config(google);
    (
        crate::api::google_router(pool.clone(), Some(CommitPolicy::Journal(journal.clone())))
            .merge(google_sessions::router_with_signup(
                pool.clone(),
                google.clone(),
                true,
            ))
            .merge(crate::deletion_web::router(
                pool.clone(),
                google.clone(),
                config,
            )),
        exchanges,
    )
}

async fn leave(router: &Router, space: Uuid, token: &str) -> StatusCode {
    call(
        router,
        "POST",
        &format!("{SPACES}/{space}/leave"),
        Some(token),
        None,
    )
    .await
    .0
}

#[tokio::test]
#[ignore = "requires disposable PostgreSQL and pg_dump/pg_restore in PATH"]
async fn deletion_journal_replays_pre_deletion_dump_and_refuses_stale_coverage() {
    let root = Url::parse(&std::env::var("HIBI_TEST_DATABASE_URL").unwrap()).unwrap();
    let (source_url, source) = database(
        &root,
        "hibi_deletion_source",
        "CREATE DATABASE hibi_deletion_source",
    )
    .await;
    let (restore_url, restored) = database(
        &root,
        "hibi_deletion_restore",
        "CREATE DATABASE hibi_deletion_restore",
    )
    .await;
    let (_, external) = database(
        &root,
        "hibi_deletion_ledger",
        "CREATE DATABASE hibi_deletion_ledger",
    )
    .await;
    sqlx::raw_sql(include_str!("../../../../../deletion-journal.sql"))
        .execute(&external)
        .await
        .unwrap();
    let id = sqlx::query_scalar("SELECT journal_id FROM hibi_deletion_journal.state")
        .fetch_one(&external)
        .await
        .unwrap();
    let journal = Arc::new(Store::fixture(external.clone(), id));
    database::migrate(&source).await.unwrap();
    assert!(journal.verify(&source).await.is_err());
    journal.reconcile(&source, 0).await.unwrap();
    journal.verify(&source).await.unwrap();
    let (google, signer) = google_key();
    let (live, exchanges) = router(&source, &journal, &google);
    let (StatusCode::OK, alice) = sign_in(&live, &signer, "alice").await else {
        panic!()
    };
    let (StatusCode::OK, alice_other) = sign_in(&live, &signer, "alice").await else {
        panic!()
    };
    let (StatusCode::OK, bob) = sign_in(&live, &signer, "bob").await else {
        panic!()
    };
    let (StatusCode::OK, carol) = sign_in(&live, &signer, "carol").await else {
        panic!()
    };
    let alice_id = account_id(&live, access(&alice)).await;
    let bob_id = account_id(&live, access(&bob)).await;
    let (private, private_cart, _) =
        populate_space(&live, &source, access(&alice), "Private").await;
    let (shared, shared_cart, invite) =
        populate_space(&live, &source, access(&alice), "Shared").await;
    assert_eq!(
        accept_invite(&live, Some(access(&bob)), &invite).await.0,
        StatusCode::OK
    );
    let shared_items = format!("{SPACES}/{shared}/shopping/carts/{shared_cart}/items");
    let preserved = uuid(
        &create_named(&live, &shared_items, access(&bob), "Preserve this").await,
        "id",
    );
    let (departed, departed_cart, invite) =
        populate_space(&live, &source, access(&carol), "Departed").await;
    assert_eq!(
        accept_invite(&live, Some(access(&bob)), &invite).await.0,
        StatusCode::OK
    );
    sqlx::query(
        "INSERT INTO hibi_google_admissions (subject) VALUES ('preapproved'), ('unrelated')",
    )
    .execute(&source)
    .await
    .unwrap();
    let snapshot = dump(&source_url);

    sqlx::raw_sql(
        "CREATE FUNCTION hibi_deletion_journal.fixture_abort() RETURNS trigger LANGUAGE plpgsql AS $$
         BEGIN RAISE EXCEPTION 'synthetic failure'; END $$;
         CREATE TRIGGER before_intent BEFORE INSERT ON hibi_deletion_journal.intents
         FOR EACH ROW EXECUTE FUNCTION hibi_deletion_journal.fixture_abort();",
    ).execute(&external).await.unwrap();
    assert_eq!(
        call(&live, "DELETE", ACCOUNT, Some(access(&alice)), None)
            .await
            .0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(account_id(&live, access(&alice)).await, alice_id);
    journal.verify(&source).await.unwrap();
    sqlx::query("DROP TRIGGER before_intent ON hibi_deletion_journal.intents")
        .execute(&external)
        .await
        .unwrap();

    sqlx::raw_sql(
        "CREATE FUNCTION fixture_abort() RETURNS trigger LANGUAGE plpgsql AS $$
         BEGIN RAISE EXCEPTION 'synthetic deferred failure'; END $$;
         CREATE CONSTRAINT TRIGGER before_checkpoint_commit AFTER UPDATE ON hibi_deletion_checkpoint
         DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_abort();",
    )
    .execute(&source)
    .await
    .unwrap();
    let cookie = web_grant(&live, &exchanges, &signer, "alice").await;
    assert_eq!(
        browser_call(&live, "DELETE", ACCOUNT, Some(ORIGIN), Some(&cookie))
            .await
            .status(),
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(account_id(&live, access(&alice_other)).await, alice_id);
    assert!(journal.verify(&source).await.is_err());
    assert!(journal.reconcile(&source, 0).await.is_err());
    sqlx::query("DROP TRIGGER before_checkpoint_commit ON hibi_deletion_checkpoint")
        .execute(&source)
        .await
        .unwrap();
    journal.reconcile(&source, 1).await.unwrap();
    assert_purged(&source, private, private_cart).await;
    assert_eq!(
        call(&live, "POST", ACCOUNT, Some(access(&alice_other)), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let (StatusCode::OK, new_alice) = sign_in(&live, &signer, "alice").await else {
        panic!()
    };
    let new_alice_id = account_id(&live, access(&new_alice)).await;
    assert_ne!(new_alice_id, alice_id);

    assert_eq!(
        leave(&live, departed, access(&bob)).await,
        StatusCode::NO_CONTENT
    );
    sqlx::query("CREATE TRIGGER before_ack BEFORE UPDATE ON hibi_deletion_journal.intents FOR EACH ROW EXECUTE FUNCTION hibi_deletion_journal.fixture_abort()")
        .execute(&external).await.unwrap();
    assert_eq!(
        leave(&live, departed, access(&carol)).await,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_purged(&source, departed, departed_cart).await;
    let replacement = uuid(
        &create_named(&live, SPACES, access(&carol), "Departed").await,
        "id",
    );
    assert_ne!(replacement, departed);
    assert!(journal.verify(&source).await.is_err());
    sqlx::query("DROP TRIGGER before_ack ON hibi_deletion_journal.intents")
        .execute(&external)
        .await
        .unwrap();

    journal.reconcile(&source, 2).await.unwrap();
    let private_live =
        crate::api::google_router(source.clone(), Some(CommitPolicy::Journal(journal.clone())))
            .merge(google_sessions::router_with_signup(
                source.clone(),
                google.clone(),
                false,
            ));
    let (StatusCode::OK, preapproved) = sign_in(&private_live, &signer, "preapproved").await else {
        panic!("the preapproved admission must authorize the first sign-in");
    };
    assert_eq!(
        call(
            &private_live,
            "DELETE",
            ACCOUNT,
            Some(access(&preapproved)),
            None
        )
        .await
        .0,
        StatusCode::NO_CONTENT
    );

    restore(&restore_url, &snapshot);
    assert!(journal.verify(&restored).await.is_err());
    assert!(journal.reconcile(&restored, 2).await.is_err());
    let wrong = Store::fixture(external.clone(), Uuid::nil());
    assert!(wrong.reconcile(&restored, 3).await.is_err());
    journal.reconcile(&restored, 3).await.unwrap();
    journal.reconcile(&restored, 3).await.unwrap();
    let private_restore =
        google_sessions::router_with_signup(restored.clone(), google.clone(), false);
    assert_eq!(
        sign_in(&private_restore, &signer, "preapproved").await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        sign_in(&private_restore, &signer, "unrelated").await.0,
        StatusCode::OK
    );
    journal.verify(&restored).await.unwrap();
    journal.verify(&source).await.unwrap();
    assert_eq!(account_id(&live, access(&new_alice)).await, new_alice_id);
    assert_eq!(
        call(
            &live,
            "GET",
            &format!("{SPACES}/{replacement}"),
            Some(access(&carol)),
            None
        )
        .await
        .0,
        StatusCode::OK
    );

    let (recovered, _) = router(&restored, &journal, &google);
    for session in [&alice, &alice_other] {
        assert_eq!(
            call(&recovered, "POST", ACCOUNT, Some(access(session)), None)
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            post(
                &recovered,
                REFRESH,
                None,
                json!({"refresh_token": session["refresh_token"]})
            )
            .await
            .0,
            StatusCode::UNAUTHORIZED
        );
    }
    assert_purged(&restored, departed, departed_cart).await;
    assert_purged(&restored, private, private_cart).await;
    assert_eq!(account_id(&recovered, access(&bob)).await, bob_id);
    let (status, body) = call(
        &recovered,
        "GET",
        &format!("{SPACES}/{shared}/shopping/carts"),
        Some(access(&bob)),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let cart = body["carts"]
        .as_array()
        .unwrap()
        .iter()
        .find(|cart| uuid(cart, "id") == shared_cart)
        .unwrap();
    assert!(
        cart["items"]
            .as_array()
            .unwrap()
            .iter()
            .any(|item| uuid(item, "id") == preserved && item["name"] == "Preserve this")
    );
    let personal_rows: (i64, i64, i64) = sqlx::query_as(
        "SELECT (SELECT count(*) FROM login_identities WHERE account_id = $1),
                (SELECT count(*) FROM shopping_cart_positions WHERE account_id = $1),
                (SELECT count(*) FROM shopping_item_archive WHERE created_by = $1)",
    )
    .bind(alice_id)
    .fetch_one(&restored)
    .await
    .unwrap();
    assert_eq!(personal_rows, (0, 0, 0));

    // Coverage rejects both an unexplained hole and a known expiration of old records.
    sqlx::query("DELETE FROM hibi_deletion_journal.intents WHERE ordinal = 1")
        .execute(&external)
        .await
        .unwrap();
    assert!(journal.verify(&restored).await.is_err());
    sqlx::query("UPDATE hibi_deletion_journal.state SET trimmed_through = 1")
        .execute(&external)
        .await
        .unwrap();
    journal.verify(&restored).await.unwrap();
    let (stale_url, stale) = database(
        &root,
        "hibi_deletion_stale",
        "CREATE DATABASE hibi_deletion_stale",
    )
    .await;
    restore(&stale_url, &snapshot);
    assert!(journal.reconcile(&stale, 3).await.is_err());
    sqlx::query("DELETE FROM hibi_deletion_checkpoint")
        .execute(&stale)
        .await
        .unwrap();
    assert!(journal.verify(&stale).await.is_err());
    assert!(journal.reconcile(&stale, 3).await.is_err());
}
