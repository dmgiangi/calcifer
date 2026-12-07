//! Interactive authorization code, refresh and UserInfo support.

use crate::{
    browser_sessions::{Method, Principal, random},
    config::{Client, Config, User},
    issuer::TokenError,
    keys::token_times,
    state::{Kind, RefreshFamily, Route, valid_id, valid_random},
};
use openidconnect::{PkceCodeChallenge, PkceCodeVerifier};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{collections::BTreeSet, time::Duration};
use subtle::ConstantTimeEq;

const CODE_TTL: Duration = Duration::from_secs(300);
const ID_TOKEN_TTL: Duration = Duration::from_secs(1800);
const OFFLINE_CODE_PREFIX: &str = "o.";

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct CodeGrant {
    pub client_id: String,
    pub redirect: String,
    pub scopes: BTreeSet<String>,
    pub challenge: Option<String>,
    pub nonce: Option<String>,
    pub principal: Principal,
    #[serde(default)]
    pub offline_access: bool,
}

#[derive(Serialize, Deserialize)]
struct AccessGrant {
    client_id: String,
    principal: Principal,
    scopes: BTreeSet<String>,
}

#[derive(Serialize, Deserialize)]
struct RefreshGrant {
    audience: String,
    access: AccessGrant,
}

pub(crate) struct AuthorizationStore<'a>(pub(crate) &'a Route);

