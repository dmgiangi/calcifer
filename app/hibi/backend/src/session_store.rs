use aws_lc_rs::{digest, rand};
use serde::Serialize;
use sqlx::{PgExecutor, PgPool, Postgres, Transaction, types::Uuid};
use std::fmt;

use crate::google_auth::GOOGLE_ISSUER;

const ACCESS_TTL_SECONDS: i32 = 15 * 60;
const SESSION_TTL_SECONDS: i32 = 30 * 24 * 60 * 60;
const TOKEN_BYTES: usize = 32;
const HEX: &[u8; 16] = b"0123456789abcdef";

#[derive(Serialize)]
pub(crate) struct SessionCredentials {
    pub(crate) access_token: String,
    pub(crate) refresh_token: String,
    pub(crate) expires_in: i64,
}

pub(crate) struct SessionAccess {
    pub(crate) account_id: Uuid,
    pub(crate) time_read: bool,
}

#[derive(Debug)]
pub(crate) struct SessionError;

impl fmt::Display for SessionError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Hibi session operation failed")
    }
}

impl std::error::Error for SessionError {}

impl From<sqlx::Error> for SessionError {
    fn from(_: sqlx::Error) -> Self {
        Self
    }
}

enum CredentialKind {
    Access,
    Refresh,
}

impl CredentialKind {
    fn prefix(&self) -> &'static str {
        match self {
            Self::Access => "hibi_a_",
            Self::Refresh => "hibi_r_",
        }
    }

    fn generate(&self) -> Result<String, SessionError> {
        let mut bytes = [0_u8; TOKEN_BYTES];
        rand::fill(&mut bytes).map_err(|_| SessionError)?;
        let mut token = String::with_capacity(self.prefix().len() + TOKEN_BYTES * 2);
        token.push_str(self.prefix());
        for byte in bytes {
            token.push(char::from(HEX[usize::from(byte >> 4)]));
            token.push(char::from(HEX[usize::from(byte & 0x0f)]));
        }
        Ok(token)
    }

    fn parse(&self, token: &str) -> Option<digest::Digest> {
        let body = token.strip_prefix(self.prefix())?;
        (body.len() == TOKEN_BYTES * 2 && body.bytes().all(|byte| HEX.contains(&byte)))
            .then(|| token_digest(token))
    }
}

fn token_digest(token: &str) -> digest::Digest {
    digest::digest(&digest::SHA256, token.as_bytes())
}

// Expiry takes effect at lookup time, independently of opportunistic cleanup.
// Bound each cleanup and skip sessions another request already locked.
async fn prune_expired(tx: &mut Transaction<'_, Postgres>) -> Result<(), SessionError> {
    sqlx::query(
        "DELETE FROM hibi_sessions WHERE id IN (
             SELECT id FROM hibi_sessions WHERE expires_at <= statement_timestamp()
             ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED
         )",
    )
    .execute(&mut **tx)
    .await?;
    Ok(())
}

async fn insert_refresh(
    tx: &mut Transaction<'_, Postgres>,
    session_id: Uuid,
    refresh: &str,
) -> Result<(), SessionError> {
    sqlx::query("INSERT INTO hibi_session_refreshes (session_id, refresh_digest) VALUES ($1, $2)")
        .bind(session_id)
        .bind(token_digest(refresh).as_ref())
        .execute(&mut **tx)
        .await?;
    Ok(())
}

