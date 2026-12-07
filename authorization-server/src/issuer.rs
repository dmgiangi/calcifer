//! Issuer metadata and machine-token issuance.

use crate::{
    config::{Client, Config},
    forward_auth,
    interactive::{AuthorizationStore, Redemption},
    keys::token_times,
    state::{StateStore, Unavailable, unavailable},
};
use axum::{
    Form, Json, Router,
    extract::{DefaultBodyLimit, State, rejection::FormRejection},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use percent_encoding::percent_decode_str;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{collections::BTreeSet, sync::Arc};
use subtle::ConstantTimeEq;

struct IssuerState {
    config: Arc<Config>,
    store: Option<Arc<StateStore>>,
}

pub fn machine_router(config: Arc<Config>) -> Router {
    issuer_router(config, None)
}

pub fn issuer_router(config: Arc<Config>, store: Option<Arc<StateStore>>) -> Router {
    Router::new()
        .route("/.well-known/openid-configuration", get(oidc_discovery))
        .route("/oauth2/jwks", get(jwks))
        .route(
            forward_auth::PATH,
            get(
                |State(state): State<Arc<IssuerState>>, headers: HeaderMap| async move {
                    forward_auth::authenticate(&state.config, &headers)
                },
            ),
        )
        .route(
            "/oauth2/token",
            post(token_endpoint).layer(DefaultBodyLimit::max(16 * 1024)),
        )
        .with_state(Arc::new(IssuerState { config, store }))
}

async fn oidc_discovery(State(state): State<Arc<IssuerState>>) -> Json<Value> {
    let config = &state.config;
    let issuer = &config.issuer;
    let grants: BTreeSet<_> = config
        .clients
        .values()
        .flat_map(|c| &c.grant_types)
        .collect();
    let scopes: BTreeSet<_> = config.clients.values().flat_map(|c| &c.scopes).collect();
    Json(json!({
        "issuer": issuer,
        "authorization_endpoint": format!("{issuer}/oauth2/authorize"),
        "token_endpoint": format!("{issuer}/oauth2/token"),
        "jwks_uri": format!("{issuer}/oauth2/jwks"),
        "userinfo_endpoint": format!("{issuer}/userinfo"),
        "response_types_supported": ["code"],
        "grant_types_supported": grants,
        "scopes_supported": scopes,
        "subject_types_supported": ["public"],
        "id_token_signing_alg_values_supported": ["RS256"],
        "token_endpoint_auth_methods_supported": ["client_secret_basic", "client_secret_post", "none"],
        "code_challenge_methods_supported": ["S256"],
    }))
}

async fn jwks(State(state): State<Arc<IssuerState>>) -> Json<jsonwebtoken::jwk::JwkSet> {
    Json(state.config.signing_key.jwks())
}

#[derive(Deserialize)]
struct TokenRequest {
    grant_type: String,
    client_id: Option<String>,
    client_secret: Option<String>,
    scope: Option<String>,
    code: Option<String>,
    redirect_uri: Option<String>,
    code_verifier: Option<String>,
    refresh_token: Option<String>,
}

async fn token_endpoint(
    State(state): State<Arc<IssuerState>>,
    headers: HeaderMap,
    form: Result<Form<TokenRequest>, FormRejection>,
) -> Response {
    let route = if let Some(store) = &state.store {
        let Ok(route) = store.route().await else {
            return unavailable();
        };
        Some(route)
    } else {
        None
    };
    let invalid_request = || oauth_error(StatusCode::BAD_REQUEST, "invalid_request", false);
    let Ok(Form(form)) = form else {
        return invalid_request();
    };
    let mut auth = headers.get_all(header::AUTHORIZATION).iter();
    let authorization = auth.next();
    if auth.next().is_some()
        || authorization.is_some() && (form.client_id.is_some() || form.client_secret.is_some())
    {
        return invalid_request();
    }
    let invalid_client = || {
        oauth_error(
            StatusCode::UNAUTHORIZED,
            "invalid_client",
            authorization.is_some(),
        )
    };
    let (id, secret, method) = if let Some(header) = authorization {
        let Some((id, secret)) = header.to_str().ok().and_then(basic_credentials) else {
            return invalid_client();
        };
        (id, Some(secret), ClientAuthentication::Basic)
    } else if let Some(id) = form.client_id {
        if let Some(secret) = form.client_secret {
            (id, Some(secret), ClientAuthentication::Post)
        } else {
            (id, None, ClientAuthentication::None)
        }
    } else {
        return invalid_client();
    };

    let config = &state.config;
    let authenticated = authenticate_client(config, &id, secret.as_deref(), method);
    let Ok(client) = authenticated else {
        return invalid_client();
    };
    let result = match (form.grant_type.as_str(), route.as_ref()) {
        ("client_credentials", _) => {
            machine_token(config, client, form.scope.as_deref()).map(oauth_success)
        }
        ("authorization_code", Some(route)) => {
            if !client.grant_types.contains("authorization_code") {
                Err(TokenError::UnauthorizedClient)
            } else {
                let (Some(code), Some(redirect)) =
                    (form.code.as_deref(), form.redirect_uri.as_deref())
                else {
                    return invalid_request();
                };
                AuthorizationStore(route)
                    .exchange(
                        config,
                        client,
                        Redemption {
                            code,
                            redirect,
                            verifier: form.code_verifier.as_deref(),
                        },
                    )
                    .await
                    .map(oauth_success)
            }
        }
        ("refresh_token", Some(route)) if config.clients.values().any(Client::enables_refresh) => {
            let Some(token) = form
                .refresh_token
                .as_deref()
                .filter(|value| !value.is_empty())
            else {
                return invalid_request();
            };
            AuthorizationStore(route)
                .refresh(config, client, token, form.scope.as_deref())
                .await
                .map(oauth_success)
        }
        _ => return oauth_error(StatusCode::BAD_REQUEST, "unsupported_grant_type", false),
    };
    match result {
        Ok(response) => response,
        Err(TokenError::InvalidClient) => invalid_client(),
        Err(TokenError::InvalidGrant) => {
            oauth_error(StatusCode::BAD_REQUEST, "invalid_grant", false)
        }
        Err(TokenError::UnauthorizedClient) => {
            oauth_error(StatusCode::BAD_REQUEST, "unauthorized_client", false)
        }
        Err(TokenError::InvalidScope) => {
            oauth_error(StatusCode::BAD_REQUEST, "invalid_scope", false)
        }
        Err(TokenError::Unavailable) => unavailable(),
        Err(TokenError::ServerError) => {
            oauth_error(StatusCode::INTERNAL_SERVER_ERROR, "server_error", false)
        }
    }
}

fn oauth_success<T: Serialize>(token: T) -> Response {
    (
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::PRAGMA, "no-cache"),
        ],
        Json(token),
    )
        .into_response()
}

