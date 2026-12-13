use super::*;
use std::{
    collections::{BTreeMap, HashMap},
    fs,
    io::Write,
    path::{Path, PathBuf},
    process::{Command, Stdio},
};

#[tokio::test]
#[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn postgres_shopping_openapi_contract() {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../contracts");
    let document = load(&root.join("openapi.yaml"));
    let examples = load(&root.join("shopping-examples.json"));
    let operations: HashMap<_, _> = document["paths"]
        .as_object()
        .unwrap()
        .iter()
        .flat_map(|(path, item)| {
            item.as_object()
                .unwrap()
                .iter()
                .filter_map(move |(method, op)| {
                    Some((
                        op["operationId"].as_str()?,
                        (method.to_uppercase(), path.as_str()),
                    ))
                })
        })
        .collect();
    let pool = fixture_pool(
        "hibi_shopping_contract",
        "CREATE SCHEMA hibi_shopping_contract",
    )
    .await;
    let (router, signing) = fixture_router(pool.clone());
    let alice = bearer(&signing, "contract-member", "fixture");
    let (status, space) = create_space(&router, &alice, "Contract fixture").await;
    assert_eq!(status, StatusCode::CREATED);
    let mut ids = HashMap::from([(
        examples["emptyCarts"]["pathParameters"]["space"]
            .as_str()
            .unwrap(),
        space["id"].as_str().unwrap().to_owned(),
    )]);
    let cases = [
        "listUnauthorized",
        "emptyCarts",
        "blankCartName",
        "newCart",
        "moveCartToTop",
        "itemWithText",
        "itemWithOmittedText",
        "populatedCarts",
        "itemWithNullAndBlankText",
        "itemDeleted",
        "cartDeleted",
        "cartNotFound",
        "databaseUnavailable",
    ];
    assert_eq!(cases.len(), examples.as_object().unwrap().len());

    for name in cases {
        if name == "databaseUnavailable" {
            pool.close().await;
        }
        let example = &examples[name];
        let (method, template) = &operations[example["operationId"].as_str().unwrap()];
        let mut path = template.to_string();
        for (key, value) in example["pathParameters"].as_object().unwrap() {
            path = path.replace(&format!("{{{key}}}"), &ids[value.as_str().unwrap()]);
        }
        let response = raw_call(
            &router,
            method,
            &path,
            (name != "listUnauthorized").then_some(alice.as_str()),
            example.get("request").map(Value::to_string),
        )
        .await;
        let status = response.status();
        let content_type = response.headers().get(header::CONTENT_TYPE).cloned();
        let challenge = response.headers().get(header::WWW_AUTHENTICATE).cloned();
        let body = to_bytes(response.into_body(), 32768).await.unwrap();
        let body = std::str::from_utf8(&body).unwrap();
        let mut headers = json!({});
        if let Some(challenge) = challenge {
            headers["WWW-Authenticate"] = json!(challenge.to_str().unwrap());
        }
        validate_actual(
            &root,
            name,
            &json!({
                "status": status.as_u16(),
                "contentType": content_type.as_ref().map(|value| value.to_str().unwrap()),
                "headers": headers,
                "body": body,
            }),
        );

        if let Some(expected) = example.get("response") {
            let actual: Value = serde_json::from_str(body).unwrap();
            if let Some(synthetic) = expected["id"].as_str() {
                let id = actual["id"].as_str().unwrap();
                assert!(!ids.values().any(|existing| existing == id));
                assert!(ids.insert(synthetic, id.to_owned()).is_none());
            }
            let mut expected = expected.clone();
            bind_response_ids(&mut expected, &ids);
            assert_eq!(actual, expected, "{name}: unexpected router data");
        }
    }
}

