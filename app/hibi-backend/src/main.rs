use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode, Uri, header},
    response::{IntoResponse, Response},
    routing::get,
};
use chrono::{SecondsFormat, Utc};
use jsonwebtoken::{
    Algorithm, DecodingKey, Validation, decode, decode_header,
    jwk::{AlgorithmParameters, JwkSet, KeyAlgorithm, PublicKeyUse},
};
use serde::Deserialize;
use serde_json::json;
use std::{collections::HashMap, env, ffi::OsStr, fs::File, io::Read, net::Ipv4Addr, sync::Arc};

const AUDIENCE: &str = "hibi-api";
const CLIENT: &str = "hibi-android";
const SCOPE: &str = "hibi.time.read";
const PATH: &str = "/api/v1/time";

struct Trust {
    keys: HashMap<String, DecodingKey>,
    validation: Validation,
}

#[derive(Deserialize)]
struct Claims {
    client_id: String,
    aud: Vec<String>,
    sub: String,
    iat: u64,
    #[serde(default)]
    scope: String,
}

impl Trust {
    fn new(issuer: &str, jwks: JwkSet) -> Result<Self, &'static str> {
        let mut keys = HashMap::new();
        for key in jwks.keys {
            if !matches!(&key.algorithm, AlgorithmParameters::RSA(_))
                || key
                    .common
                    .key_algorithm
                    .is_some_and(|alg| alg != KeyAlgorithm::RS256)
                || key
                    .common
                    .public_key_use
                    .as_ref()
                    .is_some_and(|use_| *use_ != PublicKeyUse::Signature)
            {
                continue;
            }
            let kid = key
                .common
                .key_id
                .as_ref()
                .filter(|kid| !kid.is_empty())
                .ok_or("missing signing key ID")?;
            let decoder = DecodingKey::from_jwk(&key).map_err(|_| "invalid RSA signing key")?;
            if keys.insert(kid.clone(), decoder).is_some() {
                return Err("duplicate signing key ID");
            }
        }
        if keys.is_empty() {
            return Err("no trusted RS256 signing keys");
        }
        let mut validation = Validation::new(Algorithm::RS256);
        validation.set_issuer(&[issuer]);
        validation.set_audience(&[AUDIENCE]);
        validation.set_required_spec_claims(&["exp", "nbf", "iss", "aud", "sub"]);
        validation.validate_nbf = true;
        validation.leeway = 0;
        validation.reject_tokens_expiring_in_less_than = 1;
        Ok(Self { keys, validation })
    }

    fn check(&self, headers: &HeaderMap) -> Option<Claims> {
        let mut values = headers.get_all(header::AUTHORIZATION).iter();
        let (scheme, jwt) = values.next()?.to_str().ok()?.split_once(' ')?;
        if values.next().is_some() || !scheme.eq_ignore_ascii_case("Bearer") {
            return None;
        }
        let header = decode_header(jwt).ok()?;
        if header.alg != Algorithm::RS256 || header.typ.as_deref() != Some("at+jwt") {
            return None;
        }
        let key = self.keys.get(header.kid.as_ref()?)?;
        let claims = decode::<Claims>(jwt, key, &self.validation).ok()?.claims;
        (claims.client_id == CLIENT
            && claims.aud == [AUDIENCE]
            && !claims.sub.is_empty()
            && claims.iat <= jsonwebtoken::get_current_timestamp())
        .then_some(claims)
    }
}

async fn time(State(trust): State<Arc<Trust>>, headers: HeaderMap) -> Response {
    let mut response = match trust.check(&headers) {
        None => (
            StatusCode::UNAUTHORIZED,
            [(header::WWW_AUTHENTICATE, "Bearer")],
            Json(json!({"error": "unauthorized"})),
        )
            .into_response(),
        Some(claims)
            if !claims
                .scope
                .split_ascii_whitespace()
                .any(|scope| scope == SCOPE) =>
        {
            (
                StatusCode::FORBIDDEN,
                Json(json!({"error": "insufficient_scope"})),
            )
                .into_response()
        }
        Some(_) => {
            Json(json!({"timestamp": Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true)}))
                .into_response()
        }
    };
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, "no-store".parse().unwrap());
    response
}

fn app(trust: Trust) -> Router {
    Router::new()
        .route(PATH, get(time))
        // For local probes only; the public ingress forwards the time route alone.
        .route("/healthz", get(|| async { StatusCode::NO_CONTENT }))
        .with_state(Arc::new(trust))
}