impl AuthorizationStore<'_> {
    pub(crate) async fn new_code(&self, grant: CodeGrant) -> Result<String, TokenError> {
        if grant.offline_access && !self.0.supports_refresh() {
            return Err(TokenError::Unavailable);
        }
        let code = self.0.id()?;
        self.0.create(Kind::Code, &code, &grant, CODE_TTL).await?;
        // Recognize an approved offline exchange on an isolated route without
        // having to read the connected code record. The stored bit must match.
        Ok(if grant.offline_access {
            format!("{OFFLINE_CODE_PREFIX}{code}")
        } else {
            code
        })
    }

    async fn take_code(
        &self,
        config: &Config,
        client: &Client,
        request: Redemption<'_>,
    ) -> Result<CodeGrant, TokenError> {
        let stripped = request.code.strip_prefix(OFFLINE_CODE_PREFIX);
        let offline = stripped.is_some();
        if offline && !self.0.supports_refresh() {
            return Err(TokenError::Unavailable);
        }
        let code = stripped.unwrap_or(request.code);
        let record = self
            .0
            .get::<CodeGrant>(Kind::Code, code)
            .await?
            .ok_or(TokenError::InvalidGrant)?;
        let grant = &record.value;
        if grant.client_id != client.id
            || grant.offline_access != offline
            || (offline && (!client.enables_refresh() || !grant.scopes.contains("openid")))
            || grant.redirect != request.redirect
            || !client.redirect_uris.contains(request.redirect)
            || (client.require_proof_key && grant.challenge.is_none())
            || !valid_pkce(grant.challenge.as_deref(), request.verifier)
            || !grant.scopes.is_subset(&client.scopes)
            || authorized_user(config, client, &grant.principal).is_none()
        {
            return Err(TokenError::InvalidGrant);
        }
        if !self
            .0
            .replace(Kind::Code, code, Some(&record), None)
            .await?
        {
            return Err(TokenError::InvalidGrant);
        }
        Ok(record.value)
    }

    pub(crate) async fn exchange(
        &self,
        config: &Config,
        client: &Client,
        request: Redemption<'_>,
    ) -> Result<CodeTokens, TokenError> {
        let grant = self.take_code(config, client, request).await?;
        let user =
            authorized_user(config, client, &grant.principal).ok_or(TokenError::InvalidGrant)?;
        let id_token = if grant.scopes.contains("openid") {
            let (iat, expires) = token_times(ID_TOKEN_TTL).ok_or(TokenError::ServerError)?;
            let mut claims = json!({"iss": config.issuer, "sub": user.canonical_subject, "aud": [client.id],
                "iat": iat, "exp": expires, "azp": client.id, "auth_time": grant.principal.auth_time,
                "groups": user.groups, "roles": effective_roles(user)});
            add_email_claims(&mut claims, user);
            if let Some(nonce) = grant.nonce {
                claims["nonce"] = json!(nonce);
            }
            Some(
                config
                    .signing_key
                    .sign(&claims)
                    .map_err(|_| TokenError::ServerError)?,
            )
        } else {
            None
        };
        let access = AccessGrant {
            client_id: grant.client_id,
            principal: grant.principal,
            scopes: grant.scopes,
        };
        let mut tokens = self.access_tokens(config, client, user, &access).await?;
        tokens.id_token = id_token;
        if grant.offline_access {
            let family = self.0.id()?;
            let proof = random()?;
            let grant = RefreshGrant {
                audience: client.effective_audience().to_owned(),
                access,
            };
            self.0
                .create_refresh(
                    &family,
                    &grant,
                    &refresh_digest(&proof),
                    config.state.refresh_idle_ttl,
                    config.state.refresh_absolute_ttl,
                )
                .await?;
            // Report the offline grant to the client without giving the
            // access token an offline_access resource permission.
            tokens.scope.push_str(" offline_access");
            tokens.refresh_token = Some(format!("{family}.0.{proof}"));
        }
        Ok(tokens)
    }

    pub(crate) async fn refresh(
        &self,
        config: &Config,
        client: &Client,
        token: &str,
        scope: Option<&str>,
    ) -> Result<CodeTokens, TokenError> {
        if !client.enables_refresh() {
            return Err(TokenError::UnauthorizedClient);
        }
        if !self.0.supports_refresh() {
            return Err(TokenError::Unavailable);
        }
        let (family_id, index, proof) = parse_refresh(token).ok_or(TokenError::InvalidGrant)?;
        let family = self
            .0
            .get::<RefreshFamily<RefreshGrant>>(Kind::Refresh, family_id)
            .await?
            .ok_or(TokenError::InvalidGrant)?;
        let grant = &family.value.grant;
        let access = &grant.access;
        if access.client_id != client.id {
            return Err(TokenError::InvalidGrant);
        }
        let user = authorized_user(config, client, &access.principal).filter(|_| {
            access.scopes.is_subset(&client.scopes) && grant.audience == client.effective_audience()
        });
        let next_index = index.checked_add(1).ok_or(TokenError::InvalidGrant)?;
        let scopes =
            scope.map(|scope| scope.split(' ').map(str::to_owned).collect::<BTreeSet<_>>());
        // A same-client replay still revokes when scope or policy denies the
        // request. A denial must not consume the active credential.
        let scope_allowed = scopes
            .as_ref()
            .is_none_or(|requested| requested.is_subset(&access.scopes));
        let next_proof = random()?;
        let next_verifier = (scope_allowed && user.is_some()).then(|| refresh_digest(&next_proof));
        if !self
            .0
            .rotate_refresh(
                family_id,
                index,
                &family,
                &refresh_digest(proof),
                next_verifier.as_deref(),
                config.state.refresh_idle_ttl,
            )
            .await?
        {
            return Err(TokenError::InvalidGrant);
        }
        let user = user.ok_or(TokenError::InvalidGrant)?;
        if !scope_allowed {
            return Err(TokenError::InvalidScope);
        }
        let access = AccessGrant {
            client_id: client.id.clone(),
            principal: access.principal.clone(),
            scopes: scopes.unwrap_or_else(|| access.scopes.clone()),
        };
        let mut tokens = self.access_tokens(config, client, user, &access).await?;
        tokens.refresh_token = Some(format!("{family_id}.{next_index}.{next_proof}"));
        Ok(tokens)
    }

    async fn access_tokens(
        &self,
        config: &Config,
        client: &Client,
        user: &User,
        grant: &AccessGrant,
    ) -> Result<CodeTokens, TokenError> {
        let jti = self.0.id()?;
        let ttl = client.token_ttl(config.state.access_token_ttl);
        let (iat, exp) = token_times(ttl).ok_or(TokenError::ServerError)?;
        let scope = grant
            .scopes
            .iter()
            .map(String::as_str)
            .collect::<Vec<_>>()
            .join(" ");
        let mut claims = json!({"iss": config.issuer, "sub": user.canonical_subject, "aud": [client.effective_audience()],
            "iat": iat, "nbf": iat, "exp": exp, "jti": jti});
        let typ = if client.is_public() {
            claims["client_id"] = json!(client.id);
            claims["scope"] = json!(scope);
            "at+jwt"
        } else {
            claims["scope"] = json!(grant.scopes);
            claims["groups"] = json!(user.groups);
            claims["roles"] = json!(effective_roles(user));
            add_email_claims(&mut claims, user);
            "JWT"
        };
        let access_token = config
            .signing_key
            .sign_with_type(&claims, typ)
            .map_err(|_| TokenError::ServerError)?;
        if grant.scopes.contains("openid") {
            self.0.create(Kind::Access, &jti, grant, ttl).await?;
        }
        Ok(CodeTokens {
            access_token,
            token_type: "Bearer",
            expires_in: exp - iat,
            scope,
            id_token: None,
            refresh_token: None,
        })
    }

    pub(crate) async fn userinfo(
        &self,
        config: &Config,
        token: &str,
    ) -> Result<Option<Value>, crate::state::Unavailable> {
        let audiences: Vec<_> = config
            .clients
            .values()
            .filter(|client| client.grant_types.contains("authorization_code"))
            .map(Client::effective_audience)
            .collect();
        let Ok(claims) =
            config
                .signing_key
                .verify_audiences::<UserInfoToken>(token, &config.issuer, &audiences)
        else {
            return Ok(None);
        };
        let Some(record) = self.0.get::<AccessGrant>(Kind::Access, &claims.jti).await? else {
            return Ok(None);
        };
        let grant = record.value;
        let Some(client) = config.clients.get(&grant.client_id) else {
            return Ok(None);
        };
        let Some(user) = authorized_user(config, client, &grant.principal) else {
            return Ok(None);
        };
        if !claims
            .aud
            .iter()
            .any(|aud| aud == client.effective_audience())
            || claims.sub != user.canonical_subject
            || !grant.scopes.contains("openid")
            || !grant.scopes.is_subset(&client.scopes)
        {
            return Ok(None);
        }
        let mut body = json!({"sub": user.canonical_subject, "groups": user.groups, "roles": effective_roles(user)});
        if grant.scopes.contains("email") {
            add_email_claims(&mut body, user);
        }
        Ok(Some(body))
    }
}