pub(crate) async fn issue(
    tx: &mut Transaction<'_, Postgres>,
    account_id: Uuid,
    subject: &str,
    time_read: bool,
) -> Result<SessionCredentials, SessionError> {
    let access_token = CredentialKind::Access.generate()?;
    let refresh_token = CredentialKind::Refresh.generate()?;
    prune_expired(tx).await?;
    let session_id = sqlx::query_scalar(
        "WITH instant AS (SELECT clock_timestamp() AS now)
         INSERT INTO hibi_sessions
             (account_id, subject, time_read, access_digest, access_expires_at, expires_at)
         SELECT identity.account_id, identity.subject, $4 AND admission.time_read, $5,
                instant.now + make_interval(secs => $6::integer),
                instant.now + make_interval(secs => $7::integer)
         FROM instant, login_identities AS identity
         JOIN hibi_google_admissions AS admission USING (subject)
         WHERE identity.issuer = $1 AND identity.subject = $2 AND identity.account_id = $3
           AND (admission.existing_account_id IS NULL OR admission.existing_account_id = $3)
         RETURNING id",
    )
    .bind(GOOGLE_ISSUER)
    .bind(subject)
    .bind(account_id)
    .bind(time_read)
    .bind(token_digest(&access_token).as_ref())
    .bind(ACCESS_TTL_SECONDS)
    .bind(SESSION_TTL_SECONDS)
    .fetch_one(&mut **tx)
    .await?;
    insert_refresh(tx, session_id, &refresh_token).await?;
    Ok(SessionCredentials {
        access_token,
        refresh_token,
        expires_in: i64::from(ACCESS_TTL_SECONDS),
    })
}

pub(crate) async fn renew(
    pool: &PgPool,
    refresh: &str,
) -> Result<Option<SessionCredentials>, SessionError> {
    let Some(refresh_digest) = CredentialKind::Refresh.parse(refresh) else {
        return Ok(None);
    };
    let mut tx = pool.begin().await?;
    let session_id: Option<Uuid> = sqlx::query_scalar(
        "SELECT session.id FROM hibi_sessions AS session
         JOIN hibi_session_refreshes AS refresh ON refresh.session_id = session.id
         WHERE refresh.refresh_digest = $1 AND NOT refresh.consumed
         FOR UPDATE OF session",
    )
    .bind(refresh_digest.as_ref())
    .fetch_optional(&mut *tx)
    .await?;
    let Some(session_id) = session_id else {
        tx.rollback().await?;
        return Ok(None);
    };

    // A concurrent waiter can see the old refresh in the locking statement's
    // snapshot. Recheck in a new statement after acquiring the session lock.
    let access_token = CredentialKind::Access.generate()?;
    let refresh_token = CredentialKind::Refresh.generate()?;
    let expires_in = sqlx::query_scalar(
        "WITH instant AS (SELECT clock_timestamp() AS now)
         UPDATE hibi_sessions AS session SET
             access_digest = $4,
             access_expires_at = LEAST(session.expires_at,
                                       instant.now + make_interval(secs => $5::integer))
         FROM instant, hibi_session_refreshes AS refresh, login_identities AS identity
         JOIN hibi_google_admissions AS admission USING (subject)
         WHERE session.id = $1 AND refresh.session_id = session.id
           AND refresh.refresh_digest = $2 AND NOT refresh.consumed
           AND session.expires_at > instant.now
           AND identity.issuer = $3 AND identity.subject = session.subject
           AND identity.account_id = session.account_id
           AND (admission.existing_account_id IS NULL OR admission.existing_account_id = session.account_id)
         RETURNING floor(EXTRACT(EPOCH FROM (session.access_expires_at - instant.now)))::bigint",
    )
    .bind(session_id)
    .bind(refresh_digest.as_ref())
    .bind(GOOGLE_ISSUER)
    .bind(token_digest(&access_token).as_ref())
    .bind(ACCESS_TTL_SECONDS)
    .fetch_optional(&mut *tx)
    .await?;
    let Some(expires_in) = expires_in else {
        tx.rollback().await?;
        return Ok(None);
    };
    sqlx::query("UPDATE hibi_session_refreshes SET consumed = true WHERE refresh_digest = $1")
        .bind(refresh_digest.as_ref())
        .execute(&mut *tx)
        .await?;
    insert_refresh(&mut tx, session_id, &refresh_token).await?;
    prune_expired(&mut tx).await?;
    tx.commit().await?;
    Ok(Some(SessionCredentials {
        access_token,
        refresh_token,
        expires_in,
    }))
}

