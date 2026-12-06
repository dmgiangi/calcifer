//! Central login and logout routes.

use crate::{
    browser_sessions::{BrowserSessions, Method, Principal, SessionUnavailable},
    config::Config,
    google::{CALLBACK, Google, GoogleError},
    interactive::{AuthorizationStore, CodeGrant, authorized_user, requires_google},
    state::{Route, StateStore, unavailable, valid_id},
};
use argon2::PasswordVerifier;
use axum::{
    Extension, Form, Json, Router,
    extract::{
        DefaultBodyLimit, OriginalUri, Query, Request, State,
        rejection::{FormRejection, QueryRejection},
    },
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::json;
use std::{collections::BTreeSet, sync::Arc};
use tokio::sync::Semaphore;

const COOKIE: &str = "CALCIFER_AUTH_RUST";
const STATIC_LOGIN: &str = include_str!("../../src/main/resources/static/login.html");
const STATIC_SESSION: &str = include_str!("../../src/main/resources/static/session.html");
const STATIC_CSS: &str = include_str!("../../src/main/resources/static/login.css");
const STATIC_LOGIN_JS: &str = include_str!("../../src/main/resources/static/login.js");
const STATIC_SESSION_JS: &str = include_str!("../../src/main/resources/static/session.js");
const STATIC_GOOGLE_LOGO: &str = include_str!("../../src/main/resources/static/google-mark.svg");

struct Browser {
    config: Arc<Config>,
    google: Google,
    password_budget: Arc<Semaphore>,
}

type LoginResponse = Result<Response, LoginError>;

pub fn browser_router(
    config: Arc<Config>,
    store: Arc<StateStore>,
    fixture_port: Option<u16>,
) -> Result<Router, &'static str> {
    let state = Arc::new(Browser {
        config,
        google: Google::new(fixture_port)?,
        password_budget: Arc::new(Semaphore::new(1)),
    });
    Ok(Router::new()
        .route("/", get(root))
        .route(
            "/login",
            get(login_form)
                .post(password_login)
                .layer(DefaultBodyLimit::max(16 * 1024)),
        )
        .route("/login/csrf", get(csrf))
        .route("/session", get(session_page))
        .route(
            "/logout",
            post(logout).layer(DefaultBodyLimit::max(16 * 1024)),
        )
        .route("/oauth2/authorization/google", get(google_start))
        .route(CALLBACK, get(google_callback))
        .route("/oauth2/authorize", get(authorize))
        .route("/userinfo", get(userinfo).post(userinfo))
        .route_layer(middleware::from_fn_with_state(store, bind_route))
        .route("/login/config", get(login_config))
        .route(
            "/login.css",
            get(|| async { resource("text/css; charset=utf-8", STATIC_CSS) }),
        )
        .route(
            "/login.js",
            get(|| async { resource("text/javascript; charset=utf-8", STATIC_LOGIN_JS) }),
        )
        .route(
            "/session.js",
            get(|| async { resource("text/javascript; charset=utf-8", STATIC_SESSION_JS) }),
        )
        .route(
            "/google-mark.svg",
            get(|| async { resource("image/svg+xml", STATIC_GOOGLE_LOGO) }),
        )
        .with_state(state))
}

async fn bind_route(
    State(store): State<Arc<StateStore>>,
    mut request: Request,
    next: Next,
) -> Response {
    let Ok(route) = store.route().await else {
        return unavailable();
    };
    if route.is_isolated()
        && matches!(
            request.uri().path(),
            "/oauth2/authorization/google" | CALLBACK
        )
    {
        return unavailable();
    }
    request.extensions_mut().insert(Arc::new(route));
    next.run(request).await
}

#[derive(Clone, Copy)]
enum LoginError {
    BadRequest,
    Forbidden,
    Unavailable,
    PasswordBusy,
}

impl IntoResponse for LoginError {
    fn into_response(self) -> Response {
        let status = match self {
            Self::BadRequest => StatusCode::BAD_REQUEST,
            Self::Forbidden => StatusCode::FORBIDDEN,
            Self::Unavailable => return no_store(unavailable()),
            Self::PasswordBusy => StatusCode::TOO_MANY_REQUESTS,
        };
        no_store(status.into_response())
    }
}

impl From<SessionUnavailable> for LoginError {
    fn from(_: SessionUnavailable) -> Self {
        Self::Unavailable
    }
}