fn bind_addr(configured: Option<&OsStr>) -> Result<Ipv4Addr, &'static str> {
    match configured {
        None => Ok(Ipv4Addr::LOCALHOST),
        Some(value) => value
            .to_str()
            .and_then(|value| value.parse().ok())
            .ok_or("HIBI_BIND_ADDR must be an IPv4 address"),
    }
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let issuer = env::var("HIBI_ISSUER")?;
    let uri: Uri = issuer.parse().map_err(|_| "invalid issuer URL")?;
    if uri.scheme_str() != Some("https") || uri.host().is_none() || uri.query().is_some() {
        return Err("expected HTTPS issuer URL".into());
    }
    // Mount a trusted public issuer JWKS; never follow a token-supplied URL.
    let mut input = Vec::new();
    File::open(env::var_os("HIBI_JWKS_FILE").ok_or("missing HIBI_JWKS_FILE")?)?
        .take(65_537)
        .read_to_end(&mut input)?;
    if input.len() > 65_536 {
        return Err("JWKS exceeds size limit".into());
    }
    let jwks = serde_json::from_slice(&input).map_err(|_| "invalid JWKS document")?;
    let port: u16 = env::var("HIBI_PORT")
        .unwrap_or_else(|_| "8081".into())
        .parse()?;
    let router = app(Trust::new(&issuer, jwks)?);
    let bind = bind_addr(env::var_os("HIBI_BIND_ADDR").as_deref())?;
    let listener = tokio::net::TcpListener::bind((bind, port)).await?;
    axum::serve(listener, router).await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{
        body::{Body, to_bytes},
        http::Request,
    };
    use jsonwebtoken::{EncodingKey, Header, encode, jwk::Jwk};
    use serde_json::Value;
    use std::process::Command;
    use tower::ServiceExt;

    const ISSUER: &str = "https://issuer.example.test";

    fn key() -> EncodingKey {
        let result = Command::new("openssl")
            .args([
                "genpkey",
                "-algorithm",
                "RSA",
                "-pkeyopt",
                "rsa_keygen_bits:2048",
            ])
            .output()
            .unwrap();
        assert!(result.status.success());
        EncodingKey::from_rsa_pem(&result.stdout).unwrap()
    }

    async fn request(router: &Router, jwt: Option<String>, status: StatusCode) -> Value {
        let mut request = Request::builder().uri(PATH);
        if let Some(jwt) = jwt {
            request = request.header(header::AUTHORIZATION, format!("Bearer {jwt}"));
        }
        let response = router
            .clone()
            .oneshot(request.body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), status);
        let body: Value =
            serde_json::from_slice(&to_bytes(response.into_body(), 1024).await.unwrap()).unwrap();
        if status != StatusCode::OK {
            assert!(body.get("timestamp").is_none());
        }
        body
    }

    #[test]
    fn bind_is_loopback_unless_an_ipv4_address_is_configured() {
        assert_eq!(bind_addr(None), Ok(Ipv4Addr::LOCALHOST));
        assert_eq!(
            bind_addr(Some("0.0.0.0".as_ref())),
            Ok(Ipv4Addr::UNSPECIFIED)
        );
        for address in ["", "localhost", "::", "127.0.0.1:8081"] {
            assert!(bind_addr(Some(address.as_ref())).is_err());
        }
    }

    #[tokio::test]
    async fn health_is_empty_and_does_not_require_a_token() {
        let jwks = serde_json::from_str(include_str!("../smoke-jwks.json")).unwrap();
        let response = app(Trust::new(ISSUER, jwks).unwrap())
            .oneshot(Request::get("/healthz").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::NO_CONTENT);
        assert!(
            to_bytes(response.into_body(), 1024)
                .await
                .unwrap()
                .is_empty()
        );
    }

    #[tokio::test]
    async fn time_requires_hibi_access_token_and_scope() {
        let signing = key();
        let other = key();
        let mut jwk = Jwk::from_encoding_key(&signing, Algorithm::RS256).unwrap();
        jwk.common.key_id = Some("fixture".into());
        let router = app(Trust::new(ISSUER, JwkSet { keys: vec![jwk] }).unwrap());
        let mut header = Header::new(Algorithm::RS256);
        header.kid = Some("fixture".into());
        header.typ = Some("at+jwt".into());
        let now = jsonwebtoken::get_current_timestamp();
        let valid = json!({"iss":ISSUER,"aud":[AUDIENCE],"sub":"fixture", "client_id":CLIENT,
            "iat":now,"nbf":now,"exp":now+60,"scope":SCOPE});
        let body = request(
            &router,
            Some(encode(&header, &valid, &signing).unwrap()),
            StatusCode::OK,
        )
        .await;
        let value = body["timestamp"].as_str().unwrap();
        assert!(value.ends_with('Z'));
        let time = chrono::DateTime::parse_from_rfc3339(value).unwrap();
        assert!(Utc::now().timestamp().abs_diff(time.timestamp()) <= 2);
        request(&router, None, StatusCode::UNAUTHORIZED).await;
        for (claim, bad) in [
            ("iss", json!("https://other.example.test")),
            ("aud", json!(["elsewhere"])),
            ("aud", json!([AUDIENCE, "elsewhere"])),
            ("client_id", json!("another-app")),
            ("exp", json!(now - 1)),
            ("nbf", json!(now + 600)),
            ("iat", json!(now + 600)),
        ] {
            let mut claims = valid.clone();
            claims[claim] = bad;
            request(
                &router,
                Some(encode(&header, &claims, &signing).unwrap()),
                StatusCode::UNAUTHORIZED,
            )
            .await;
        }
        request(
            &router,
            Some(encode(&header, &valid, &other).unwrap()),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        let mut id_header = header.clone();
        id_header.typ = Some("JWT".into());
        request(
            &router,
            Some(encode(&id_header, &valid, &signing).unwrap()),
            StatusCode::UNAUTHORIZED,
        )
        .await;
        for scope in [None, Some("other hibi.time.read.write")] {
            let mut claims = valid.clone();
            if let Some(scope) = scope {
                claims["scope"] = json!(scope);
            } else {
                claims.as_object_mut().unwrap().remove("scope");
            }
            request(
                &router,
                Some(encode(&header, &claims, &signing).unwrap()),
                StatusCode::FORBIDDEN,
            )
            .await;
        }
    }
}