#[tokio::test]
#[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn postgres_shopping_persists_personal_cart_order() {
    let pool = fixture_pool("hibi_cart_order", "CREATE SCHEMA hibi_cart_order").await;
    let (router, signing) = fixture_router(pool.clone());
    let alice = bearer(&signing, "ordering-member", "fixture");
    let bob = bearer(&signing, "other-member", "fixture");
    let (_, space) = create_space(&router, &alice, "Shopping").await;
    let space = space["id"].as_str().unwrap();
    let (_, bob_account) = call(&router, "POST", "/api/v1/account", Some(&bob), None).await;
    sqlx::query("INSERT INTO space_memberships (space_id, account_id) VALUES ($1, $2)")
        .bind(Uuid::parse_str(space).unwrap())
        .bind(Uuid::parse_str(bob_account["account_id"].as_str().unwrap()).unwrap())
        .execute(&pool)
        .await
        .unwrap();
    let carts = format!("/api/v1/spaces/{space}/shopping/carts");
    let create = |path, name| {
        call(
            &router,
            "POST",
            path,
            Some(&alice),
            Some(json!({"name": name})),
        )
    };
    let (_, oldest) = create(&carts, "Oldest").await;
    let (_, second) = create(&carts, "Second").await;
    let (_, third) = create(&carts, "Third").await;
    let assert_order = |auth, expected: Vec<&'static str>| {
        let result = call(&router, "GET", &carts, Some(auth), None);
        async move {
            let (status, data) = result.await;
            assert_eq!(status, StatusCode::OK);
            let names: Vec<_> = data["carts"]
                .as_array()
                .unwrap()
                .iter()
                .map(|cart| cart["name"].as_str().unwrap())
                .collect();
            assert_eq!(names, expected);
        }
    };
    assert_order(&alice, vec!["Oldest", "Second", "Third"]).await;
    let third_id = third["id"].as_str().unwrap();
    let second_id = second["id"].as_str().unwrap();
    let oldest_id = oldest["id"].as_str().unwrap();
    let move_third = format!("{carts}/{third_id}/position");
    let move_cart = |path, auth, after| {
        call(
            &router,
            "PUT",
            path,
            Some(auth),
            Some(json!({"afterCartId": after})),
        )
    };
    assert_eq!(
        move_cart(&move_third, &alice, None).await.0,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        move_cart(&move_third, &alice, None).await.0,
        StatusCode::NO_CONTENT
    );
    assert_order(&alice, vec!["Third", "Oldest", "Second"]).await;
    assert_order(&bob, vec!["Oldest", "Second", "Third"]).await;

    let move_oldest = format!("{carts}/{oldest_id}/position");
    assert_eq!(
        move_cart(&move_oldest, &bob, Some(second_id)).await.0,
        StatusCode::NO_CONTENT
    );
    let (_, other_space) = create_space(&router, &alice, "Other shopping").await;
    let other = format!(
        "/api/v1/spaces/{}/shopping/carts",
        other_space["id"].as_str().unwrap()
    );
    let (_, unrelated) = create(&other, "Unrelated").await;
    assert_eq!(
        move_cart(&move_third, &alice, unrelated["id"].as_str())
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        move_cart(&move_third, &alice, Some(third_id)).await.0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        call(&router, "PUT", &move_third, Some(&alice), Some(json!({})))
            .await
            .0,
        StatusCode::BAD_REQUEST
    );
    let outsider = bearer(&signing, "outside-member", "fixture");
    assert_eq!(
        move_cart(&move_third, &outsider, None).await.0,
        StatusCode::NOT_FOUND
    );

    assert_eq!(create(&carts, "Newest").await.0, StatusCode::CREATED);
    assert_order(&alice, vec!["Third", "Oldest", "Second", "Newest"]).await;
    assert_order(&bob, vec!["Second", "Oldest", "Third", "Newest"]).await;
    assert_eq!(
        call(
            &router,
            "DELETE",
            &format!("{carts}/{third_id}"),
            Some(&bob),
            None
        )
        .await
        .0,
        StatusCode::NO_CONTENT
    );
    assert_order(&alice, vec!["Oldest", "Second", "Newest"]).await;
    assert_order(&bob, vec!["Second", "Oldest", "Newest"]).await;
}

fn load(path: &Path) -> Value {
    serde_json::from_str(&fs::read_to_string(path).unwrap()).unwrap()
}

fn bind_response_ids(value: &mut Value, ids: &HashMap<&str, String>) {
    match value {
        Value::Object(object) => {
            if let Some(id) = object.get_mut("id") {
                *id = json!(ids[id.as_str().unwrap()]);
            }
            for child in object.values_mut() {
                bind_response_ids(child, ids);
            }
        }
        Value::Array(values) => {
            for child in values {
                bind_response_ids(child, ids);
            }
        }
        _ => {}
    }
}

fn validate_actual(root: &Path, name: &str, actual: &Value) {
    let mut child = Command::new("python3")
        .arg(root.join("validate.py"))
        .args(["--actual", name])
        .stdin(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("python3 is required for Shopping contract verification");
    child
        .stdin
        .take()
        .unwrap()
        .write_all(actual.to_string().as_bytes())
        .unwrap();
    let output = child.wait_with_output().unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
}

use crate::shopping_catalog::{self, publish};

struct Files(PathBuf);

impl Files {
    async fn new(pool: &PgPool) -> Self {
        let id: Uuid = sqlx::query_scalar("SELECT gen_random_uuid()")
            .fetch_one(pool)
            .await
            .unwrap();
        let path = std::env::temp_dir().join(format!("hibi-catalog-fixture-{id}"));
        fs::create_dir(&path).unwrap();
        for directory in [
            "bundle",
            "bundle/locales",
            "bundle/icons",
            "objects",
            "bound",
        ] {
            fs::create_dir(path.join(directory)).unwrap();
        }
        fs::write(path.join("bound/publisher.lock"), []).unwrap();
        fs::write(path.join("bound/highest-reserved"), "40\n").unwrap();
        Self(path)
    }

    fn bundle(&self) -> PathBuf {
        self.0.join("bundle")
    }
    fn objects(&self) -> PathBuf {
        self.0.join("objects")
    }
    fn bound(&self) -> PathBuf {
        self.0.join("bound")
    }

    fn seed(&self, examples: &Value) {
        for (path, example) in [
            ("products.json", "catalogProducts"),
            ("locales/it.json", "catalogItalian"),
            ("locales/en.json", "catalogEnglish"),
            ("icons/bread-loaf.svg", "catalogIcon"),
        ] {
            fs::write(
                self.bundle().join(path),
                examples[example]["responseText"].as_str().unwrap(),
            )
            .unwrap();
        }
    }

    async fn publish(&self, pool: &PgPool) -> Result<i64, &'static str> {
        publish::publish(
            pool,
            &self.objects(),
            &self.bound(),
            publish::prepare(&self.bundle(), |_| Ok(()))?,
        )
        .await
    }
}

