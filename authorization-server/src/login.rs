//! Central login and logout routes.

use crate::{
    browser_sessions::{BrowserSessions, Method, PendingConsent, Principal, SessionUnavailable},
    config::Config,
    google::{CALLBACK, Google, GoogleError},
    interactive::{AuthorizationStore, CodeGrant, authorized_user, catalog_user, requires_google},
    state::{Route, StateStore, unavailable, valid_id},
};
use argon2::PasswordVerifier;
use askama::Template;
use axum::{
    Extension, Form, Json, Router,
    extract::{
        DefaultBodyLimit, OriginalUri, Query, Request, State,
        rejection::{FormRejection, QueryRejection},
    },
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{Html, IntoResponse, Response},
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::json;
use std::{collections::BTreeSet, sync::Arc};
use tokio::sync::Semaphore;

const COOKIE: &str = "CALCIFER_AUTH_RUST";
const STATIC_LOGIN: &str = include_str!("../static/login.html");
const STATIC_SESSION: &str = include_str!("../static/session.html");
const STATIC_CSS: &str = include_str!("../static/login.css");
const STATIC_LOGIN_JS: &str = include_str!("../static/login.js");
const STATIC_SESSION_JS: &str = include_str!("../static/session.js");
const STATIC_GOOGLE_LOGO: &str = include_str!("../static/google-mark.svg");

#[derive(Template)]
#[template(path = "offline-consent.html")]
struct OfflineConsent<'a> {
    client_id: &'a str,
    permissions: &'a [ConsentPermission<'a>],
    csrf: &'a str,
    ticket: &'a str,
}

struct ConsentPermission<'a> {
    scope: String,
    description: &'a str,
}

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
        .route(
            "/oauth2/authorize",
            get(authorize)
                .post(approve_offline_access)
                .layer(DefaultBodyLimit::max(4096)),
        )
        .route("/userinfo", get(userinfo).post(userinfo))
        .route_layer(middleware::from_fn_with_state(store, bind_route))
        .route("/login/config", get(login_config))
        .route("/login.css", get(login_css))
        .route("/oauth2/login.css", get(login_css))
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

async fn login_css() -> Response {
    resource("text/css; charset=utf-8", STATIC_CSS)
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
        .is_some_and(|principal| catalog_user(&state.config, &principal).is_some()))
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
    if state.config.local_login.is_none() {
        return Err(LoginError::Forbidden);
    }
    let config = Arc::clone(&state.config);
    let permit = Arc::clone(&state.password_budget)
        .try_acquire_owned()
        .map_err(|_| LoginError::PasswordBusy)?;
    let subject = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        let local = config.local_login.as_ref()?;
        let Some(credential) = local.credential(&form.username) else {
            verify_password(local.dummy_hash(), "");
            return None;
        };
        verify_password(&credential.password_hash, &form.password)
            .then(|| credential.subject.clone())
    })
    .await
    .map_err(|_| LoginError::Unavailable)?;
    let Some(subject) = subject else {
        audit_login(Method::Password, false);
        return redirect("/login?error");
    };
    let principal = Principal {
        subject,
        method: Method::Password,
        auth_time: jsonwebtoken::get_current_timestamp(),
    };
    finish_login(&state, &route, id, principal).await
}