pub(crate) struct Redemption<'a> {
    pub code: &'a str,
    pub redirect: &'a str,
    pub verifier: Option<&'a str>,
}

#[derive(Serialize)]
pub(crate) struct CodeTokens {
    access_token: String,
    token_type: &'static str,
    expires_in: u64,
    scope: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    id_token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    refresh_token: Option<String>,
}

#[derive(Deserialize)]
struct UserInfoToken {
    jti: String,
    aud: Vec<String>,
    sub: String,
}

fn parse_refresh(token: &str) -> Option<(&str, u64, &str)> {
    let (prefix, proof) = token.rsplit_once('.')?;
    let (family, ordinal) = prefix.rsplit_once('.')?;
    let index = ordinal.parse::<u64>().ok()?;
    (valid_id(family) && valid_random(proof) && index.to_string() == ordinal)
        .then_some((family, index, proof))
}

fn refresh_digest(proof: &str) -> String {
    // The PKCE S256 primitive is base64url(SHA-256(input)), also suitable
    // for a uniformly random 256-bit refresh secret.
    PkceCodeChallenge::from_code_verifier_sha256(&PkceCodeVerifier::new(proof.to_owned()))
        .as_str()
        .to_owned()
}

fn valid_pkce(challenge: Option<&str>, verifier: Option<&str>) -> bool {
    match (challenge, verifier) {
        (None, None) => true,
        (Some(challenge), Some(verifier))
            if (43..=128).contains(&verifier.len())
                && verifier.bytes().all(|b| {
                    b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~')
                }) =>
        {
            let expected = PkceCodeChallenge::from_code_verifier_sha256(&PkceCodeVerifier::new(
                verifier.to_owned(),
            ));
            bool::from(expected.as_str().as_bytes().ct_eq(challenge.as_bytes()))
        }
        _ => false,
    }
}

