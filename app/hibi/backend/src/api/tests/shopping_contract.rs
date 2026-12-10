use super::*;
use std::{
    collections::HashMap,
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
