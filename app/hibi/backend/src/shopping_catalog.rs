use aws_lc_rs::digest::{SHA256, digest};
use axum::{
    Json, Router,
    body::Bytes,
    extract::{Path, Query, State},
    http::{HeaderMap, HeaderValue, Method, StatusCode, Uri, header},
    response::{IntoResponse, Response},
    routing::any,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use sqlx::PgPool;
use std::{fmt::Write, fs, io, io::Read, path::PathBuf};

pub(crate) mod audit;
pub(crate) mod image;
pub(crate) mod publish;

const MAX_REVISION: i64 = 9_007_199_254_740_991;
// Serialize catalog registration with compatible shopping saves.
const PUBLICATION_LOCK: i64 = 0x4849_4249_4341_5401;
const MANIFEST_PATH: &str = "/api/v1/shopping/catalog/manifest";
const FILE_PATH: &str = "/api/v1/shopping/catalog/files/{sha256}";

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct Manifest {
    schema_version: i64,
    revision: i64,
    files: Vec<FileEntry>,
}

#[derive(Deserialize, Serialize)]
struct FileEntry {
    path: String,
    sha256: String,
}

#[derive(Clone)]
struct Reader {
    pool: PgPool,
    objects: Option<PathBuf>,
}

pub(crate) fn router(pool: PgPool, objects: Option<PathBuf>) -> Router {
    Router::new()
        .route(MANIFEST_PATH, any(manifest))
        .route(FILE_PATH, any(file))
        .with_state(Reader { pool, objects })
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Selector {
    schema_version: String,
}

fn selector(uri: &Uri) -> Option<String> {
    let query = uri.query()?;
    if query.split('&').count() != 1
        || query.as_bytes().iter().enumerate().any(|(i, b)| {
            *b == b'%'
                && !query
                    .as_bytes()
                    .get(i + 1..i + 3)
                    .is_some_and(|digits| digits.iter().all(u8::is_ascii_hexdigit))
        })
    {
        return None;
    }
    let Query(Selector { schema_version }) = Query::try_from_uri(uri).ok()?;
    (!schema_version.starts_with('0')
        && !schema_version.is_empty()
        && schema_version.bytes().all(|b| b.is_ascii_digit()))
    .then_some(schema_version)
}

fn catalog_error(status: StatusCode, code: &'static str) -> Response {
    (
        status,
        [(header::CACHE_CONTROL, "no-store")],
        Json(json!({ "error": code })),
    )
        .into_response()
}

fn not_found() -> Response {
    catalog_error(StatusCode::NOT_FOUND, "catalog_not_found")
}

fn unavailable() -> Response {
    catalog_error(StatusCode::SERVICE_UNAVAILABLE, "catalog_unavailable")
}

fn get_only() -> Response {
    (
        StatusCode::METHOD_NOT_ALLOWED,
        [(header::ALLOW, "GET"), (header::CACHE_CONTROL, "no-store")],
    )
        .into_response()
}

async fn manifest(
    State(reader): State<Reader>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
) -> Response {
    if method != Method::GET {
        return get_only();
    }
    let Some(version) = selector(&uri) else {
        return catalog_error(StatusCode::BAD_REQUEST, "invalid_catalog_selector");
    };
    let Ok(version) = version.parse::<i64>() else {
        return not_found();
    };
    let Ok(row) = sqlx::query_as::<_, (Vec<u8>, String)>(
        "SELECT manifest, manifest_digest FROM shopping_catalog_publications \
         WHERE schema_version = $1 ORDER BY revision DESC LIMIT 1",
    )
    .bind(version)
    .fetch_optional(&reader.pool)
    .await
    else {
        return unavailable();
    };
    let Some((body, digest)) = row else {
        return not_found();
    };
    if sha256(&body) != digest {
        return unavailable();
    }
    let (Some(root), Ok(selected)) = (reader.objects, serde_json::from_slice::<Manifest>(&body))
    else {
        return unavailable();
    };
    // Even on revalidation, an older replica must not advertise a manifest for
    // files it does not carry. Open only digest keys; file GET verifies the bytes.
    let ready = tokio::task::spawn_blocking(move || {
        root.is_dir()
            && selected.files.iter().all(|entry| {
                valid_digest(&entry.sha256) && open_object(&root.join(&entry.sha256)).is_ok()
            })
    })
    .await;
    if !matches!(ready, Ok(true)) {
        return unavailable();
    }
    let etag = format!("\"sha256-{digest}\"");
    let mut response = if crate::catalog::matches_validator(&headers, &etag) {
        StatusCode::NOT_MODIFIED.into_response()
    } else {
        (
            [(header::CONTENT_TYPE, "application/json")],
            Bytes::from(body),
        )
            .into_response()
    };
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("public, no-cache"),
    );
    response.headers_mut().insert(
        header::ETAG,
        HeaderValue::from_str(&etag).expect("ASCII digest"),
    );
    response
}

async fn file(
    State(reader): State<Reader>,
    method: Method,
    path: Result<Path<String>, axum::extract::rejection::PathRejection>,
) -> Response {
    if method != Method::GET {
        return get_only();
    }
    let Ok(Path(digest)) = path else {
        return not_found();
    };
    if !valid_digest(&digest) {
        return not_found();
    }
    let media_type = sqlx::query_scalar::<_, String>(
        "SELECT media_type FROM shopping_catalog_files WHERE sha256 = $1 LIMIT 1",
    )
    .bind(&digest)
    .fetch_optional(&reader.pool)
    .await;
    let media_type = match media_type.as_ref().map(|value| value.as_deref()) {
        Ok(Some("application/json")) => "application/json",
        Ok(Some("image/svg+xml")) => "image/svg+xml",
        Ok(None) => return not_found(),
        _ => return unavailable(),
    };
    let Some(root) = reader.objects else {
        return unavailable();
    };
    match tokio::task::spawn_blocking(move || verified_bytes(&root.join(&digest), &digest)).await {
        Ok(Ok(body)) => (
            [
                (header::CONTENT_TYPE, media_type),
                (header::CACHE_CONTROL, "public, max-age=31536000, immutable"),
                (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
            ],
            Bytes::from(body),
        )
            .into_response(),
        _ => unavailable(),
    }
}

fn valid_digest(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn sha256(bytes: &[u8]) -> String {
    hex(digest(&SHA256, bytes).as_ref())
}

fn hex(bytes: &[u8]) -> String {
    let mut hash = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        write!(hash, "{byte:02x}").expect("writing to a string is infallible");
    }
    hash
}

fn open_object(path: &std::path::Path) -> io::Result<fs::File> {
    if !fs::symlink_metadata(path)?.is_file() {
        return Err(io::Error::other("catalog object is not a regular file"));
    }
    fs::File::open(path)
}

fn verified_bytes(path: &std::path::Path, digest: &str) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    open_object(path)?.read_to_end(&mut bytes)?;
    if sha256(&bytes) != digest {
        return Err(io::Error::other("catalog object digest does not match"));
    }
    Ok(bytes)
}

fn kebab_case(id: &str) -> bool {
    id.as_bytes().first().is_some_and(u8::is_ascii_lowercase)
        && id.split('-').all(|part| {
            !part.is_empty()
                && part
                    .bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
        })
}