fn oauth_error(status: StatusCode, error: &str, basic: bool) -> Response {
    let mut response = (
        status,
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::PRAGMA, "no-cache"),
        ],
        Json(json!({"error": error})),
    )
        .into_response();
    if basic {
        response.headers_mut().insert(
            header::WWW_AUTHENTICATE,
            header::HeaderValue::from_static("Basic realm=\"oauth2/token\""),
        );
    }
    response
}

fn basic_credentials(header: &str) -> Option<(String, String)> {
    let (scheme, encoded) = header.split_once(' ')?;
    if !scheme.eq_ignore_ascii_case("Basic") {
        return None;
    }
    let decoded = String::from_utf8(STANDARD.decode(encoded.trim_start_matches(' ')).ok()?).ok()?;
    let (id, secret) = decoded.split_once(':')?;
    Some((decode_credential(id)?, decode_credential(secret)?))
}

fn decode_credential(value: &str) -> Option<String> {
    let mut escapes = value.split('%');
    escapes.next();
    if escapes.any(|escape| {
        escape
            .as_bytes()
            .get(..2)
            .is_none_or(|bytes| !bytes.iter().all(u8::is_ascii_hexdigit))
    }) {
        return None;
    }
    // RFC 6749 §2.3.1 form-encodes each credential before Basic encoding.
    percent_decode_str(&value.replace('+', " "))
        .decode_utf8()
        .ok()
        .map(|v| v.into_owned())
}

#[derive(Debug, Eq, PartialEq)]
pub enum TokenError {
    InvalidClient,
    UnauthorizedClient,
    InvalidScope,
    InvalidGrant,
    ServerError,
    Unavailable,
}

impl From<Unavailable> for TokenError {
    fn from(_: Unavailable) -> Self {
        Self::Unavailable
    }
}

#[derive(Serialize)]
pub struct MachineToken {
    pub access_token: String,
    pub token_type: &'static str,
    pub expires_in: u64,
    pub scope: String,
}

#[derive(Serialize)]
struct MachineClaims<'a> {
    iss: &'a str,
    sub: &'a str,
    aud: [&'a str; 1],
    roles: [&'static str; 1],
    scope: BTreeSet<&'a str>,
    iat: u64,
    nbf: u64,
    exp: u64,
    jti: String,
}

#[derive(Clone, Copy)]
pub enum ClientAuthentication {
    Basic,
    Post,
    None,
}

impl ClientAuthentication {
    fn metadata(self) -> &'static str {
        match self {
            Self::Basic => "client_secret_basic",
            Self::Post => "client_secret_post",
            Self::None => "none",
        }
    }
}