impl From<GoogleError> for LoginError {
    fn from(error: GoogleError) -> Self {
        match error {
            GoogleError::Unavailable => Self::Unavailable,
            GoogleError::Denied => Self::Forbidden,
        }
    }
}

fn no_store(mut response: Response) -> Response {
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response.headers_mut().insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    response
}

fn resource(content_type: &'static str, content: &'static str) -> Response {
    (
        [
            (header::CONTENT_TYPE, content_type),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
        ],
        content,
    )
        .into_response()
}

fn redirect(target: &str) -> LoginResponse {
    let location = HeaderValue::from_str(target).map_err(|_| LoginError::Unavailable)?;
    Ok(no_store(
        (StatusCode::FOUND, [(header::LOCATION, location)]).into_response(),
    ))
}

fn session_id(headers: &HeaderMap) -> Option<&str> {
    let mut ids = headers
        .get_all(header::COOKIE)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|line| line.split(';'))
        .filter_map(|part| part.trim().split_once('='))
        .filter(|(name, _)| *name == COOKIE)
        .map(|(_, value)| value);
    ids.next().filter(|id| ids.next().is_none() && valid_id(id))
}

fn set_cookie(state: &Browser, mut response: Response, value: Option<&str>) -> LoginResponse {
    let secure = if state.config.issuer.starts_with("https://") {
        "; Secure"
    } else {
        ""
    };
    let (value, expire) = value.map_or(("", "; Max-Age=0"), |id| (id, ""));
    let cookie = HeaderValue::from_str(&format!(
        "{COOKIE}={value}; Path=/; HttpOnly; SameSite=Lax{secure}{expire}"
    ))
    .map_err(|_| LoginError::Unavailable)?;
    response.headers_mut().insert(header::SET_COOKIE, cookie);
    Ok(response)
}

async fn logged_in(
    state: &Browser,
    route: &Route,
    headers: &HeaderMap,
) -> Result<bool, LoginError> {
    Ok(BrowserSessions(route)
        .get(session_id(headers))
        .await?
        .is_some_and(|principal| {
            state.config.users.values().any(|user| {
                user.canonical_subject == principal.subject
                    && user
                        .authentication_methods
                        .contains(principal.method.name())
            })
        }))
}

async fn root(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
) -> LoginResponse {
    redirect(if logged_in(&state, &route, &headers).await? {
        "/session"
    } else {
        "/login"
    })
}

async fn login_form(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
) -> LoginResponse {
    if logged_in(&state, &route, &headers).await? {
        redirect("/session")
    } else {
        Ok(no_store(resource("text/html; charset=utf-8", STATIC_LOGIN)))
    }
}

async fn session_page(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
) -> LoginResponse {
    if !logged_in(&state, &route, &headers).await? {
        redirect("/login")
    } else {
        Ok(no_store(resource(
            "text/html; charset=utf-8",
            STATIC_SESSION,
        )))
    }
}

async fn login_config(State(state): State<Arc<Browser>>) -> Response {
    no_store(Json(json!({"passwordEnabled":state.config.local_login.is_some()})).into_response())
}

async fn csrf(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
) -> LoginResponse {
    let (id, token) = BrowserSessions(&route).csrf(session_id(&headers)).await?;
    let payload =
        Json(json!({"parameterName":"_csrf", "headerName":"X-CSRF-TOKEN", "token":token}));
    set_cookie(&state, no_store(payload.into_response()), Some(&id))
}

#[derive(Deserialize)]
struct PasswordForm {
    username: String,
    password: String,
    #[serde(default, rename = "_csrf")]
    csrf: String,
}

async fn password_login(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
    form: Result<Form<PasswordForm>, FormRejection>,
) -> LoginResponse {
    let Form(form) = form.map_err(|_| LoginError::BadRequest)?;
    let id = session_id(&headers).ok_or(LoginError::Forbidden)?;
    if !BrowserSessions(&route).valid_csrf(id, &form.csrf).await? {
        return Err(LoginError::Forbidden);
    }
    let local = state
        .config
        .local_login
        .as_ref()
        .ok_or(LoginError::Forbidden)?;
    let correct_user = local.username.eq_ignore_ascii_case(&form.username);
    let user = state
        .config
        .users
        .values()
        .find(|user| {
            user.email.eq_ignore_ascii_case(&local.username)
                && user
                    .authentication_methods
                    .contains(Method::Password.name())
        })
        .ok_or(LoginError::Forbidden)?;
    let principal = Principal {
        subject: user.canonical_subject.clone(),
        method: Method::Password,
        auth_time: jsonwebtoken::get_current_timestamp(),
    };
    let work = Arc::clone(&state);
    let permit = Arc::clone(&state.password_budget)
        .try_acquire_owned()
        .map_err(|_| LoginError::PasswordBusy)?;
    let result = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        let local = work
            .config
            .local_login
            .as_ref()
            .ok_or(LoginError::Forbidden)?;
        Ok::<bool, LoginError>(verify_password(&local.password_hash, &form.password))
    })
    .await
    .map_err(|_| LoginError::Unavailable)??;
    if !result || !correct_user {
        audit_login(Method::Password, false);
        return redirect("/login?error");
    }
    finish_login(&state, &route, id, principal).await
}

