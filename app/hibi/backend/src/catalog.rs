use aws_lc_rs::digest::{SHA256, digest};
use axum::{
    Router,
    body::Bytes,
    extract::Query,
    http::{HeaderMap, HeaderValue, Method, StatusCode, Uri, header},
    response::{IntoResponse, Response},
    routing::any,
};
use serde::Deserialize;
use std::{fmt::Write, sync::OnceLock};

const PATH: &str = "/api/v1/i18n/android";
const EN: &[u8] = include_bytes!("../../localization/en.json");
const IT: &[u8] = include_bytes!("../../localization/it.json");

pub(super) fn router() -> Router {
    // Axum's `get` also dispatches HEAD. This route intentionally allows only GET.
    Router::new().route(PATH, any(android))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LocaleQuery {
    locale: String,
}

struct Catalog {
    language: &'static str,
    body: &'static [u8],
    etag: String,
}

impl Catalog {
    fn new(language: &'static str, body: &'static [u8]) -> Self {
        let mut etag = String::from("\"sha256-");
        for byte in digest(&SHA256, body).as_ref() {
            write!(etag, "{byte:02x}").expect("writing to a string is infallible");
        }
        etag.push('"');
        Self {
            language,
            body,
            etag,
        }
    }
}

fn locale(uri: &Uri) -> Result<String, StatusCode> {
    let raw_query = uri.query().ok_or(StatusCode::BAD_REQUEST)?;
    // Form decoding accepts broken percent escapes and empty query members;
    // neither is valid input for this endpoint.
    if raw_query.split('&').any(|pair| pair.is_empty())
        || raw_query.as_bytes().iter().enumerate().any(|(i, b)| {
            *b == b'%'
                && !raw_query
                    .as_bytes()
                    .get(i + 1..i + 3)
                    .is_some_and(|digits| digits.iter().all(u8::is_ascii_hexdigit))
        })
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    let Query(query) =
        Query::<LocaleQuery>::try_from_uri(uri).map_err(|_| StatusCode::BAD_REQUEST)?;
    if query.locale.is_empty()
        || query
            .locale
            .chars()
            .any(|c| c.is_whitespace() || c.is_control() || c == '\u{fffd}')
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(query.locale)
}

pub(crate) fn matches_validator(headers: &HeaderMap, etag: &str) -> bool {
    headers.get_all(header::IF_NONE_MATCH).iter().any(|value| {
        let value = value.as_bytes().trim_ascii();
        if value == b"*" {
            return true;
        }
        // A comma inside an opaque entity tag is not a list separator.
        let mut quoted = false;
        value
            .split(|byte| match byte {
                b'"' => {
                    quoted = !quoted;
                    false
                }
                b',' => !quoted,
                _ => false,
            })
            .any(|candidate| {
                let candidate = candidate.trim_ascii();
                candidate.strip_prefix(b"W/").unwrap_or(candidate) == etag.as_bytes()
            })
    })
}

async fn android(method: Method, uri: Uri, headers: HeaderMap) -> Response {
    static EN_CATALOG: OnceLock<Catalog> = OnceLock::new();
    static IT_CATALOG: OnceLock<Catalog> = OnceLock::new();

    if method != Method::GET {
        return (StatusCode::METHOD_NOT_ALLOWED, [(header::ALLOW, "GET")]).into_response();
    }
    let locale = match locale(&uri) {
        Ok(locale) => locale,
        Err(status) => return status.into_response(),
    };
    let catalog = match locale.as_str() {
        "en" => EN_CATALOG.get_or_init(|| Catalog::new("en", EN)),
        "it" => IT_CATALOG.get_or_init(|| Catalog::new("it", IT)),
        _ => return StatusCode::NOT_FOUND.into_response(),
    };
    let mut response = if matches_validator(&headers, &catalog.etag) {
        StatusCode::NOT_MODIFIED.into_response()
    } else {
        (
            [(header::CONTENT_TYPE, "application/json")],
            Bytes::from_static(catalog.body),
        )
            .into_response()
    };
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_LANGUAGE,
        HeaderValue::from_static(catalog.language),
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("public, no-cache"),
    );
    headers.insert(
        header::ETAG,
        HeaderValue::from_str(&catalog.etag).expect("ASCII entity-tag"),
    );
    response
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{CalciferOidc, api, app};
    use axum::{
        body::{Body, to_bytes},
        http::Request,
    };
    use serde_json::Value;
    use sqlx::postgres::{PgConnectOptions, PgPoolOptions};
    use std::sync::Arc;
    use tower::ServiceExt;

    async fn call(router: &Router, method: Method, url: &str, validators: &[&str]) -> Response {
        let mut req = Request::builder().method(method).uri(url);
        for value in validators {
            req = req.header(header::IF_NONE_MATCH, *value);
        }
        router
            .clone()
            .oneshot(req.body(Body::empty()).unwrap())
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn embedded_representations_and_conditional_get() {
        let router = router();
        let en = "/api/v1/i18n/android?locale=en";
        let it = "/api/v1/i18n/android?locale=it";
        let mut etags = Vec::new();
        for (url, language, expected) in [(en, "en", EN), (it, "it", IT)] {
            let response = call(&router, Method::GET, url, &[]).await;
            assert_eq!(response.status(), StatusCode::OK);
            let headers = response.headers();
            assert_eq!(headers[header::CONTENT_TYPE], "application/json");
            assert_eq!(headers[header::CONTENT_LANGUAGE], language);
            assert_eq!(headers[header::CACHE_CONTROL], "public, no-cache");
            assert!(!headers.contains_key(header::SET_COOKIE));
            assert!(!headers.contains_key(header::WWW_AUTHENTICATE));
            let etag = headers[header::ETAG].to_str().unwrap().to_owned();
            assert!(etag.starts_with("\"sha256-") && etag.ends_with('"'));
            let body = to_bytes(response.into_body(), 65_536).await.unwrap();
            assert_eq!(body, expected);
            assert_eq!(
                serde_json::from_slice::<Value>(&body).unwrap()["locale"],
                language
            );

            let weak = format!("W/{etag}");
            for validators in [
                &[etag.as_str()][..],
                &["\"no,match\"", weak.as_str()],
                &["*"],
            ] {
                let response = call(&router, Method::GET, url, validators).await;
                assert_eq!(response.status(), StatusCode::NOT_MODIFIED);
                assert_eq!(response.headers()[header::ETAG], etag);
                assert_eq!(
                    response.headers()[header::CACHE_CONTROL],
                    "public, no-cache"
                );
                assert_eq!(response.headers()[header::CONTENT_LANGUAGE], language);
                assert!(to_bytes(response.into_body(), 0).await.unwrap().is_empty());
            }
            etags.push(etag);
        }
        assert_ne!(etags[0], etags[1]);
        assert_eq!(
            call(&router, Method::GET, it, &[&etags[0]]).await.status(),
            StatusCode::OK
        );
    }

    #[tokio::test]
    async fn exact_path_and_method_with_one_explicit_locale() {
        let router = router();
        for (suffix, status) in [
            ("", StatusCode::BAD_REQUEST),
            ("?locale=", StatusCode::BAD_REQUEST),
            ("?locale", StatusCode::BAD_REQUEST),
            ("?locale=en&locale=it", StatusCode::BAD_REQUEST),
            ("?locale=en&extra=it", StatusCode::BAD_REQUEST),
            ("?locale=en&", StatusCode::BAD_REQUEST),
            ("?locale=%iT", StatusCode::BAD_REQUEST),
            ("?locale=%FF", StatusCode::BAD_REQUEST),
            ("?locale=fr", StatusCode::NOT_FOUND),
            ("?locale=it-IT", StatusCode::NOT_FOUND),
            ("?locale=IT", StatusCode::NOT_FOUND),
            ("/?locale=it", StatusCode::NOT_FOUND),
        ] {
            let response = call(&router, Method::GET, &format!("{PATH}{suffix}"), &["*"]).await;
            assert_eq!(response.status(), status, "{suffix}");
            assert!(!response.headers().contains_key(header::ETAG));
            assert!(to_bytes(response.into_body(), 0).await.unwrap().is_empty());
        }
        let url = format!("{PATH}?locale=it");
        for method in [Method::POST, Method::HEAD, Method::OPTIONS] {
            let response = call(&router, method, &url, &[]).await;
            assert_eq!(response.status(), StatusCode::METHOD_NOT_ALLOWED);
            assert_eq!(response.headers()[header::ALLOW], "GET");
            assert!(!response.headers().contains_key(header::ETAG));
        }
    }

    #[tokio::test]
    async fn public_catalog_does_not_change_private_auth_or_caching() {
        let jwks = serde_json::from_str(include_str!("../smoke-jwks.json")).unwrap();
        let identity = Arc::new(CalciferOidc::new("https://issuer.example.test", jwks).unwrap());
        // Requests without authorization never use this pool. No fixture database required.
        let pool = PgPoolOptions::new().connect_lazy_with(PgConnectOptions::new());
        let router = app(identity.clone(), None).merge(api::router(identity, pool));
        assert_eq!(
            call(&router, Method::GET, "/api/v1/i18n/android?locale=it", &[])
                .await
                .status(),
            StatusCode::OK
        );
        for (method, path) in [
            (Method::GET, "/api/v1/time"),
            (Method::GET, "/api/v1/spaces"),
            (Method::POST, "/api/v1/account"),
        ] {
            let response = call(&router, method, path, &["*"]).await;
            assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
            assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
            assert_eq!(response.headers()[header::WWW_AUTHENTICATE], "Bearer");
            assert!(!response.headers().contains_key(header::ETAG));
        }
    }
}
