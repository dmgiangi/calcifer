use super::*;
use crate::{database, deletion_journal::Store};
use axum::Json;
use std::process::Command;

#[tokio::test]
#[ignore = "disposable browser rehearsal"]
async fn desktop_and_mobile_deletion_against_browser_fixture() {
    let pool = fixture_pool("browser_acceptance", "CREATE SCHEMA browser_acceptance").await;
    let ledger = database::open(
        std::env::var("HIBI_TEST_DATABASE_URL")
            .unwrap()
            .parse()
            .unwrap(),
    )
    .await
    .unwrap();
    sqlx::raw_sql(include_str!("../../../../../deletion-journal.sql"))
        .execute(&ledger)
        .await
        .unwrap();
    let id = sqlx::query_scalar("SELECT journal_id FROM hibi_deletion_journal.state")
        .fetch_one(&ledger)
        .await
        .unwrap();
    let journal = Arc::new(Store::fixture(ledger, id));
    journal.reconcile(&pool, 0).await.unwrap();
    let (google, signer) = google_key();
    let (config, exchanges) = web_config(&google);
    let router = crate::api::google_router(pool.clone(), Some(journal))
        .merge(google_sessions::router_with_signup(
            pool.clone(),
            google.clone(),
            true,
        ))
        .merge(crate::deletion_web::router(pool.clone(), google, config));
    for subject in [
        "desktop-expired-browser",
        "mobile-expired-browser",
        "desktop-unknown-browser",
        "mobile-unknown-browser",
    ] {
        assert_eq!(sign_in(&router, &signer, subject).await.0, StatusCode::OK);
    }
    let mut fixtures = Vec::new();
    for subject in ["desktop-success-browser", "mobile-success-browser"] {
        let (StatusCode::OK, one) = sign_in(&router, &signer, subject).await else {
            panic!()
        };
        let (StatusCode::OK, other) = sign_in(&router, &signer, subject).await else {
            panic!()
        };
        let (StatusCode::OK, member) =
            sign_in(&router, &signer, &format!("{subject}-member")).await
        else {
            panic!()
        };
        let (space, _, invite) = populate_space(&router, &pool, access(&one), subject).await;
        assert_eq!(
            accept_invite(&router, Some(access(&member)), &invite)
                .await
                .0,
            StatusCode::OK
        );
        let carts = format!("{SPACES}/{space}/shopping/carts");
        let survivor = create_named(
            &router,
            &carts,
            access(&member),
            "Surviving browser-test cart",
        )
        .await;
        fixtures.push((
            subject,
            account_id(&router, access(&one)).await,
            other,
            member,
            carts,
            survivor,
        ));
    }
    let fixture_signer = signer.clone();
    let grants = pool.clone();
    let app = router
        .clone()
        .route(
            "/__browser_expire",
            axum::routing::post(move || {
                let grants = grants.clone();
                async move {
                    sqlx::query(
                        "UPDATE hibi_deletion_web_grants SET expires_at = clock_timestamp()",
                    )
                    .execute(&grants)
                    .await
                    .unwrap();
                    StatusCode::NO_CONTENT
                }
            }),
        )
        .route(
            "/__browser_code",
            axum::routing::post(move |Json(inputs): Json<Value>| {
                let exchange = exchanges.clone();
                let signer = fixture_signer.clone();
                async move {
                    let subject = inputs["subject"].as_str().unwrap();
                    assert!(matches!(
                        subject.split('-').collect::<Vec<_>>().as_slice(),
                        [
                            "desktop" | "mobile",
                            "unbound" | "expired" | "unknown" | "success",
                            "browser"
                        ]
                    ));
                    let challenge = inputs["challenge"].as_str().unwrap();
                    let nonce = inputs["nonce"].as_str().unwrap();
                    let code = format!("fixture-{subject}");
                    exchange.lock().unwrap().insert(
                        code.clone(),
                        (
                            challenge.into(),
                            deletion_assertion(&signer, nonce, subject, None),
                        ),
                    );
                    Json(json!({"code": code}))
                }
            }),
        );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}", listener.local_addr().unwrap());
    let service = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let status = tokio::task::spawn_blocking(move || {
        Command::new("node")
            .arg(concat!(
                env!("CARGO_MANIFEST_DIR"),
                "/../../../tests/hibi_account_deletion_browser.cjs"
            ))
            .arg(endpoint)
            .status()
            .unwrap()
    })
    .await
    .unwrap();
    service.abort();
    assert!(status.success(), "browser acceptance did not pass");
    let remaining: Vec<String> = sqlx::query_scalar(
        "SELECT subject FROM login_identities WHERE subject LIKE '%-browser' ORDER BY subject",
    )
    .fetch_all(&pool)
    .await
    .unwrap();
    assert_eq!(
        remaining,
        ["desktop-expired-browser", "mobile-expired-browser"]
    );
    for (subject, id, other, member, carts, survivor) in fixtures {
        assert_eq!(
            call(&router, "POST", ACCOUNT, Some(access(&other)), None)
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            post(
                &router,
                REFRESH,
                None,
                json!({"refresh_token":other["refresh_token"]})
            )
            .await
            .0,
            StatusCode::UNAUTHORIZED
        );
        let (StatusCode::OK, body) =
            call(&router, "GET", &carts, Some(access(&member)), None).await
        else {
            panic!()
        };
        assert!(body["carts"].as_array().unwrap().contains(&survivor));
        let (StatusCode::OK, new_account) = sign_in(&router, &signer, subject).await else {
            panic!()
        };
        assert_ne!(account_id(&router, access(&new_account)).await, id);
        let (StatusCode::OK, body) =
            call(&router, "GET", SPACES, Some(access(&new_account)), None).await
        else {
            panic!()
        };
        assert_eq!(body["spaces"], json!([]));
    }
}