fn verify_password(configured_hash: &str, password: &str) -> bool {
    let (_, hash) = configured_hash
        .split_once('}')
        .unwrap_or(("", configured_hash));
    if hash.starts_with("$argon2id$") {
        argon2::Argon2::default()
            .verify_password(password.as_bytes(), hash)
            .is_ok()
    } else {
        bcrypt::non_truncating_verify(password, hash).unwrap_or(false)
    }
}

async fn finish_login(
    state: &Browser,
    route: &Route,
    old_id: &str,
    principal: Principal,
) -> LoginResponse {
    let method = principal.method;
    let (new_id, target) = BrowserSessions(route)
        .authenticate(old_id, principal)
        .await?
        .ok_or(LoginError::Forbidden)?;
    let response = set_cookie(
        state,
        redirect(target.as_deref().unwrap_or("/"))?,
        Some(&new_id),
    )?;
    audit_login(method, true);
    Ok(response)
}

fn audit_login(method: Method, success: bool) {
    let outcome = if success {
        "authentication_success"
    } else {
        "authentication_failure"
    };
    eprintln!("{}", json!({"event":outcome,"method":method.name()}));
}

async fn google_start(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
) -> LoginResponse {
    let (target, pending) = state.google.begin(&state.config).await?;
    let id = BrowserSessions(&route)
        .begin_google(session_id(&headers), pending)
        .await?;
    set_cookie(&state, redirect(&target)?, Some(&id))
}

#[derive(Deserialize)]
struct GoogleCallback {
    state: Option<String>,
    code: Option<String>,
}

async fn google_callback(
    State(browser): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
    form: Result<Query<GoogleCallback>, QueryRejection>,
) -> LoginResponse {
    let Query(query) = form.map_err(|_| LoginError::BadRequest)?;
    let id = session_id(&headers).ok_or(LoginError::Forbidden)?;
    let state = query.state.as_deref().ok_or(LoginError::Forbidden)?;
    let pending = BrowserSessions(&route)
        .take_google(id, state)
        .await?
        .ok_or(LoginError::Forbidden)?;
    let code = query
        .code
        .filter(|code| !code.is_empty())
        .ok_or(LoginError::Forbidden)?;
    let principal = browser
        .google
        .complete(&browser.config, code, pending)
        .await
        .inspect_err(|_| audit_login(Method::Google, false))?;
    finish_login(&browser, &route, id, principal).await
}

#[derive(Deserialize)]
struct AuthorizationRequest {
    client_id: String,
    redirect_uri: String,
    response_type: String,
    state: Option<String>,
    scope: Option<String>,
    nonce: Option<String>,
    code_challenge: Option<String>,
    code_challenge_method: Option<String>,
    prompt: Option<String>,
    response_mode: Option<String>,
}