fn effective_roles(user: &User) -> &BTreeSet<String> {
    if user.roles.is_empty() {
        &user.groups
    } else {
        &user.roles
    }
}

fn add_email_claims(claims: &mut Value, user: &User) {
    if let Some(email) = &user.email {
        claims["email"] = json!(email);
        // This reflects the catalog's trusted Google binding, not the method
        // of this session. A local-only email has no verified binding.
        claims["email_verified"] = json!(user.authentication_methods.contains("google"));
    }
}

pub(crate) fn catalog_user<'a>(config: &'a Config, principal: &Principal) -> Option<&'a User> {
    let user = config.users.values().find(|user| {
        user.canonical_subject == principal.subject
            && user
                .authentication_methods
                .contains(principal.method.name())
    })?;
    if principal.method == Method::Password
        && !config
            .local_login
            .as_ref()
            .is_some_and(|local| local.allows_subject(&principal.subject))
    {
        return None;
    }
    Some(user)
}

fn permits_identity(client: &Client, user: &User) -> bool {
    let permitted_groups = if client.allowed_groups.is_empty() && client.allowed_subjects.is_empty()
    {
        user.groups.contains("admin")
    } else {
        client.allowed_groups.is_empty() || !client.allowed_groups.is_disjoint(&user.groups)
    };
    client.grant_types.contains("authorization_code")
        && permitted_groups
        && (client.allowed_subjects.is_empty()
            || client.allowed_subjects.contains(&user.canonical_subject))
}

pub(crate) fn authorized_user<'a>(
    config: &'a Config,
    client: &Client,
    principal: &Principal,
) -> Option<&'a User> {
    let user = catalog_user(config, principal)?;
    (permits_identity(client, user)
        && client
            .required_authentication_method
            .as_deref()
            .is_none_or(|method| method == principal.method.name()))
    .then_some(user)
}

