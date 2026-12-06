//! Grafana machine authentication for Traefik. The ingress still owns the trusted-header boundary.

use crate::config::Config;
use axum::{
    http::{HeaderMap, HeaderName, HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use jsonwebtoken::errors::ErrorKind;
use serde_json::Value;

pub(crate) const PATH: &str = "/internal/traefik/forward-auth";
const API_SCOPE: &str = "grafana.api";

pub(crate) fn authenticate(config: &Config, headers: &HeaderMap) -> Response {
    let response = decision(config, headers);
    let outcome = match response.status() {
        StatusCode::NO_CONTENT if response.headers().contains_key("x-webauth-user") => {
            "machine_token"
        }
        StatusCode::NO_CONTENT => "browser_session",
        StatusCode::UNAUTHORIZED => "invalid_token",
        StatusCode::FORBIDDEN => "forbidden",
        _ => "unavailable",
    };
    eprintln!(
        "{}",
        serde_json::json!({"event":"forward_auth_outcome","outcome":outcome})
    );
    response
}

fn decision(config: &Config, headers: &HeaderMap) -> Response {
    let mut auth = headers.get_all(header::AUTHORIZATION).iter();
    let supplied = auth.next();
    if auth.next().is_some() {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let Some(supplied) = supplied else {
        return StatusCode::NO_CONTENT.into_response();
    };
    let Ok(value) = supplied.to_str() else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    if value.trim().is_empty() {
        return StatusCode::NO_CONTENT.into_response();
    }
    let Some(token) = value.strip_prefix("Bearer ") else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    let Some(client) = config.clients.get(&config.grafana_api_client_id) else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    let claims: Value =
        match config
            .signing_key
            .verify(token, &config.issuer, client.effective_audience())
        {
            Ok(claims) => claims,
            Err(error) => {
                return match error.kind() {
                    ErrorKind::InvalidAudience | ErrorKind::InvalidIssuer => StatusCode::FORBIDDEN,
                    ErrorKind::MissingRequiredClaim(name) if name == "aud" || name == "sub" => {
                        StatusCode::FORBIDDEN
                    }
                    _ => StatusCode::UNAUTHORIZED,
                }
                .into_response();
            }
        };
    let scope = match &claims["scope"] {
        Value::String(scopes) => scopes
            .split_ascii_whitespace()
            .any(|scope| scope == API_SCOPE),
        Value::Array(scopes) => scopes.iter().any(|scope| scope.as_str() == Some(API_SCOPE)),
        _ => false,
    };
    if !scope || claims["sub"].as_str() != Some(&client.id) {
        return StatusCode::FORBIDDEN.into_response();
    }
    let Ok(user) = HeaderValue::from_str(&format!("service:{}", client.id)) else {
        return StatusCode::FORBIDDEN.into_response();
    };
    (
        StatusCode::NO_CONTENT,
        [
            (HeaderName::from_static("x-webauth-user"), user),
            (
                HeaderName::from_static("x-webauth-role"),
                HeaderValue::from_static("Admin"),
            ),
        ],
    )
        .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::tests::{CATALOG, fixture};
    use serde_json::json;

    #[test]
    fn enforces_machine_identity_and_whole_scope_before_setting_headers() {
        let config = fixture(CATALOG, &[]).unwrap();
        let mut headers = HeaderMap::new();
        headers.insert("x-webauth-user", HeaderValue::from_static("untrusted"));
        let browser = authenticate(&config, &headers);
        assert_eq!(browser.status(), StatusCode::NO_CONTENT);
        assert!(!browser.headers().contains_key("x-webauth-user"));
        for (subject, audience, scope, expected) in [
            (
                "grafana-api",
                "grafana",
                json!("grafana.api"),
                StatusCode::NO_CONTENT,
            ),
            (
                "grafana-api",
                "grafana",
                json!(["grafana.api"]),
                StatusCode::NO_CONTENT,
            ),
            (
                "grafana-api",
                "grafana",
                json!("not-grafana.api"),
                StatusCode::FORBIDDEN,
            ),
            (
                "other-client",
                "grafana",
                json!("grafana.api"),
                StatusCode::FORBIDDEN,
            ),
            (
                "grafana-api",
                "other",
                json!("grafana.api"),
                StatusCode::FORBIDDEN,
            ),
        ] {
            let token = config
                .signing_key
                .sign(&json!({"iss":config.issuer, "sub":subject,"aud":audience,
                "exp": jsonwebtoken::get_current_timestamp() + 120, "scope":scope}))
                .unwrap();
            headers.insert(
                header::AUTHORIZATION,
                HeaderValue::from_str(&format!("Bearer {token}")).unwrap(),
            );
            let result = authenticate(&config, &headers);
            assert_eq!(result.status(), expected);
            assert_eq!(
                result
                    .headers()
                    .get("x-webauth-user")
                    .map(|v| v.to_str().unwrap()),
                (expected == StatusCode::NO_CONTENT).then_some("service:grafana-api")
            );
        }
        headers.insert(
            header::AUTHORIZATION,
            HeaderValue::from_static("Bearer invalid"),
        );
        assert_eq!(
            authenticate(&config, &headers).status(),
            StatusCode::UNAUTHORIZED
        );
    }
}