async fn authorize(
    State(browser): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
    OriginalUri(uri): OriginalUri,
    query: Result<Query<AuthorizationRequest>, QueryRejection>,
) -> LoginResponse {
    let Query(request) = query.map_err(|_| LoginError::BadRequest)?;
    let client = browser
        .config
        .clients
        .get(&request.client_id)
        .filter(|client| client.redirect_uris.contains(&request.redirect_uri))
        .ok_or(LoginError::BadRequest)?;
    let destination = openidconnect::url::Url::parse(&request.redirect_uri)
        .map_err(|_| LoginError::BadRequest)?;
    let reply = |key: &str, value: &str| {
        let mut target = destination.clone();
        target.query_pairs_mut().append_pair(key, value);
        if let Some(state) = &request.state {
            target.query_pairs_mut().append_pair("state", state);
        }
        redirect(target.as_str())
    };
    if request.response_type != "code" {
        return reply("error", "unsupported_response_type");
    }
    if !client.grant_types.contains("authorization_code") {
        return reply("error", "unauthorized_client");
    }
    if request
        .response_mode
        .as_deref()
        .is_some_and(|mode| mode != "query")
        || request
            .prompt
            .as_deref()
            .is_some_and(|prompt| prompt != "none")
    {
        return reply("error", "invalid_request");
    }
    let scopes: BTreeSet<String> = request
        .scope
        .as_deref()
        .unwrap_or_default()
        .split_ascii_whitespace()
        .map(str::to_owned)
        .collect();
    if !scopes.is_subset(&client.scopes) {
        return reply("error", "invalid_scope");
    }
    let challenge_valid = match (
        request.code_challenge.as_deref(),
        request.code_challenge_method.as_deref(),
    ) {
        (Some(challenge), Some("S256")) => {
            challenge.len() == 43
                && challenge
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
        }
        (None, None) => !client.require_proof_key,
        _ => false,
    };
    if !challenge_valid {
        return reply("error", "invalid_request");
    }

    let id = session_id(&headers);
    let sessions = BrowserSessions(&route);
    let principal = sessions.get(id).await?;
    let step_up = principal
        .as_ref()
        .is_some_and(|user| requires_google(&browser.config, client, user));
    if principal.is_none() || step_up {
        if request.prompt.as_deref() == Some("none") {
            return Ok(no_store(StatusCode::UNAUTHORIZED.into_response()));
        }
        if uri.to_string().len() > 8192 {
            return reply("error", "invalid_request");
        }
        let id = sessions.remember_authorization(id, &uri).await?;
        return set_cookie(
            &browser,
            redirect(if step_up {
                "/oauth2/authorization/google"
            } else {
                "/login"
            })?,
            Some(&id),
        );
    }
    let principal = principal.ok_or(LoginError::Forbidden)?;
    if authorized_user(&browser.config, client, &principal).is_none() {
        return reply("error", "access_denied");
    }
    let grant = CodeGrant {
        client_id: client.id.clone(),
        redirect: request.redirect_uri,
        scopes,
        challenge: request.code_challenge,
        nonce: request.nonce,
        principal,
    };
    let code = AuthorizationStore(&route)
        .new_code(grant)
        .await
        .map_err(|_| LoginError::Unavailable)?;
    reply("code", &code)
}

async fn userinfo(
    State(browser): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
) -> LoginResponse {
    let mut auth = headers.get_all(header::AUTHORIZATION).iter();
    let bearer = auth
        .next()
        .and_then(|h| h.to_str().ok())
        .and_then(|h| h.split_once(' '))
        .filter(|(scheme, _)| scheme.eq_ignore_ascii_case("Bearer"));
    if auth.next().is_none()
        && let Some((_, token)) = bearer
        && let Some(claims) = AuthorizationStore(&route)
            .userinfo(&browser.config, token)
            .await?
    {
        return Ok(no_store(Json(claims).into_response()));
    }
    Ok(no_store(
        (
            StatusCode::UNAUTHORIZED,
            [(header::WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"")],
        )
            .into_response(),
    ))
}

#[derive(Deserialize)]
struct LogoutForm {
    #[serde(default, rename = "_csrf")]
    csrf: String,
}

async fn logout(
    State(state): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
    form: Result<Form<LogoutForm>, FormRejection>,
) -> LoginResponse {
    let Form(form) = form.map_err(|_| LoginError::BadRequest)?;
    let id = session_id(&headers).ok_or(LoginError::Forbidden)?;
    if !BrowserSessions(&route).logout(id, &form.csrf).await? {
        return Err(LoginError::Forbidden);
    }
    set_cookie(&state, redirect("/login?logout")?, None)
}

#[cfg(test)]
mod tests {
    use super::*;
    use argon2::PasswordHasher;

    #[test]
    fn verifies_existing_bcrypt_and_argon2id_hash_formats() {
        let input = "synthetic password";
        let bcrypt = bcrypt::hash_with_salt(input, 4, [7; 16])
            .unwrap()
            .format_for_version(bcrypt::Version::TwoY);
        let argon = argon2::Argon2::default()
            .hash_password(input.as_bytes())
            .unwrap();
        let argon = format!("{{argon2@SpringSecurity_v5_8}}{argon}");
        assert!(verify_password(&bcrypt, input));
        assert!(verify_password(&argon, input));
        assert!(!verify_password(&bcrypt, "different"));
        assert!(!verify_password(&argon, "different"));
    }
}