pub(crate) async fn authorize<'c>(
    database: impl PgExecutor<'c>,
    access: &str,
) -> Result<Option<SessionAccess>, SessionError> {
    let Some(access_digest) = CredentialKind::Access.parse(access) else {
        return Ok(None);
    };
    let access: Option<(Uuid, bool)> = sqlx::query_as(
        "SELECT session.account_id, session.time_read AND admission.time_read
         FROM hibi_sessions AS session
         JOIN login_identities AS identity
           ON identity.issuer = $2 AND identity.subject = session.subject
          AND identity.account_id = session.account_id
         JOIN hibi_google_admissions AS admission ON admission.subject = session.subject
         WHERE session.access_digest = $1 AND session.access_expires_at > clock_timestamp()
           AND (admission.existing_account_id IS NULL OR admission.existing_account_id = session.account_id)",
    )
    .bind(access_digest.as_ref())
    .bind(GOOGLE_ISSUER)
    .fetch_optional(database)
    .await?;
    Ok(access.map(|(account_id, time_read)| SessionAccess {
        account_id,
        time_read,
    }))
}

pub(crate) async fn revoke(pool: &PgPool, refresh: &str) -> Result<(), SessionError> {
    let Some(refresh_digest) = CredentialKind::Refresh.parse(refresh) else {
        return Ok(());
    };
    // Rotation locks the session before changing credentials. Deletion takes
    // the same lock and cascades to both current and consumed refresh digests.
    sqlx::query(
        "DELETE FROM hibi_sessions WHERE id = (
             SELECT session_id FROM hibi_session_refreshes WHERE refresh_digest = $1
         )",
    )
    .bind(refresh_digest.as_ref())
    .execute(pool)
    .await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::database;
    use sqlx::{AssertSqlSafe, postgres::PgConnectOptions};
    use std::time::Duration;

    struct Fixture {
        admin: PgPool,
        pool: PgPool,
        schema: String,
        account_id: Uuid,
    }

    const SUBJECT: &str = "session-store-fixture";

    impl Fixture {
        async fn new() -> Self {
            let url =
                std::env::var("HIBI_TEST_DATABASE_URL").expect("configure disposable PostgreSQL");
            let options: PgConnectOptions = url.parse().expect("valid fixture configuration");
            let admin = database::open(options.clone()).await.unwrap();
            let id: Uuid = sqlx::query_scalar("SELECT gen_random_uuid()")
                .fetch_one(&admin)
                .await
                .unwrap();
            let schema = format!("hibi_session_test_{}", id.simple());
            // This identifier contains only the fixed prefix and UUID hex digits.
            sqlx::query(AssertSqlSafe(format!("CREATE SCHEMA {schema}")))
                .execute(&admin)
                .await
                .unwrap();
            let pool = database::open(
                options
                    .options([("search_path", schema.as_str())])
                    .application_name(&schema),
            )
            .await
            .unwrap();
            database::migrate(&pool).await.unwrap();
            let account_id = Self::account(&pool).await;
            sqlx::query(
                "INSERT INTO login_identities (issuer, subject, account_id) VALUES ($1, $2, $3)",
            )
            .bind(GOOGLE_ISSUER)
            .bind(SUBJECT)
            .bind(account_id)
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO hibi_google_admissions (subject, time_read) VALUES ($1, true)",
            )
            .bind(SUBJECT)
            .execute(&pool)
            .await
            .unwrap();
            Self {
                admin,
                pool,
                schema,
                account_id,
            }
        }

        async fn account(pool: &PgPool) -> Uuid {
            sqlx::query_scalar("INSERT INTO accounts DEFAULT VALUES RETURNING id")
                .fetch_one(pool)
                .await
                .unwrap()
        }

        async fn session(&self, time_read: bool) -> SessionCredentials {
            let mut tx = self.pool.begin().await.unwrap();
            let credentials = issue(&mut tx, self.account_id, SUBJECT, time_read)
                .await
                .unwrap();
            tx.commit().await.unwrap();
            credentials
        }

        async fn lock_session(&self, refresh: &str) -> Transaction<'static, Postgres> {
            let mut tx = self.pool.begin().await.unwrap();
            sqlx::query(
                "SELECT session.id FROM hibi_sessions AS session
                 JOIN hibi_session_refreshes AS refresh ON refresh.session_id = session.id
                 WHERE refresh.refresh_digest = $1 FOR UPDATE OF session",
            )
            .bind(token_digest(refresh).as_ref())
            .fetch_one(&mut *tx)
            .await
            .unwrap();
            tx
        }

        async fn wait_for_two_blocked_requests(&self) {
            tokio::time::timeout(Duration::from_secs(5), async {
                loop {
                    let count: i64 = sqlx::query_scalar(
                        "SELECT count(*) FROM pg_stat_activity
                         WHERE application_name = $1 AND wait_event_type = 'Lock'",
                    )
                    .bind(&self.schema)
                    .fetch_one(&self.admin)
                    .await
                    .unwrap();
                    if count == 2 {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
            })
            .await
            .expect("both requests must contend for the same session row");
        }

        async fn access(&self, credentials: &SessionCredentials) -> Option<SessionAccess> {
            authorize(&self.pool, &credentials.access_token)
                .await
                .unwrap()
        }

        async fn refresh(&self, credentials: &SessionCredentials) -> Option<SessionCredentials> {
            renew(&self.pool, &credentials.refresh_token).await.unwrap()
        }

        async fn assert_denied(&self, credentials: &SessionCredentials) {
            assert!(self.access(credentials).await.is_none());
            assert!(self.refresh(credentials).await.is_none());
        }

        async fn close(self) {
            self.pool.close().await;
            sqlx::query(AssertSqlSafe(format!(
                "DROP SCHEMA {} CASCADE",
                self.schema
            )))
            .execute(&self.admin)
            .await
            .unwrap();
            self.admin.close().await;
        }
    }

    #[tokio::test]
    #[ignore = "requires disposable PostgreSQL in HIBI_TEST_DATABASE_URL"]
    async fn postgres_session_issue_is_atomic_and_credential_types_are_separate() {
        let f = Fixture::new().await;
        let mut tx = f.pool.begin().await.unwrap();
        let rolled_back = issue(&mut tx, f.account_id, SUBJECT, true).await.unwrap();
        tx.rollback().await.unwrap();
        f.assert_denied(&rolled_back).await;

        let issued = f.session(true).await;
        let access = f.access(&issued).await.unwrap();
        assert_eq!(access.account_id, f.account_id);
        assert!(access.time_read);
        assert_eq!(issued.expires_in, i64::from(ACCESS_TTL_SECONDS));
        assert!(
            authorize(&f.pool, &issued.refresh_token)
                .await
                .unwrap()
                .is_none()
        );
        assert!(
            renew(&f.pool, &issued.access_token)
                .await
                .unwrap()
                .is_none()
        );
        revoke(&f.pool, &issued.access_token).await.unwrap();
        assert!(f.access(&issued).await.is_some());

        let stored: (Vec<u8>, Vec<u8>) = sqlx::query_as(
            "SELECT access_digest, refresh_digest FROM hibi_sessions
             JOIN hibi_session_refreshes ON session_id = id",
        )
        .fetch_one(&f.pool)
        .await
        .unwrap();
        assert!(stored.0 == token_digest(&issued.access_token).as_ref());
        assert!(stored.1 == token_digest(&issued.refresh_token).as_ref());
        f.close().await;
    }

    #[tokio::test]
    #[ignore = "requires disposable PostgreSQL in HIBI_TEST_DATABASE_URL"]
    async fn postgres_session_concurrent_refresh_replay_and_overlapping_revocation() {
        let f = Fixture::new().await;
        let original = f.session(true).await;
        let separate = f.session(false).await;
        let lock = f.lock_session(&original.refresh_token).await;
        let (first, second, ()) = tokio::join!(
            renew(&f.pool, &original.refresh_token),
            renew(&f.pool, &original.refresh_token),
            async {
                f.wait_for_two_blocked_requests().await;
                lock.rollback().await.unwrap();
            },
        );
        let winner = match (first.unwrap(), second.unwrap()) {
            (Some(winner), None) | (None, Some(winner)) => winner,
            _ => panic!("one refresh must succeed"),
        };
        f.assert_denied(&original).await;
        assert!(f.access(&winner).await.is_some());

        let lock = f.lock_session(&winner.refresh_token).await;
        let (renewed, revoked, ()) = tokio::join!(
            renew(&f.pool, &winner.refresh_token),
            revoke(&f.pool, &original.refresh_token),
            async {
                f.wait_for_two_blocked_requests().await;
                lock.rollback().await.unwrap();
            },
        );
        revoked.unwrap();
        if let Some(renewed) = renewed.unwrap() {
            f.assert_denied(&renewed).await;
        }
        f.assert_denied(&winner).await;
        revoke(&f.pool, &original.refresh_token).await.unwrap();
        assert!(f.access(&separate).await.is_some());
        assert!(f.refresh(&separate).await.is_some());
        f.close().await;
    }

    #[tokio::test]
    #[ignore = "requires disposable PostgreSQL in HIBI_TEST_DATABASE_URL"]
    async fn postgres_session_rechecks_time_admission_and_identity() {
        let f = Fixture::new().await;
        let no_time = f.session(false).await;
        let with_time = f.session(true).await;
        assert!(!f.access(&no_time).await.unwrap().time_read);

        sqlx::query("UPDATE hibi_google_admissions SET time_read = false WHERE subject = $1")
            .bind(SUBJECT)
            .execute(&f.pool)
            .await
            .unwrap();
        assert!(!f.access(&with_time).await.unwrap().time_read);
        let renewed = f.refresh(&with_time).await.unwrap();
        assert!(!f.access(&renewed).await.unwrap().time_read);

        let other = Fixture::account(&f.pool).await;
        sqlx::query(
            "UPDATE login_identities SET account_id = $1 WHERE issuer = $2 AND subject = $3",
        )
        .bind(other)
        .bind(GOOGLE_ISSUER)
        .bind(SUBJECT)
        .execute(&f.pool)
        .await
        .unwrap();
        f.assert_denied(&renewed).await;
        sqlx::query(
            "UPDATE login_identities SET account_id = $1 WHERE issuer = $2 AND subject = $3",
        )
        .bind(f.account_id)
        .bind(GOOGLE_ISSUER)
        .bind(SUBJECT)
        .execute(&f.pool)
        .await
        .unwrap();

        sqlx::query(
            "UPDATE hibi_google_admissions SET existing_account_id = $1 WHERE subject = $2",
        )
        .bind(other)
        .bind(SUBJECT)
        .execute(&f.pool)
        .await
        .unwrap();
        f.assert_denied(&renewed).await;
        sqlx::query("DELETE FROM hibi_google_admissions WHERE subject = $1")
            .bind(SUBJECT)
            .execute(&f.pool)
            .await
            .unwrap();
        f.assert_denied(&renewed).await;
        let mut tx = f.pool.begin().await.unwrap();
        assert!(issue(&mut tx, f.account_id, SUBJECT, true).await.is_err());
        tx.rollback().await.unwrap();
        f.close().await;
    }

    #[tokio::test]
    #[ignore = "requires disposable PostgreSQL in HIBI_TEST_DATABASE_URL"]
    async fn postgres_session_access_expiry_and_fixed_session_expiry() {
        let f = Fixture::new().await;
        let initial = f.session(false).await;
        sqlx::query(
            "UPDATE hibi_sessions SET access_expires_at = statement_timestamp() - interval '1 second',
                                      expires_at = statement_timestamp() + interval '5 minutes'",
        )
        .execute(&f.pool)
        .await
        .unwrap();
        assert!(f.access(&initial).await.is_none());
        let renewed = f.refresh(&initial).await.unwrap();
        assert!((1..=300).contains(&renewed.expires_in));
        let capped: bool =
            sqlx::query_scalar("SELECT access_expires_at = expires_at FROM hibi_sessions")
                .fetch_one(&f.pool)
                .await
                .unwrap();
        assert!(capped);

        sqlx::query(
            "UPDATE hibi_sessions SET access_expires_at = statement_timestamp() - interval '1 second',
                                      expires_at = statement_timestamp() - interval '1 second'",
        )
        .execute(&f.pool)
        .await
        .unwrap();
        f.assert_denied(&renewed).await;
        f.session(false).await;
        let refreshes: i64 = sqlx::query_scalar("SELECT count(*) FROM hibi_session_refreshes")
            .fetch_one(&f.pool)
            .await
            .unwrap();
        assert_eq!(refreshes, 1);
        f.close().await;
    }
}
