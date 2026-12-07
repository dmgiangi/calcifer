//! Google OIDC client. Discovery is lazy so it cannot block local password login.

use crate::{
    browser_sessions::{GooglePending, Method, Principal},
    config::Config,
};
use openidconnect::{
    AccessTokenHash, AuthType, AuthorizationCode, ClientId, ClientSecret, CsrfToken,
    EndpointMaybeSet, EndpointNotSet, EndpointSet, IssuerUrl, Nonce, OAuth2TokenResponse,
    PkceCodeChallenge, PkceCodeVerifier, RedirectUrl, Scope, TokenResponse,
    core::{CoreAuthenticationFlow, CoreClient, CoreProviderMetadata},
    reqwest,
};
use std::time::{Duration, Instant};
use tokio::sync::Mutex;

pub const CALLBACK: &str = "/login/oauth2/code/google";
const GOOGLE: &str = "https://accounts.google.com";
const DISCOVERY_TTL: Duration = Duration::from_secs(300);

type Client = CoreClient<
    EndpointSet,
    EndpointNotSet,
    EndpointNotSet,
    EndpointNotSet,
    EndpointMaybeSet,
    EndpointMaybeSet,
>;

pub(crate) struct Google {
    issuer: IssuerUrl,
    http: reqwest::Client,
    provider: Mutex<Option<(Instant, CoreProviderMetadata)>>,
}

#[derive(Clone, Copy)]
pub(crate) enum GoogleError {
    Unavailable,
    Denied,
}

impl Google {
    pub(crate) fn new(fixture_port: Option<u16>) -> Result<Self, &'static str> {
        let origin = fixture_port.map_or_else(
            || GOOGLE.to_owned(),
            |port| format!("http://127.0.0.1:{port}"),
        );
        let issuer = IssuerUrl::new(origin).map_err(|_| "invalid Google issuer")?;
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .no_proxy()
            .timeout(Duration::from_secs(5))
            .build()
            .map_err(|_| "cannot initialize Google HTTP client")?;
        Ok(Self {
            issuer,
            http,
            provider: Mutex::new(None),
        })
    }

    async fn client(&self, config: &Config) -> Result<Client, GoogleError> {
        let mut cached = self.provider.lock().await;
        let metadata = if let Some((_, metadata)) = cached
            .as_ref()
            .filter(|(expires, _)| *expires > Instant::now())
        {
            metadata.clone()
        } else {
            let metadata = CoreProviderMetadata::discover_async(self.issuer.clone(), &self.http)
                .await
                .map_err(|_| GoogleError::Unavailable)?;
            *cached = Some((Instant::now() + DISCOVERY_TTL, metadata.clone()));
            metadata
        };
        let redirect = RedirectUrl::new(format!("{}{CALLBACK}", config.issuer))
            .map_err(|_| GoogleError::Unavailable)?;
        Ok(CoreClient::from_provider_metadata(
            metadata,
            ClientId::new(config.google_client_id.clone()),
            Some(ClientSecret::new(config.google_client_secret.clone())),
        )
        .set_auth_type(AuthType::RequestBody)
        .set_redirect_uri(redirect))
    }

    pub(crate) async fn begin(
        &self,
        config: &Config,
    ) -> Result<(String, GooglePending), GoogleError> {
        let client = self.client(config).await?;
        let (challenge, verifier) = PkceCodeChallenge::new_random_sha256();
        let (redirect, state, nonce) = client
            .authorize_url(
                CoreAuthenticationFlow::AuthorizationCode,
                CsrfToken::new_random,
                Nonce::new_random,
            )
            .add_scope(Scope::new("profile".into()))
            .add_scope(Scope::new("email".into()))
            .set_pkce_challenge(challenge)
            .url();
        Ok((
            redirect.to_string(),
            GooglePending {
                state: state.secret().to_owned(),
                nonce: nonce.secret().to_owned(),
                verifier: verifier.secret().to_owned(),
            },
        ))
    }

    pub(crate) async fn complete(
        &self,
        config: &Config,
        code: String,
        pending: GooglePending,
    ) -> Result<Principal, GoogleError> {
        let client = self.client(config).await?;
        let response = client
            .exchange_code(AuthorizationCode::new(code))
            .map_err(|_| GoogleError::Unavailable)?
            .set_pkce_verifier(PkceCodeVerifier::new(pending.verifier))
            .request_async(&self.http)
            .await
            .map_err(|_| GoogleError::Denied)?;
        let id_token = response.id_token().ok_or(GoogleError::Denied)?;
        let nonce = Nonce::new(pending.nonce);
        let verifier = client.id_token_verifier();
        let claims = id_token
            .claims(&verifier, &nonce)
            .map_err(|_| GoogleError::Denied)?;
        if let Some(hash) = claims.access_token_hash() {
            let actual = AccessTokenHash::from_token(
                response.access_token(),
                id_token.signing_alg().map_err(|_| GoogleError::Denied)?,
                id_token
                    .signing_key(&verifier)
                    .map_err(|_| GoogleError::Denied)?,
            )
            .map_err(|_| GoogleError::Denied)?;
            if &actual != hash {
                return Err(GoogleError::Denied);
            }
        }
        catalog_principal(
            config,
            claims.email().map(|email| email.as_str()),
            claims.email_verified(),
        )
    }
}

fn catalog_principal(
    config: &Config,
    email: Option<&str>,
    verified: Option<bool>,
) -> Result<Principal, GoogleError> {
    let email = email
        .filter(|_| verified == Some(true))
        .ok_or(GoogleError::Denied)?;
    let user = config
        .users
        .values()
        .find(|user| {
            user.authentication_methods.contains(Method::Google.name())
                && user
                    .email
                    .as_deref()
                    .is_some_and(|bound| bound.eq_ignore_ascii_case(email))
        })
        .ok_or(GoogleError::Denied)?;
    Ok(Principal {
        subject: user.canonical_subject.clone(),
        method: Method::Google,
        auth_time: jsonwebtoken::get_current_timestamp(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::tests::{CATALOG, fixture};

    #[test]
    fn uses_catalog_subject_only_for_verified_and_eligible_google_users() {
        let config = fixture(CATALOG, &[]).unwrap();
        let principal = catalog_principal(&config, Some("OWNER@example.test"), Some(true))
            .ok()
            .unwrap();
        assert_eq!(principal.subject, config.users["owner"].canonical_subject);
        assert!(catalog_principal(&config, Some("owner@example.test"), Some(false)).is_err());
        assert!(
            catalog_principal(&config, Some("not-in-catalog@example.test"), Some(true)).is_err()
        );
        let password_only =
            fixture(&CATALOG.replace("[password, google]", "[password]"), &[]).unwrap();
        assert!(catalog_principal(&password_only, Some("owner@example.test"), Some(true)).is_err());
    }
}
