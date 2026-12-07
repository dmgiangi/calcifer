//! Browser sessions scoped to the request's authorization-state route.

pub(crate) use crate::state::Unavailable as SessionUnavailable;
use crate::{
    interactive::CodeGrant,
    state::{Kind, Record, Route},
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use std::time::Duration;
use subtle::ConstantTimeEq;

const ANONYMOUS_TTL: Duration = Duration::from_secs(600);
const SESSION_TTL: Duration = Duration::from_secs(1800);
const MAX_CONFLICTS: u8 = 8;

#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(crate) enum Method {
    Password,
    Google,
}

impl Method {
    pub(crate) fn name(self) -> &'static str {
        match self {
            Self::Password => "password",
            Self::Google => "google",
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct Principal {
    pub subject: String,
    pub method: Method,
    pub auth_time: u64,
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct GooglePending {
    pub state: String,
    pub nonce: String,
    pub verifier: String,
}

#[derive(Clone, Serialize, Deserialize)]
struct Session {
    deadline: u64,
    csrf: String,
    principal: Option<Principal>,
    google: Option<(GooglePending, u64)>,
    return_to: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    consent: Option<Consent>,
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct PendingConsent {
    pub grant: CodeGrant,
    pub state: Option<String>,
}

#[derive(Clone, Serialize, Deserialize)]
struct Consent {
    pending: PendingConsent,
    ticket: String,
    expires: u64,
}

pub(crate) struct BrowserSessions<'a>(pub(crate) &'a Route);

pub(crate) fn random() -> Result<String, SessionUnavailable> {
    let mut value = [0; 32];
    getrandom::fill(&mut value).map_err(|_| SessionUnavailable)?;
    Ok(URL_SAFE_NO_PAD.encode(value))
}

fn now() -> u64 {
    jsonwebtoken::get_current_timestamp()
}

impl Session {
    fn new(principal: Option<Principal>) -> Result<Self, SessionUnavailable> {
        let ttl = if principal.is_some() {
            SESSION_TTL
        } else {
            ANONYMOUS_TTL
        };
        Ok(Self {
            deadline: now() + ttl.as_secs(),
            csrf: random()?,
            principal,
            google: None,
            return_to: None,
            consent: None,
        })
    }

    fn ttl(&self) -> Duration {
        Duration::from_secs(self.deadline.saturating_sub(now()))
    }
}

impl BrowserSessions<'_> {
    async fn current(&self, id: &str) -> Result<Option<Record<Session>>, SessionUnavailable> {
        Ok(self
            .0
            .get::<Session>(Kind::Session, id)
            .await?
            .filter(|record| !record.value.ttl().is_zero()))
    }

    pub(crate) async fn get(
        &self,
        id: Option<&str>,
    ) -> Result<Option<Principal>, SessionUnavailable> {
        let Some(id) = id else {
            return Ok(None);
        };
        for _ in 0..MAX_CONFLICTS {
            let Some(record) = self.current(id).await? else {
                return Ok(None);
            };
            let Some(principal) = record.value.principal.clone() else {
                return Ok(None);
            };
            let mut refreshed = record.value.clone();
            refreshed.deadline = now() + SESSION_TTL.as_secs();
            if refreshed.deadline == record.value.deadline
                || self
                    .0
                    .replace(
                        Kind::Session,
                        id,
                        Some(&record),
                        Some((id, &refreshed, SESSION_TTL)),
                    )
                    .await?
            {
                return Ok(Some(principal));
            }
        }
        Err(SessionUnavailable)
    }

    async fn update(
        &self,
        id: Option<&str>,
        edit: impl Fn(&mut Session),
    ) -> Result<(String, String), SessionUnavailable> {
        if let Some(id) = id {
            for attempt in 1..=MAX_CONFLICTS {
                let Some(record) = self.current(id).await? else {
                    break;
                };
                let mut session = record.value.clone();
                edit(&mut session);
                let ttl = session.ttl();
                if ttl.is_zero() {
                    break;
                }
                if self
                    .0
                    .replace(Kind::Session, id, Some(&record), Some((id, &session, ttl)))
                    .await?
                {
                    return Ok((id.to_owned(), session.csrf));
                }
                // A known comparison failure can retry; Redis errors returned above cannot.
                if attempt == MAX_CONFLICTS {
                    return Err(SessionUnavailable);
                }
            }
        }
        let id = self.0.id()?;
        let mut session = Session::new(None)?;
        edit(&mut session);
        self.0
            .create(Kind::Session, &id, &session, ANONYMOUS_TTL)
            .await?;
        Ok((id, session.csrf))
    }

    pub(crate) async fn csrf(
        &self,
        id: Option<&str>,
    ) -> Result<(String, String), SessionUnavailable> {
        if let Some(id) = id
            && let Some(record) = self.current(id).await?
        {
            return Ok((id.to_owned(), record.value.csrf));
        }
        self.update(None, |_| {}).await
    }

    pub(crate) async fn valid_csrf(
        &self,
        id: &str,
        token: &str,
    ) -> Result<bool, SessionUnavailable> {
        Ok(self
            .current(id)
            .await?
            .is_some_and(|record| matches(&record.value.csrf, token)))
    }

    pub(crate) async fn begin_google(
        &self,
        id: Option<&str>,
        pending: GooglePending,
    ) -> Result<String, SessionUnavailable> {
        self.update(id, |session| {
            session.google = Some((pending.clone(), now() + ANONYMOUS_TTL.as_secs()))
        })
        .await
        .map(|(id, _)| id)
    }

    pub(crate) async fn take_google(
        &self,
        id: &str,
        state: &str,
    ) -> Result<Option<GooglePending>, SessionUnavailable> {
        for _ in 0..MAX_CONFLICTS {
            let Some(record) = self.current(id).await? else {
                return Ok(None);
            };
            let mut session = record.value.clone();
            let Some((pending, deadline)) = session.google.take() else {
                return Ok(None);
            };
            let ttl = session.ttl();
            if ttl.is_zero() || deadline <= now() || !matches(&pending.state, state) {
                return Ok(None);
            }
            if self
                .0
                .replace(Kind::Session, id, Some(&record), Some((id, &session, ttl)))
                .await?
            {
                return Ok(Some(pending));
            }
        }
        Err(SessionUnavailable)
    }

    pub(crate) async fn begin_consent(
        &self,
        id: &str,
        pending: PendingConsent,
    ) -> Result<Option<(String, String)>, SessionUnavailable> {
        let ticket = random()?;
        for _ in 0..MAX_CONFLICTS {
            let Some(record) = self.current(id).await? else {
                return Ok(None);
            };
            let mut session = record.value.clone();
            let ttl = session.ttl();
            if session.principal.is_none() || ttl.is_zero() {
                return Ok(None);
            }
            session.consent = Some(Consent {
                pending: pending.clone(),
                ticket: ticket.clone(),
                expires: now() + 300,
            });
            if self
                .0
                .replace(Kind::Session, id, Some(&record), Some((id, &session, ttl)))
                .await?
            {
                return Ok(Some((session.csrf, ticket)));
            }
        }
        Err(SessionUnavailable)
    }

    pub(crate) async fn take_consent(
        &self,
        id: &str,
        csrf: &str,
        ticket: &str,
    ) -> Result<Option<PendingConsent>, SessionUnavailable> {
        for _ in 0..MAX_CONFLICTS {
            let Some(record) = self.current(id).await? else {
                return Ok(None);
            };
            let mut session = record.value.clone();
            let Some(consent) = session.consent.take() else {
                return Ok(None);
            };
            let ttl = session.ttl();
            if ttl.is_zero()
                || consent.expires <= now()
                || !matches(&session.csrf, csrf)
                || !matches(&consent.ticket, ticket)
            {
                return Ok(None);
            }
            if self
                .0
                .replace(Kind::Session, id, Some(&record), Some((id, &session, ttl)))
                .await?
            {
                return Ok(Some(consent.pending));
            }
        }
        Err(SessionUnavailable)
    }

    pub(crate) async fn remember_authorization(
        &self,
        id: Option<&str>,
        uri: &axum::http::Uri,
    ) -> Result<String, SessionUnavailable> {
        if uri.path() != "/oauth2/authorize" || uri.authority().is_some() || uri.scheme().is_some()
        {
            return Err(SessionUnavailable);
        }
        self.update(id, |session| session.return_to = Some(uri.to_string()))
            .await
            .map(|(id, _)| id)
    }

    pub(crate) async fn authenticate(
        &self,
        old_id: &str,
        principal: Principal,
    ) -> Result<Option<(String, Option<String>)>, SessionUnavailable> {
        let id = self.0.id()?;
        let session = Session::new(Some(principal))?;
        for _ in 0..MAX_CONFLICTS {
            let Some(record) = self.current(old_id).await? else {
                return Ok(None);
            };
            if self
                .0
                .replace(
                    Kind::Session,
                    old_id,
                    Some(&record),
                    Some((&id, &session, SESSION_TTL)),
                )
                .await?
            {
                return Ok(Some((id, record.value.return_to)));
            }
        }
        Err(SessionUnavailable)
    }

    pub(crate) async fn logout(&self, id: &str, token: &str) -> Result<bool, SessionUnavailable> {
        for _ in 0..MAX_CONFLICTS {
            let Some(record) = self.current(id).await? else {
                return Ok(false);
            };
            if !matches(&record.value.csrf, token) {
                return Ok(false);
            }
            if self
                .0
                .replace(Kind::Session, id, Some(&record), None)
                .await?
            {
                return Ok(true);
            }
        }
        Err(SessionUnavailable)
    }
}

fn matches(expected: &str, actual: &str) -> bool {
    expected.as_bytes().ct_eq(actual.as_bytes()).into()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn rotates_login_and_requires_the_new_csrf_for_logout() {
        let store = crate::state::StateStore::local().unwrap();
        let route = store.route().await.unwrap();
        let sessions = BrowserSessions(&route);
        let (anonymous, csrf) = sessions.csrf(Some("made-up-id")).await.unwrap();
        assert!(sessions.valid_csrf(&anonymous, &csrf).await.unwrap());
        let new = sessions
            .authenticate(
                &anonymous,
                Principal {
                    subject: "user:admin".into(),
                    method: Method::Password,
                    auth_time: 1,
                },
            )
            .await
            .unwrap()
            .unwrap()
            .0;
        assert!(anonymous != new);
        assert!(!sessions.valid_csrf(&anonymous, &csrf).await.unwrap());
        assert_eq!(
            sessions.get(Some(&new)).await.unwrap().unwrap().subject,
            "user:admin"
        );
        assert!(!sessions.logout(&new, &csrf).await.unwrap());
        let (_, current) = sessions.csrf(Some(&new)).await.unwrap();
        assert!(sessions.logout(&new, &current).await.unwrap());
        assert!(sessions.get(Some(&new)).await.unwrap().is_none());
    }

    #[tokio::test]
    async fn accepts_oauth_state_once_and_only_from_the_matching_session() {
        let store = crate::state::StateStore::local().unwrap();
        let route = store.route().await.unwrap();
        let sessions = BrowserSessions(&route);
        let id = sessions
            .begin_google(
                None,
                GooglePending {
                    state: "fixture-state".into(),
                    nonce: "nonce".into(),
                    verifier: "verifier".into(),
                },
            )
            .await
            .unwrap();
        let other_id = sessions.csrf(None).await.unwrap().0;
        assert!(
            sessions
                .take_google(&other_id, "fixture-state")
                .await
                .unwrap()
                .is_none()
        );
        assert!(sessions.take_google(&id, "wrong").await.unwrap().is_none());
        assert!(
            sessions
                .take_google(&id, "fixture-state")
                .await
                .unwrap()
                .is_some()
        );
        assert!(
            sessions
                .take_google(&id, "fixture-state")
                .await
                .unwrap()
                .is_none()
        );
    }
}