pub(crate) fn verify_password(hash: &str, password: &str) -> bool {
    if hash.starts_with("$argon2id$") {
        argon2::Argon2::default()
            .verify_password(password.as_bytes(), hash)
            .is_ok()
    } else if password.len() >= 72 {
        // bcrypt rejects overlong passwords before hashing; still do bounded work.
        let _ = bcrypt::non_truncating_verify("", hash);
        false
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
    let reply =
        |key, value| authorization_reply(destination.clone(), request.state.as_deref(), key, value);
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
            .is_some_and(|prompt| !matches!(prompt, "none" | "consent"))
    {
        return reply("error", "invalid_request");
    }
    let mut scopes: BTreeSet<String> = request
        .scope
        .as_deref()
        .unwrap_or_default()
        .split_ascii_whitespace()
        .map(str::to_owned)
        .collect();
    if !scopes.is_subset(&client.scopes) {
        return reply("error", "invalid_scope");
    }
    let offline = scopes.remove("offline_access");
    // Offline scope is an authorization opt-in, not a resource permission.
    // A non-interactive request may never silently approve it.
    if offline && (!client.enables_refresh() || !scopes.contains("openid")) {
        return reply("error", "invalid_scope");
    }
    if offline && request.prompt.as_deref() != Some("consent") {
        return reply("error", "consent_required");
    }
    if !offline && request.prompt.as_deref() == Some("consent") {
        return reply("error", "invalid_request");
    }
    if offline && !route.supports_refresh() {
        return Err(LoginError::Unavailable);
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
        offline_access: false,
    };
    if offline {
        if uri.to_string().len() > 8192 {
            return reply("error", "invalid_request");
        }
        let id = id.ok_or(LoginError::Forbidden)?;
        // offline_access is a consent permission, not an access token scope.
        let permissions = grant
            .scopes
            .iter()
            .map(String::as_str)
            .chain(std::iter::once("offline_access"))
            .map(|scope| ConsentPermission {
                scope: scope.to_owned(),
                description: client
                    .scope_descriptions
                    .get(scope)
                    .map_or("No description provided.", String::as_str),
            })
            .collect::<Vec<_>>();
        let (csrf, ticket) = sessions
            .begin_consent(
                id,
                PendingConsent {
                    grant,
                    state: request.state,
                },
            )
            .await?
            .ok_or(LoginError::Forbidden)?;
        let body = OfflineConsent {
            client_id: &client.id,
            permissions: &permissions,
            csrf: &csrf,
            ticket: &ticket,
        }
        .render()
        .map_err(|_| LoginError::Unavailable)?;
        // Chromium also applies form-action to the POST response's redirect.
        // Permit the App Link's origin or its registered private URI scheme;
        // authorization_reply still uses only the exact registered callback.
        let callback_source = if destination.scheme() == "https" {
            destination.origin().ascii_serialization()
        } else {
            format!("{}:", destination.scheme())
        };
        let policy = HeaderValue::from_str(&format!(
            "default-src 'none'; style-src 'self' https://fonts.googleapis.com; \
             font-src https://fonts.gstatic.com; form-action 'self' {callback_source}; \
             frame-ancestors 'none'; base-uri 'none'"
        ))
        .map_err(|_| LoginError::BadRequest)?;
        return Ok(no_store(
            ([(header::CONTENT_SECURITY_POLICY, policy)], Html(body)).into_response(),
        ));
    }
    let code = AuthorizationStore(&route)
        .new_code(grant)
        .await
        .map_err(|_| LoginError::Unavailable)?;
    reply("code", &code)
}

fn authorization_reply(
    mut target: openidconnect::url::Url,
    state: Option<&str>,
    key: &str,
    value: &str,
) -> LoginResponse {
    target.query_pairs_mut().append_pair(key, value);
    if let Some(state) = state {
        target.query_pairs_mut().append_pair("state", state);
    }
    redirect(target.as_str())
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum ConsentDecision {
    Allow,
    Deny,
}

#[derive(Deserialize)]
struct ConsentForm {
    #[serde(rename = "_csrf")]
    csrf: String,
    ticket: String,
    decision: ConsentDecision,
}

async fn approve_offline_access(
    State(browser): State<Arc<Browser>>,
    Extension(route): Extension<Arc<Route>>,
    headers: HeaderMap,
    form: Result<Form<ConsentForm>, FormRejection>,
) -> LoginResponse {
    if !route.supports_refresh() {
        return Err(LoginError::Unavailable);
    }
    let Form(form) = form.map_err(|_| LoginError::BadRequest)?;
    let id = session_id(&headers).ok_or(LoginError::Forbidden)?;
    let PendingConsent { mut grant, state } = BrowserSessions(&route)
        .take_consent(id, &form.csrf, &form.ticket)
        .await?
        .ok_or(LoginError::Forbidden)?;
    let client = browser
        .config
        .clients
        .get(&grant.client_id)
        .filter(|client| client.redirect_uris.contains(&grant.redirect))
        .ok_or(LoginError::BadRequest)?;
    let destination =
        openidconnect::url::Url::parse(&grant.redirect).map_err(|_| LoginError::BadRequest)?;
    let reply = |key, value| authorization_reply(destination.clone(), state.as_deref(), key, value);
    if matches!(form.decision, ConsentDecision::Deny)
        || !client.enables_refresh()
        || !grant.scopes.is_subset(&client.scopes)
        || authorized_user(&browser.config, client, &grant.principal).is_none()
    {
        return reply("error", "access_denied");
    }
    grant.offline_access = true;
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
    use crate::config::tests::{CATALOG, fixture, fixture_argon_hash};

    #[test]
    fn offline_consent_escapes_text_and_form_values() {
        let body = OfflineConsent {
            client_id: "Dev & Test <client>",
            permissions: &[ConsentPermission {
                scope: "one<two>".into(),
                description: "Describe <two> & three",
            }],
            csrf: "a\"b",
            ticket: "ticket&1",
        }
        .render()
        .unwrap();
        assert!(body.contains("<strong>Dev &#38; Test &#60;client&#62;</strong>"));
        assert!(body.contains("<strong>one&#60;two&#62;</strong>"));
        assert!(body.contains("Describe &#60;two&#62; &#38; three"));
        assert!(body.contains(r#"name="_csrf" value="a&#34;b""#));
        assert!(body.contains(r#"name="ticket" value="ticket&#38;1""#));
    }

    #[test]
    fn verifies_existing_bcrypt_and_argon2id_hash_formats() {
        let input = crate::browser_sessions::random().unwrap();
        let bcrypt = bcrypt::hash_with_result(&input, 4)
            .unwrap()
            .format_for_version(bcrypt::Version::TwoY);
        let argon = fixture_argon_hash(input.as_bytes());
        for hash in [
            format!("{{bcrypt}}{bcrypt}"),
            format!("{{argon2@SpringSecurity_v5_8}}{argon}"),
        ] {
            let config = fixture(
                CATALOG,
                &[
                    ("AUTH_LOCAL_LOGIN_ENABLED", "true"),
                    ("AUTH_LOCAL_LOGIN_PASSWORD_HASH", &hash),
                ],
            )
            .unwrap();
            let local = config.local_login.unwrap();
            let hash = &local
                .credential("owner@example.test")
                .unwrap()
                .password_hash;
            assert!(verify_password(hash, &input));
            assert!(!verify_password(hash, "different"));
        }
    }
}