impl Drop for Files {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

async fn public_request(
    router: &Router,
    method: &str,
    path: &str,
    tag: Option<&str>,
) -> (StatusCode, HeaderMap, Bytes) {
    let mut request = Request::builder().method(method).uri(path);
    if let Some(tag) = tag {
        request = request.header(header::IF_NONE_MATCH, tag);
    }
    let (parts, body) = router
        .clone()
        .oneshot(request.body(Body::empty()).unwrap())
        .await
        .unwrap()
        .into_parts();
    (
        parts.status,
        parts.headers,
        to_bytes(body, 32768).await.unwrap(),
    )
}

use axum::body::Bytes;

fn catalog_contract() -> Value {
    load(&PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../contracts/openapi.yaml"))
}

#[tokio::test]
#[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn postgres_shopping_catalog_publication_and_router() {
    let pool = fixture_pool("hibi_catalog", "CREATE SCHEMA hibi_catalog").await;
    let files = Files::new(&pool).await;
    let document = catalog_contract();
    let examples = &document["x-catalog-examples"];
    files.seed(examples);
    let reader = shopping_catalog::router(pool.clone(), Some(files.objects()));
    let manifest = "/api/v1/shopping/catalog/manifest?schemaVersion=1";
    assert_eq!(
        public_request(&reader, "GET", manifest, Some("*")).await.0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(files.publish(&pool).await, Ok(41));
    let (status, headers, first_body) = public_request(&reader, "GET", manifest, None).await;
    assert_eq!(status, StatusCode::OK);
    let first_tag = headers[header::ETAG].to_str().unwrap().to_owned();
    let first_manifest: Value = serde_json::from_slice(&first_body).unwrap();
    let hashes = |body: &Value| -> BTreeMap<String, String> {
        body["files"]
            .as_array()
            .unwrap()
            .iter()
            .map(|f| {
                (
                    f["path"].as_str().unwrap().to_owned(),
                    f["sha256"].as_str().unwrap().to_owned(),
                )
            })
            .collect()
    };
    for (name, example) in examples.as_object().unwrap() {
        // The unavailable-object fixtures need an incomplete store; exercise them below.
        if example["status"] == 503 {
            continue;
        }
        let op = example["operationId"].as_str().unwrap();
        let mut path = match op {
            "getCatalogManifest" => "/api/v1/shopping/catalog/manifest".to_owned(),
            "getCatalogFile" => format!(
                "/api/v1/shopping/catalog/files/{}",
                example["pathParameters"]["sha256"].as_str().unwrap()
            ),
            _ => continue,
        };
        assert_eq!(
            document["paths"][if op == "getCatalogManifest" {
                &path
            } else {
                "/api/v1/shopping/catalog/files/{sha256}"
            }]["get"]["operationId"],
            op
        );
        if let Some(query) = example["queryString"].as_str() {
            path.push('?');
            path.push_str(query);
        }
        let validator = example.get("requestHeaders").map(|_| first_tag.as_str());
        let (status, headers, body) = public_request(&reader, "GET", &path, validator).await;
        assert_eq!(
            u64::from(status.as_u16()),
            example["status"].as_u64().unwrap(),
            "{name}"
        );
        for (key, expected) in example["responseHeaders"].as_object().unwrap() {
            let expected = if key == "ETag" {
                &first_tag
            } else {
                expected.as_str().unwrap()
            };
            assert_eq!(headers[key.as_str()], expected, "{name}: {key}");
        }
        if let Some(expected) = example.get("responseText") {
            assert_eq!(body, expected.as_str().unwrap());
            assert_eq!(
                headers[header::CONTENT_TYPE],
                example["responseMediaType"].as_str().unwrap()
            );
        } else if let Some(expected) = example.get("response") {
            assert_eq!(headers[header::CONTENT_TYPE], "application/json");
            let value: Value = serde_json::from_slice(&body).unwrap();
            if name == "catalogManifestV1" {
                assert_eq!(hashes(&value), hashes(expected));
                assert_eq!(value["schemaVersion"], expected["schemaVersion"]);
                assert_eq!(value["revision"], expected["revision"]);
            } else {
                assert_eq!(&value, expected);
            }
        } else {
            assert!(body.is_empty());
            assert!(!headers.contains_key(header::CONTENT_TYPE));
        }
        assert!(!headers.contains_key(header::WWW_AUTHENTICATE));
        assert!(!headers.contains_key(header::SET_COOKIE));
    }
    for tag in ["*".to_owned(), format!("\"not, me\", W/{first_tag}")] {
        assert_eq!(
            public_request(&reader, "GET", manifest, Some(&tag)).await.0,
            StatusCode::NOT_MODIFIED
        );
    }
    assert_eq!(
        public_request(&reader, "GET", manifest, Some("\"unmatched\""))
            .await
            .0,
        StatusCode::OK
    );
    for path in [manifest, "/api/v1/shopping/catalog/files/not-a-digest"] {
        for method in ["HEAD", "DELETE", "PUT", "POST", "OPTIONS", "PATCH"] {
            let (status, headers, _) = public_request(&reader, method, path, None).await;
            assert_eq!(status, StatusCode::METHOD_NOT_ALLOWED);
            assert_eq!(headers[header::ALLOW], "GET");
        }
    }
    assert_eq!(
        public_request(&reader, "GET", "/api/v1/shopping/catalog/files/%FF", None)
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        public_request(
            &reader,
            "GET",
            "/api/v1/shopping/catalog/manifest?schemaVersion=999999999999999999999999",
            None
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );

    // Replace the candidates on disk, retaining the original icon and English bytes.
    let product = br#"{"schemaVersion":1,"products":[{"id":"bread","iconId":"bread-loaf"},{"id":"wholegrain-bread","iconId":"bread-loaf"}]}"#;
    let italian = br#"{"bread":{"name":"Pane"},"wholegrain-bread":{"name":"Pane integrale"}}"#;
    let rejected = publish::prepare(&files.bundle(), |snapshot| {
        assert_eq!(
            fs::read(snapshot.join("products.json")).unwrap(),
            examples["catalogProducts"]["responseText"]
                .as_str()
                .unwrap()
                .as_bytes()
        );
        Err("fixture validator rejected candidate")
    });
    assert_eq!(rejected.err(), Some("fixture validator rejected candidate"));
    assert_eq!(
        public_request(&reader, "GET", manifest, None).await.2,
        first_body
    );
    fs::write(files.bundle().join("products.json"), product).unwrap();
    fs::write(files.bundle().join("locales/it.json"), italian).unwrap();
    use aws_lc_rs::digest::{SHA256, digest};
    let digest_of = |data: &[u8]| {
        digest(&SHA256, data)
            .as_ref()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>()
    };
    let blocked = files.objects().join(digest_of(product));
    fs::create_dir(&blocked).unwrap();
    assert!(files.publish(&pool).await.is_err());
    let staged = digest_of(italian);
    assert!(files.objects().join(&staged).is_file());
    assert_eq!(
        public_request(
            &reader,
            "GET",
            &format!("/api/v1/shopping/catalog/files/{staged}"),
            None
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        public_request(&reader, "GET", manifest, None).await.2,
        first_body
    );
    fs::remove_dir(blocked).unwrap();

    // A failed DB registration happens after reservation: it leaves a gap, not a new manifest.
    sqlx::query(
        "ALTER TABLE shopping_catalog_files ADD CONSTRAINT reject_candidate CHECK (revision <> 42)",
    )
    .execute(&pool)
    .await
    .unwrap();
    assert!(files.publish(&pool).await.is_err());
    assert_eq!(
        fs::read_to_string(files.bound().join("highest-reserved")).unwrap(),
        "42\n"
    );
    assert_eq!(
        public_request(&reader, "GET", manifest, None).await.2,
        first_body
    );
    let products = json!({"schemaVersion": 1, "products": [{"id":"bread","iconId":"bread-loaf"},{"id":"wholegrain-bread","iconId":"bread-loaf"},{"id":"banana"}]});
    fs::write(files.bundle().join("products.json"), products.to_string()).unwrap();
    for (locale, example, name) in [
        ("it", "catalogItalian", "Banane"),
        ("en", "catalogEnglish", "Bananas"),
    ] {
        let mut names: Value =
            serde_json::from_str(examples[example]["responseText"].as_str().unwrap()).unwrap();
        names["banana"] = json!({"name": name});
        fs::write(
            files.bundle().join(format!("locales/{locale}.json")),
            names.to_string(),
        )
        .unwrap();
    }
    assert_eq!(files.publish(&pool).await, Ok(43));
    let (status, headers, body) = public_request(&reader, "GET", manifest, Some(&first_tag)).await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(headers[header::ETAG], first_tag);
    let second: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(second["revision"], 43);
    assert_eq!(
        hashes(&second)["icons/bread-loaf.svg"],
        hashes(&first_manifest)["icons/bread-loaf.svg"]
    );
    assert_ne!(
        hashes(&second)["products.json"],
        hashes(&first_manifest)["products.json"]
    );
    assert_eq!(
        sqlx::query_scalar::<_, Vec<u8>>(
            "SELECT manifest FROM shopping_catalog_publications WHERE revision = 41"
        )
        .fetch_one(&pool)
        .await
        .unwrap(),
        first_body
    );
    let first_product = &hashes(&first_manifest)["products.json"];
    assert_eq!(
        public_request(
            &reader,
            "GET",
            &format!("/api/v1/shopping/catalog/files/{first_product}"),
            None
        )
        .await
        .2,
        examples["catalogProducts"]["responseText"]
            .as_str()
            .unwrap()
    );

    // Simulate a future format being registered by a future publisher, not accepted by v1 tooling.
    let format_two = br#"{"schemaVersion":2,"revision":44,"files":[]}"#;
    sqlx::query("INSERT INTO shopping_catalog_publications (revision,schema_version,manifest,manifest_digest) VALUES (44,2,$1,$2)")
        .bind(format_two.as_slice()).bind(digest_of(format_two)).execute(&pool).await.unwrap();
    assert_eq!(public_request(&reader, "GET", manifest, None).await.2, body);
    assert_eq!(
        public_request(
            &reader,
            "GET",
            "/api/v1/shopping/catalog/manifest?schemaVersion=2",
            None
        )
        .await
        .2,
        format_two.as_slice()
    );
    assert!(
        files.publish(&pool).await.is_err(),
        "a revision bound behind PostgreSQL must fail closed"
    );

    fs::write(files.bound().join("highest-reserved"), "44\n").unwrap();
    fs::remove_file(files.bundle().join("icons/bread-loaf.svg")).unwrap();
    fs::remove_dir(files.bundle().join("icons")).unwrap();
    fs::write(files.bundle().join("products.json"), r#"{"schemaVersion":1,"products":[{"id":"bread"},{"id":"wholegrain-bread"},{"id":"banana"}]}"#).unwrap();
    assert_eq!(files.publish(&pool).await, Ok(45));
    let (_, _, body) = public_request(&reader, "GET", manifest, None).await;
    let iconless: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        hashes(&iconless)
            .keys()
            .map(String::as_str)
            .collect::<Vec<_>>(),
        ["locales/en.json", "locales/it.json", "products.json"]
    );
    let icon = &hashes(&first_manifest)["icons/bread-loaf.svg"];
    assert_eq!(
        public_request(
            &reader,
            "GET",
            &format!("/api/v1/shopping/catalog/files/{icon}"),
            None
        )
        .await
        .0,
        StatusCode::OK
    );
    fs::remove_file(files.objects().join(icon)).unwrap();
    fs::write(files.objects().join(icon), b"different bytes").unwrap();
    let (status, headers, _) = public_request(
        &reader,
        "GET",
        &format!("/api/v1/shopping/catalog/files/{icon}"),
        None,
    )
    .await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(headers[header::CACHE_CONTROL], "no-store");

    // Lose access to the external record without changing the registry.
    fs::rename(
        files.bound().join("highest-reserved"),
        files.bound().join("saved"),
    )
    .unwrap();
    assert!(files.publish(&pool).await.is_err());
    assert_eq!(public_request(&reader, "GET", manifest, None).await.2, body);
}

#[tokio::test]
#[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn postgres_shopping_catalog_manifest_requires_readable_objects() {
    let pool = fixture_pool(
        "hibi_catalog_recovery",
        "CREATE SCHEMA hibi_catalog_recovery",
    )
    .await;
    let files = Files::new(&pool).await;
    let document = catalog_contract();
    let examples = &document["x-catalog-examples"];
    files.seed(examples);
    assert_eq!(files.publish(&pool).await, Ok(41));

    let reader = shopping_catalog::router(pool.clone(), Some(files.objects()));
    let manifest = "/api/v1/shopping/catalog/manifest?schemaVersion=1";
    let (status, headers, healthy_body) = public_request(&reader, "GET", manifest, None).await;
    assert_eq!(status, StatusCode::OK);
    let tag = headers[header::ETAG].to_str().unwrap();
    let missing_store = &examples["catalogManifestMissingStore"];
    let missing_file = &examples["catalogManifestMissingFileConditional"];
    let missing_asset = &examples["catalogPublishedFileUnavailable"];
    let digest = missing_asset["pathParameters"]["sha256"].as_str().unwrap();
    let asset = format!("/api/v1/shopping/catalog/files/{digest}");
    let assert_unavailable = |(status, headers, body): (StatusCode, HeaderMap, Bytes),
                              example: &Value| {
        assert_eq!(u64::from(status.as_u16()), example["status"]);
        assert_eq!(
            headers[header::CACHE_CONTROL],
            example["responseHeaders"]["Cache-Control"]
                .as_str()
                .unwrap()
        );
        assert_eq!(headers[header::CONTENT_TYPE], "application/json");
        assert!(!headers.contains_key(header::ETAG));
        assert_eq!(
            serde_json::from_slice::<Value>(&body).unwrap(),
            example["response"]
        );
    };

    // The DB still advertises a selected publication, but the configured store is absent.
    let offline_objects = files.0.join("offline-objects");
    fs::rename(files.objects(), &offline_objects).unwrap();
    for conditional in [None, Some(tag)] {
        assert_unavailable(
            public_request(&reader, "GET", manifest, conditional).await,
            missing_store,
        );
    }
    for (query, status) in [
        ("schemaVersion=01", StatusCode::BAD_REQUEST),
        ("schemaVersion=2", StatusCode::NOT_FOUND),
    ] {
        assert_eq!(
            public_request(
                &reader,
                "GET",
                &format!("/api/v1/shopping/catalog/manifest?{query}"),
                Some(tag)
            )
            .await
            .0,
            status
        );
    }
    fs::rename(&offline_objects, files.objects()).unwrap();

    // A partial object restore must fail even if the client's ETag matches the stored manifest.
    let object = files.objects().join(digest);
    let offline_object = files.0.join("offline-object");
    fs::rename(&object, &offline_object).unwrap();
    for conditional in [Some(tag), None] {
        assert_unavailable(
            public_request(&reader, "GET", manifest, conditional).await,
            missing_file,
        );
    }
    assert_unavailable(
        public_request(&reader, "GET", &asset, None).await,
        missing_asset,
    );

    fs::create_dir(&object).unwrap();
    assert_unavailable(
        public_request(&reader, "GET", manifest, Some(tag)).await,
        missing_file,
    );
    fs::remove_dir(&object).unwrap();
    fs::rename(&offline_object, &object).unwrap();

    let (status, headers, body) = public_request(&reader, "GET", manifest, None).await;
    assert_eq!((status, body), (StatusCode::OK, healthy_body));
    assert_eq!(headers[header::ETAG], tag);
    let (status, headers, body) = public_request(&reader, "GET", manifest, Some(tag)).await;
    assert_eq!(status, StatusCode::NOT_MODIFIED);
    assert_eq!(headers[header::ETAG], tag);
    assert_eq!(headers[header::CACHE_CONTROL], "public, no-cache");
    assert!(body.is_empty());

    // Even with a matching manifest digest, a corrupt registry must not turn
    // a non-digest into a filesystem path to an existing sibling file.
    let corrupt_manifest = br#"{"schemaVersion":1,"revision":42,"files":[{"path":"products.json","sha256":"../bound/publisher.lock"}]}"#;
    sqlx::query("INSERT INTO shopping_catalog_publications (revision, schema_version, manifest, manifest_digest) \
                 VALUES (42, 1, $1, encode(sha256($1), 'hex'))")
        .bind(corrupt_manifest.as_slice())
        .execute(&pool).await.unwrap();
    assert_unavailable(
        public_request(&reader, "GET", manifest, None).await,
        missing_file,
    );
}

async fn item_row(pool: &PgPool, item: &Value) -> Value {
    sqlx::query_scalar("SELECT to_jsonb(i) FROM shopping_items i WHERE id = $1")
        .bind(Uuid::parse_str(item["id"].as_str().unwrap()).unwrap())
        .fetch_one(pool)
        .await
        .unwrap()
}

#[tokio::test]
#[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
async fn postgres_shopping_catalog_provenance_and_atomic_archive() {
    let pool = fixture_pool("hibi_audit", "CREATE SCHEMA hibi_audit").await;
    let files = Files::new(&pool).await;
    let document = catalog_contract();
    let examples = &document["x-catalog-examples"];
    files.seed(examples);
    assert_eq!(files.publish(&pool).await, Ok(41));

    // Hold real published comparison data for revision 41; revision 42 changes
    // the locale and presets, reassigns an alias, and adds Banane.
    let products = json!({"schemaVersion": 1, "products": [
        {"id":"bread", "quickQuantities":[{"amount":250,"unit":"gram"}]},
        {"id":"wholegrain-bread","quickQuantities":[{"amount":500,"unit":"gram"}]},
        {"id":"banana", "quickQuantities":[{"amount":1.5,"unit":"piece"}]},
        {"id":"other-banana"}
    ]});
    fs::write(files.bundle().join("products.json"), products.to_string()).unwrap();
    fs::write(
        files.bundle().join("locales/it.json"),
        json!({
            "bread":{"name":"Pane","aliases":["Caffè　 di   pane"]},
            "wholegrain-bread":{"name":"Pane integrale","aliases":["Pagnotta"]},
            "banana":{"name":"Banane","aliases":["Varietà"]},
            "other-banana":{"name":"Varietà"}
        })
        .to_string(),
    )
    .unwrap();
    fs::write(
        files.bundle().join("locales/en.json"),
        json!({
            "bread":{"name":"Bread"},"wholegrain-bread":{"name":"Wholegrain bread"},
            "banana":{"name":"Bananas"},"other-banana":{"name":"Other bananas"}
        })
        .to_string(),
    )
    .unwrap();
    assert_eq!(files.publish(&pool).await, Ok(42));
    sqlx::query("INSERT INTO shopping_catalog_publications (revision, schema_version, manifest, manifest_digest) \
                 VALUES (39,1,'',repeat('0',64)), (40,2,'',repeat('0',64))").execute(&pool).await.unwrap();

    let (router, signing) = fixture_router(pool.clone());
    let alice = bearer(&signing, "creator", "fixture");
    let bob = bearer(&signing, "remover", "fixture");
    let (_, space) = create_space(&router, &alice, "Shopping").await;
    let space_id = Uuid::parse_str(space["id"].as_str().unwrap()).unwrap();
    let account = |result: Value| Uuid::parse_str(result["account_id"].as_str().unwrap()).unwrap();
    let creator = account(
        call(&router, "POST", "/api/v1/account", Some(&alice), None)
            .await
            .1,
    );
    let remover = account(
        call(&router, "POST", "/api/v1/account", Some(&bob), None)
            .await
            .1,
    );
    sqlx::query("INSERT INTO space_memberships (account_id, space_id) VALUES ($1,$2)")
        .bind(remover)
        .bind(space_id)
        .execute(&pool)
        .await
        .unwrap();
    let (_, cart) = call(
        &router,
        "POST",
        &shopping_path(&space),
        Some(&alice),
        Some(json!({"name":"Market"})),
    )
    .await;
    let cart_path = format!("{}/{}", shopping_path(&space), cart["id"].as_str().unwrap());
    let items = format!("{cart_path}/items");
    let mut contract_items = Vec::new();
    for (example, source) in [
        ("itemWithCatalogPreset", "preset"),
        ("itemWithManualPresetText", "manual"),
    ] {
        let example = &examples[example];
        let (status, result) = call(
            &router,
            "POST",
            &items,
            Some(&alice),
            Some(example["request"].clone()),
        )
        .await;
        assert_eq!(u64::from(status.as_u16()), example["status"]);
        let mut expected = example["response"].clone();
        expected["id"] = result["id"].clone();
        assert_eq!(result, expected);
        let row = item_row(&pool, &result).await;
        assert_eq!(row["catalog_reported_revision"], 41);
        assert_eq!(row["catalog_server_revision"], 42);
        assert_eq!(row["catalog_quantity_source"], source);
        assert_eq!(row["catalog_quantity_milli"], 500_000);
        assert_eq!(row["catalog_quantity_unit"], "gram");
        assert_eq!(row["catalog_resolved_product_id"], "bread");
        assert_eq!(row["catalog_draft_product"], "present");
        assert_eq!(row["catalog_server_product"], "present");
        assert_eq!(row["catalog_draft_quantity"], "present");
        assert_eq!(row["catalog_server_quantity"], "absent");
        assert_eq!(row["created_by"], creator.to_string());
        contract_items.push((result, row));
    }

    let outsider = bearer(&signing, "outsider", "fixture");
    assert_eq!(
        call(
            &router,
            "GET",
            &shopping_path(&space),
            Some(&outsider),
            None
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );

    let inconsistent_example = &examples["itemWithInconsistentCatalogSelection"];
    let (status, inconsistent_item) = call(
        &router,
        "POST",
        &items,
        Some(&alice),
        Some(inconsistent_example["request"].clone()),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let mut expected = inconsistent_example["response"].clone();
    expected["id"] = inconsistent_item["id"].clone();
    assert_eq!(inconsistent_item, expected);

    let mut unknown_revision = examples["itemWithCatalogPreset"]["request"].clone();
    unknown_revision["catalogContext"]["revision"] = json!(99);
    let (status, unverifiable_item) = call(
        &router,
        "POST",
        &items,
        Some(&alice),
        Some(unknown_revision),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    assert_eq!(
        unverifiable_item,
        json!({"id":unverifiable_item["id"],"name":"Pane","quantity":"500 g","note":null})
    );

    let manual = |revision| json!({"schemaVersion":1,"revision":revision,"locale":"it","productSource":"manual","quantitySource":"manual"});
    let mut bad_locale = manual(41);
    bad_locale["locale"] = json!("xx");
    let mut bad_format = manual(41);
    bad_format["schemaVersion"] = json!(2);
    let mut inconsistent = manual(41);
    inconsistent["productSource"] = json!("catalog");
    inconsistent["productId"] = json!("wholegrain-bread");
    let mut invalid_origin = manual(41);
    invalid_origin["productId"] = Value::Null;
    // Each case checks the stored snapshot, not a response field or later recomputation.
    for (name, quantity, context, revisions, expected, id, source) in [
        (
            "Banane",
            Some("1,5 pezzi"),
            manual(41),
            (Some(41), Some(42)),
            ["absent", "not_applicable", "present", "present"],
            Some("banana"),
            Some("manual"),
        ),
        (
            "Not catalogued",
            Some("5 g"),
            manual(41),
            (Some(41), Some(42)),
            ["absent", "not_applicable", "absent", "not_applicable"],
            None,
            Some("manual"),
        ),
        (
            "Varietà",
            Some("5 g"),
            manual(41),
            (Some(41), Some(42)),
            ["absent", "not_applicable", "unknown", "unknown"],
            None,
            Some("manual"),
        ),
        (
            "Varietà",
            Some("5 g"),
            manual(42),
            (Some(42), Some(42)),
            ["unknown", "unknown", "unknown", "unknown"],
            None,
            Some("manual"),
        ),
        (
            "Banane",
            Some("1,5 pezzi"),
            manual(99),
            (Some(99), Some(42)),
            ["unknown"; 4],
            None,
            Some("manual"),
        ),
        (
            "Banane",
            Some("1,5 pezzi"),
            manual(40),
            (Some(40), Some(42)),
            ["unknown"; 4],
            None,
            Some("manual"),
        ),
        (
            "Banane",
            Some("1,5 pezzi"),
            manual(39),
            (Some(39), Some(42)),
            ["unknown"; 4],
            None,
            Some("manual"),
        ),
        (
            "Banane",
            None,
            manual(99),
            (Some(99), Some(42)),
            ["unknown", "not_applicable", "unknown", "not_applicable"],
            None,
            Some("manual"),
        ),
        (
            "Pane",
            Some("500 g"),
            inconsistent,
            (Some(41), Some(42)),
            ["unknown"; 4],
            None,
            Some("manual"),
        ),
        (
            "Pane",
            Some("500 g"),
            bad_locale,
            (Some(41), Some(42)),
            ["unknown"; 4],
            None,
            None,
        ),
        (
            "Pane",
            Some("500 g"),
            invalid_origin,
            (Some(41), Some(42)),
            ["unknown"; 4],
            None,
            None,
        ),
        (
            "Pane",
            Some("500 g"),
            bad_format,
            (Some(41), None),
            ["unknown"; 4],
            None,
            None,
        ),
        (
            "Pane",
            Some("500 g"),
            json!({"schemaVersion":1,"revision":"41"}),
            (None, Some(42)),
            ["unknown"; 4],
            None,
            None,
        ),
        (
            "Pane",
            Some("500 g"),
            json!({"schemaVersion":1,"locale":"it"}),
            (None, Some(42)),
            ["unknown"; 4],
            None,
            None,
        ),
        (
            "Pane",
            Some("500 g"),
            json!([1, 41, "it", "manual", null, "manual"]),
            (None, None),
            ["unknown"; 4],
            None,
            None,
        ),
        (
            "CAFFE\u{300} di　 pane",
            Some("250 g"),
            manual(42),
            (Some(42), Some(42)),
            ["present"; 4],
            Some("bread"),
            Some("manual"),
        ),
        (
            "Pane",
            Some("+1 g"),
            manual(41),
            (Some(41), Some(42)),
            ["present", "unknown", "present", "unknown"],
            Some("bread"),
            Some("manual"),
        ),
        (
            "Pane",
            Some("0 g"),
            manual(41),
            (Some(41), Some(42)),
            ["present", "unknown", "present", "unknown"],
            Some("bread"),
            Some("manual"),
        ),
        (
            "Pane",
            Some("0.5000 g"),
            manual(41),
            (Some(41), Some(42)),
            ["present", "unknown", "present", "unknown"],
            Some("bread"),
            Some("manual"),
        ),
    ] {
        let request = json!({"name":name,"quantity":quantity,"note":" Kept note ","catalogContext":context,"createdBy":remover.to_string(),"createdAt":"1900-01-01"});
        let (status, result) = call(&router, "POST", &items, Some(&alice), Some(request)).await;
        assert_eq!(status, StatusCode::CREATED, "{name}");
        assert_eq!(
            result,
            json!({"id":result["id"],"name":name,"quantity":quantity,"note":"Kept note"})
        );
        let row = item_row(&pool, &result).await;
        assert_eq!(row["created_by"], creator.to_string());
        assert_eq!(row["catalog_reported_revision"], json!(revisions.0));
        assert_eq!(row["catalog_server_revision"], json!(revisions.1));
        assert_eq!(row["catalog_resolved_product_id"], json!(id), "{name}");
        assert_eq!(row["catalog_quantity_source"], json!(source), "{name}");
        assert_eq!(
            [
                "catalog_draft_product",
                "catalog_draft_quantity",
                "catalog_server_product",
                "catalog_server_quantity"
            ]
            .map(|key| row[key].as_str().unwrap()),
            expected,
            "{name}"
        );
    }
    let (status, decimal) = call_with_json(&router, "POST", &items, Some(&alice), Some(r#"{"name":"Pane","catalogContext":{"schemaVersion":1.0,"revision":4.1e1,"locale":"it","productSource":"manual","quantitySource":"none"}}"#.into())).await;
    assert_eq!(status, StatusCode::CREATED);
    assert_eq!(
        item_row(&pool, &decimal).await["catalog_reported_revision"],
        41
    );
    let (status, rounded) = call_with_json(
        &router,
        "POST",
        &items,
        Some(&alice),
        Some(
            r#"{"name":"Pane","catalogContext":{"schemaVersion":1,"revision":9007199254740990.9}}"#
                .into(),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let row = item_row(&pool, &rounded).await;
    assert!(row["catalog_reported_revision"].is_null());
    assert_eq!(row["catalog_server_revision"], 42);

    let (_, legacy) = call(
        &router,
        "POST",
        &items,
        Some(&bob),
        Some(json!({"name":"Legacy"})),
    )
    .await;
    assert_eq!(
        legacy,
        json!({"id":legacy["id"],"name":"Legacy","quantity":null,"note":null})
    );
    let legacy_row = item_row(&pool, &legacy).await;
    assert_eq!(legacy_row["created_by"], remover.to_string());
    assert!(legacy_row["catalog_reported_revision"].is_null());
    assert!(legacy_row["catalog_server_revision"].is_null());
    assert_eq!(legacy_row["catalog_draft_quantity"], "not_applicable");

    let (first, original_first) = &contract_items[0];
    let (second, original_second) = &contract_items[1];
    let (status, listed) = call(&router, "GET", &shopping_path(&space), Some(&bob), None).await;
    assert_eq!(status, StatusCode::OK);
    let listed = listed["carts"][0]["items"].as_array().unwrap();
    for item in [
        first,
        second,
        &inconsistent_item,
        &unverifiable_item,
        &legacy,
    ] {
        assert_eq!(
            listed.iter().find(|row| row["id"] == item["id"]),
            Some(item)
        );
    }

    let (_, other_space) = create_space(&router, &bob, "Other").await;
    let item_path = |item: &Value| format!("{items}/{}", item["id"].as_str().unwrap());
    let cart_id = cart["id"].as_str().unwrap();
    let wrong = format!("{}/{cart_id}", shopping_path(&other_space));
    assert_eq!(
        call(&router, "DELETE", &wrong, Some(&bob), None).await.0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        call(
            &router,
            "DELETE",
            &format!("{wrong}/items/{}", first["id"].as_str().unwrap()),
            Some(&bob),
            None
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );

    // The second item is rejected; neither direct deletion nor bulk deletion can lose it.
    sqlx::query(
        "ALTER TABLE shopping_item_archive ADD CONSTRAINT reject_item CHECK (name <> 'Pagnotta')",
    )
    .execute(&pool)
    .await
    .unwrap();
    assert_eq!(
        call(&router, "DELETE", &item_path(second), Some(&bob), None)
            .await
            .0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(
        call(&router, "DELETE", &cart_path, Some(&bob), None)
            .await
            .0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert_eq!(item_row(&pool, first).await, *original_first);
    assert_eq!(item_row(&pool, second).await, *original_second);
    assert_eq!(
        sqlx::query_scalar::<_, i64>("SELECT count(*) FROM shopping_item_archive")
            .fetch_one(&pool)
            .await
            .unwrap(),
        0
    );
    let live = sqlx::query_scalar::<_, i64>("SELECT count(*) FROM shopping_items")
        .fetch_one(&pool)
        .await
        .unwrap();
    sqlx::query("ALTER TABLE shopping_item_archive DROP CONSTRAINT reject_item")
        .execute(&pool)
        .await
        .unwrap();
    assert_eq!(
        call(&router, "DELETE", &item_path(first), Some(&bob), None)
            .await
            .0,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        call(&router, "DELETE", &item_path(first), Some(&bob), None)
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        call(&router, "DELETE", &cart_path, Some(&bob), None)
            .await
            .0,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        call(&router, "DELETE", &cart_path, Some(&bob), None)
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        sqlx::query_scalar::<_, i64>("SELECT count(*) FROM shopping_item_archive")
            .fetch_one(&pool)
            .await
            .unwrap(),
        live
    );
    assert_eq!(
        call(&router, "GET", &shopping_path(&space), Some(&bob), None).await,
        (StatusCode::OK, json!({"carts":[]}))
    );
    for (item, original, cause) in [
        (first, original_first, "item_deleted"),
        (second, original_second, "cart_deleted"),
    ] {
        let archived: (Value, Uuid, Uuid, String, bool) = sqlx::query_as(
            "SELECT to_jsonb(a) - ARRAY['space_id','removed_by','removal_cause','removed_at'], \
             space_id, removed_by, removal_cause, removed_at >= created_at AND created_at > '2025-01-01' \
             FROM shopping_item_archive a WHERE id = $1",
        ).bind(Uuid::parse_str(item["id"].as_str().unwrap()).unwrap()).fetch_one(&pool).await.unwrap();
        assert_eq!(
            archived,
            (original.clone(), space_id, remover, cause.to_owned(), true)
        );
    }
}