fn authenticate_client<'a>(
    config: &'a Config,
    client_id: &str,
    secret: Option<&str>,
    method: ClientAuthentication,
) -> Result<&'a Client, TokenError> {
    let client = config
        .clients
        .get(client_id)
        .ok_or(TokenError::InvalidClient)?;
    let credentials_match = match (client.secret.as_deref(), secret, method) {
        (None, None, ClientAuthentication::None) => true,
        (Some(expected), Some(provided), _) => {
            bool::from(expected.as_bytes().ct_eq(provided.as_bytes()))
        }
        _ => false,
    };
    if !client.authentication_methods.contains(method.metadata()) || !credentials_match {
        return Err(TokenError::InvalidClient);
    }
    Ok(client)
}

fn machine_token(
    config: &Config,
    client: &Client,
    scope: Option<&str>,
) -> Result<MachineToken, TokenError> {
    if !client.grant_types.contains("client_credentials") {
        return Err(TokenError::UnauthorizedClient);
    }
    let scopes: BTreeSet<&str> = if let Some(scope) = scope {
        let scopes: BTreeSet<_> = scope.split(' ').collect();
        if scopes.iter().any(|scope| !client.scopes.contains(*scope)) {
            return Err(TokenError::InvalidScope);
        }
        scopes
    } else {
        client.scopes.iter().map(String::as_str).collect()
    };
    let scope = scopes.iter().copied().collect::<Vec<_>>().join(" ");
    let aud = client.effective_audience();
    let ttl = client.token_ttl(config.state.access_token_ttl);
    let (iat, exp) = token_times(ttl).ok_or(TokenError::ServerError)?;
    let mut random = [0; 16];
    getrandom::fill(&mut random).map_err(|_| TokenError::ServerError)?;
    let claims = MachineClaims {
        iss: &config.issuer,
        sub: &client.id,
        aud: [aud],
        roles: ["service"],
        scope: scopes,
        iat,
        nbf: iat,
        exp,
        jti: format!("{:032x}", u128::from_be_bytes(random)),
    };
    let access_token = config
        .signing_key
        .sign(&claims)
        .map_err(|_| TokenError::ServerError)?;
    Ok(MachineToken {
        access_token,
        token_type: "Bearer",
        expires_in: exp - iat,
        scope,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::tests::{CATALOG, fixture};

    #[test]
    fn basic_credentials_decode_form_encoding_and_reject_malformed_input() {
        let value = STANDARD.encode("service%3Aid:fixture%2Bsecret+word");
        assert_eq!(
            basic_credentials(&format!("Basic {value}")),
            Some(("service:id".into(), "fixture+secret word".into()))
        );
        let invalid = STANDARD.encode("service:bad%FF");
        assert!(basic_credentials(&format!("Basic {invalid}")).is_none());
        assert!(basic_credentials("Basic invalid-").is_none());
    }

    #[test]
    fn issues_only_scoped_machine_tokens_for_allowed_clients() {
        let config = fixture(CATALOG, &[]).unwrap();
        let issue = |id, credential, method, scope| {
            authenticate_client(&config, id, Some(credential), method)
                .and_then(|client| machine_token(&config, client, scope))
        };
        let machine = issue(
            "grafana-api",
            "fixture-machine",
            ClientAuthentication::Basic,
            Some("grafana.api"),
        )
        .unwrap();
        let verified: Value = config
            .signing_key
            .verify(&machine.access_token, &config.issuer, "grafana")
            .unwrap();
        assert_eq!(verified["sub"], "grafana-api");
        assert_eq!(verified["roles"], json!(["service"]));
        assert_eq!(verified["scope"], json!(["grafana.api"]));
        assert_eq!(machine.expires_in, 300);
        let second = issue(
            "grafana-api",
            "fixture-machine",
            ClientAuthentication::Basic,
            None,
        )
        .unwrap();
        let claims: Value = config
            .signing_key
            .verify(&second.access_token, &config.issuer, "grafana")
            .unwrap();
        assert_ne!(verified["jti"], claims["jti"]);
        assert_eq!(
            issue(
                "grafana-api",
                "wrong",
                ClientAuthentication::Basic,
                Some("grafana.api")
            )
            .err(),
            Some(TokenError::InvalidClient)
        );
        assert_eq!(
            issue(
                "grafana-api",
                "fixture-machine",
                ClientAuthentication::Post,
                Some("grafana.api")
            )
            .err(),
            Some(TokenError::InvalidClient)
        );
        assert_eq!(
            issue(
                "grafana-api",
                "fixture-machine",
                ClientAuthentication::Basic,
                Some("openid")
            )
            .err(),
            Some(TokenError::InvalidScope)
        );
        assert_eq!(
            issue("app", "fixture-app", ClientAuthentication::Post, None).err(),
            Some(TokenError::UnauthorizedClient)
        );
    }
}