pub(crate) fn requires_google(config: &Config, client: &Client, principal: &Principal) -> bool {
    client.required_authentication_method.as_deref() == Some("google")
        && principal.method != Method::Google
        && catalog_user(config, principal).is_some_and(|user| {
            permits_identity(client, user) && user.authentication_methods.contains("google")
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::tests::{CATALOG, fixture};
    use crate::state::StateStore;
    use std::sync::Arc;

    const VERIFIER: &str = "0123456789012345678901234567890123456789012.x";
    const CALLBACK: &str = "https://app.example.test/callback";

    fn grant() -> CodeGrant {
        CodeGrant {
            client_id: "app".into(),
            redirect: CALLBACK.into(),
            scopes: BTreeSet::from(["openid".into()]),
            nonce: Some("fixture-nonce".into()),
            offline_access: false,
            challenge: Some(
                PkceCodeChallenge::from_code_verifier_sha256(&PkceCodeVerifier::new(
                    VERIFIER.into(),
                ))
                .as_str()
                .into(),
            ),
            principal: Principal {
                subject: "user:owner".into(),
                method: Method::Google,
                auth_time: 1,
            },
        }
    }

    fn redemption(code: &str) -> Redemption<'_> {
        Redemption {
            code,
            redirect: CALLBACK,
            verifier: Some(VERIFIER),
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn concurrent_redemption_consumes_the_code_once() {
        let backend = Arc::new(StateStore::local().unwrap());
        let route = backend.route().await.unwrap();
        let config = Arc::new(fixture(CATALOG, &[]).unwrap());
        let code = AuthorizationStore(&route).new_code(grant()).await.unwrap();
        let mut attempts = tokio::task::JoinSet::new();
        for _ in 0..8 {
            let (backend, config, code) = (backend.clone(), config.clone(), code.clone());
            attempts.spawn(async move {
                let route = backend.route().await.unwrap();
                AuthorizationStore(&route)
                    .take_code(&config, &config.clients["app"], redemption(&code))
                    .await
                    .is_ok()
            });
        }
        assert_eq!(
            attempts
                .join_all()
                .await
                .into_iter()
                .filter(|ok| *ok)
                .count(),
            1
        );
    }

    #[tokio::test]
    async fn removing_password_access_rechecks_sessions_codes_and_userinfo() {
        let hash = bcrypt::hash("dummy input", 4).unwrap();
        let catalog = CATALOG.replace(
            "[password, google]",
            "[password]\n      local-username: owner\n      password-hash-env: OWNER_HASH",
        );
        let enabled = fixture(
            &catalog,
            &[("AUTH_LOCAL_LOGIN_ENABLED", "true"), ("OWNER_HASH", &hash)],
        )
        .unwrap();
        let disabled = fixture(&catalog, &[("OWNER_HASH", &hash)]).unwrap();
        let backend = StateStore::local().unwrap();
        let route = backend.route().await.unwrap();
        let store = AuthorizationStore(&route);
        let password_grant = || {
            let mut grant = grant();
            grant.principal.method = Method::Password;
            grant.scopes.insert("email".into());
            grant
        };
        assert!(catalog_user(&disabled, &password_grant().principal).is_none());
        let code = store.new_code(password_grant()).await.unwrap();
        assert!(
            store
                .exchange(&disabled, &disabled.clients["app"], redemption(&code))
                .await
                .is_err()
        );
        let tokens = store
            .exchange(&enabled, &enabled.clients["app"], redemption(&code))
            .await
            .unwrap();
        let profile = store
            .userinfo(&enabled, &tokens.access_token)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(profile["email"], "owner@example.test");
        assert_eq!(profile["email_verified"], false);
        assert!(
            store
                .userinfo(&disabled, &tokens.access_token)
                .await
                .unwrap()
                .is_none()
        );
    }

    #[tokio::test]
    async fn public_client_policy_is_rechecked_before_redeeming_code() {
        let catalog = CATALOG
            .lines()
            .filter(|line| !line.trim_start().starts_with("secret:"))
            .collect::<Vec<_>>()
            .join("\n")
            .replace("[client_secret_post]", "[none]")
            .replace("allowed-subjects: [user:owner]", "allowed-groups: [admin]");
        let allowed = fixture(&catalog, &[]).unwrap();
        let backend = StateStore::local().unwrap();
        let route = backend.route().await.unwrap();
        let store = AuthorizationStore(&route);
        let code = store.new_code(grant()).await.unwrap();
        for (policy, reason) in [
            ("allowed-groups: [guest]", "group no longer allowed"),
            (
                "allowed-groups: [admin]\n      required-authentication-method: password",
                "Google provenance no longer allowed",
            ),
        ] {
            let restricted =
                fixture(&catalog.replace("allowed-groups: [admin]", policy), &[]).unwrap();
            assert!(
                matches!(
                    store
                        .exchange(&restricted, &restricted.clients["app"], redemption(&code))
                        .await,
                    Err(TokenError::InvalidGrant)
                ),
                "{reason}"
            );
        }
        assert!(
            store
                .exchange(&allowed, &allowed.clients["app"], redemption(&code))
                .await
                .is_ok()
        );
    }

    #[tokio::test]
    async fn policy_changes_are_applied_to_code_exchange_and_userinfo() {
        let backend = StateStore::local().unwrap();
        let route = backend.route().await.unwrap();
        let store = AuthorizationStore(&route);
        let config = fixture(CATALOG, &[]).unwrap();
        let revoked = fixture(
            &CATALOG.replace("allowed-subjects: [user:owner]", "allowed-groups: [guest]"),
            &[],
        )
        .unwrap();
        let code = store.new_code(grant()).await.unwrap();
        assert!(
            store
                .exchange(&revoked, &revoked.clients["app"], redemption(&code))
                .await
                .is_err()
        );
        let token = store
            .exchange(&config, &config.clients["app"], redemption(&code))
            .await
            .unwrap();
        let info = store
            .userinfo(&config, &token.access_token)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(info["sub"], "user:owner");
        assert!(info.get("email").is_none());
        assert!(
            store
                .userinfo(&revoked, &token.access_token)
                .await
                .unwrap()
                .is_none()
        );
    }
}
