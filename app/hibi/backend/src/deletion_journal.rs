use crate::{
    api::{
        ApiError,
        deletion::{self, Journal, JournalResult, Plan},
    },
    database,
};
use sqlx::{
    PgConnection, PgPool,
    postgres::{PgConnectOptions, PgSslMode},
    types::Uuid,
};
use std::env;

const UNAVAILABLE: &str = "deletion journal unavailable or coverage could not be verified";

pub(super) struct Store {
    pool: PgPool,
    id: Uuid,
}

struct Head {
    ordinal: i64,
    floor: i64,
    pending: bool,
}

pub(crate) async fn lock(conn: &mut PgConnection) -> Result<(), sqlx::Error> {
    sqlx::query("SELECT pg_advisory_xact_lock(4551729269700689838)")
        .execute(conn)
        .await?;
    Ok(())
}

async fn checkpoint(conn: &mut PgConnection) -> Result<Option<(Uuid, i64)>, sqlx::Error> {
    sqlx::query_as("SELECT journal_id, applied FROM hibi_deletion_checkpoint WHERE singleton")
        .fetch_optional(conn)
        .await
}

pub(super) async fn managed(pool: &PgPool) -> Result<bool, &'static str> {
    let mut conn = pool.acquire().await.map_err(|_| UNAVAILABLE)?;
    Ok(checkpoint(&mut conn)
        .await
        .map_err(|_| UNAVAILABLE)?
        .is_some())
}

async fn save(conn: &mut PgConnection, id: Uuid, seq: i64) -> Result<(), sqlx::Error> {
    sqlx::query(
        "INSERT INTO hibi_deletion_checkpoint (journal_id, applied) VALUES ($1, $2)
         ON CONFLICT (singleton) DO UPDATE SET applied = EXCLUDED.applied",
    )
    .bind(id)
    .bind(seq)
    .execute(conn)
    .await?;
    Ok(())
}

impl Store {
    #[cfg(any(test, feature = "android-test-fixture"))]
    pub(crate) fn fixture(pool: PgPool, id: Uuid) -> Self {
        Self { pool, id }
    }

    pub(super) async fn from_env() -> Result<Option<Self>, &'static str> {
        match (
            env::var("HIBI_DELETION_JOURNAL_URL"),
            env::var("HIBI_DELETION_JOURNAL_ID"),
        ) {
            (Ok(url), Ok(id)) => {
                if !url.starts_with("postgres://") && !url.starts_with("postgresql://") {
                    return Err(UNAVAILABLE);
                }
                let options = url
                    .parse::<PgConnectOptions>()
                    .map_err(|_| UNAVAILABLE)?
                    .ssl_mode(PgSslMode::VerifyFull)
                    .options([("statement_timeout", "5000")]);
                let id = Uuid::parse_str(&id).map_err(|_| UNAVAILABLE)?;
                let pool = database::open(options).await.map_err(|_| UNAVAILABLE)?;
                Ok(Some(Self { pool, id }))
            }
            (Err(env::VarError::NotPresent), Err(env::VarError::NotPresent)) => Ok(None),
            _ => Err(UNAVAILABLE),
        }
    }

    async fn head(&self, conn: &mut PgConnection) -> Result<Head, &'static str> {
        let (id, ordinal, floor): (Uuid, i64, i64) = sqlx::query_as(
            "SELECT journal_id, head, trimmed_through FROM hibi_deletion_journal.state
             WHERE singleton FOR UPDATE",
        )
        .fetch_one(&mut *conn)
        .await
        .map_err(|_| UNAVAILABLE)?;
        if id != self.id || floor < 0 || ordinal < floor {
            return Err(UNAVAILABLE);
        }
        let (count, first, last, pending, bad_pending): (i64, Option<i64>, Option<i64>, i64, bool) = sqlx::query_as(
            "SELECT count(admission_ids), min(ordinal), max(ordinal), count(*) FILTER (WHERE NOT completed),
                    coalesce(bool_or(NOT completed AND ordinal <> $1), false)
             FROM hibi_deletion_journal.intents",
        ).bind(ordinal).fetch_one(conn).await.map_err(|_| UNAVAILABLE)?;
        if count != ordinal - floor
            || bad_pending
            || (count > 0 && (first != floor.checked_add(1) || last != Some(ordinal)))
        {
            return Err(UNAVAILABLE);
        }
        Ok(Head {
            ordinal,
            floor,
            pending: pending != 0,
        })
    }

    pub(super) async fn verify(&self, live: &PgPool) -> Result<(), &'static str> {
        self.verify_or_replay(live, None).await
    }

    pub(super) async fn reconcile(&self, live: &PgPool, cutoff: i64) -> Result<(), &'static str> {
        self.verify_or_replay(live, Some(cutoff)).await
    }

    async fn verify_or_replay(
        &self,
        live: &PgPool,
        cutoff: Option<i64>,
    ) -> Result<(), &'static str> {
        let mut live = live.begin().await.map_err(|_| UNAVAILABLE)?;
        lock(&mut live).await.map_err(|_| UNAVAILABLE)?;
        let saved = checkpoint(&mut live).await.map_err(|_| UNAVAILABLE)?;
        let mut journal = self.pool.begin().await.map_err(|_| UNAVAILABLE)?;
        let head = self.head(&mut journal).await?;
        if cutoff.is_none() {
            return if saved == Some((self.id, head.ordinal)) && !head.pending {
                Ok(())
            } else {
                Err(UNAVAILABLE)
            };
        }
        if cutoff != Some(head.ordinal) {
            return Err(UNAVAILABLE);
        }
        let applied = match saved {
            None if head.ordinal == 0 => 0,
            Some((id, applied)) if id == self.id => applied,
            _ => return Err(UNAVAILABLE),
        };
        if applied < head.floor || applied > head.ordinal {
            return Err(UNAVAILABLE);
        }
        sqlx::query("SET LOCAL synchronous_commit = on")
            .execute(&mut *journal)
            .await
            .map_err(|_| UNAVAILABLE)?;
        let records = sqlx::query_as::<_, Plan>(
            "SELECT account_id AS account, admission_ids AS admissions, space_ids AS spaces
             FROM hibi_deletion_journal.intents WHERE ordinal > $1 ORDER BY ordinal",
        )
        .bind(applied)
        .fetch_all(&mut *journal)
        .await
        .map_err(|_| UNAVAILABLE)?;
        sqlx::query("SET LOCAL synchronous_commit = on")
            .execute(&mut *live)
            .await
            .map_err(|_| UNAVAILABLE)?;
        for plan in records {
            deletion::replay(&mut live, plan)
                .await
                .map_err(|_| UNAVAILABLE)?;
        }
        save(&mut live, self.id, head.ordinal)
            .await
            .map_err(|_| UNAVAILABLE)?;
        live.commit().await.map_err(|_| UNAVAILABLE)?;
        if head.pending {
            complete_head(&mut journal, head.ordinal)
                .await
                .map_err(|_| UNAVAILABLE)?;
        }
        journal.commit().await.map_err(|_| UNAVAILABLE)
    }

    async fn persist(
        &self,
        live: &mut PgConnection,
        operation: Uuid,
        plan: &Plan,
    ) -> Result<(), &'static str> {
        let saved = checkpoint(live).await.map_err(|_| UNAVAILABLE)?;
        let mut journal = self.pool.begin().await.map_err(|_| UNAVAILABLE)?;
        let head = self.head(&mut journal).await?;
        if saved != Some((self.id, head.ordinal)) {
            return Err(UNAVAILABLE);
        }
        let next = head.ordinal.checked_add(1).ok_or(UNAVAILABLE)?;
        if head.pending {
            complete_head(&mut journal, head.ordinal)
                .await
                .map_err(|_| UNAVAILABLE)?;
        }
        sqlx::query("SET LOCAL synchronous_commit = on")
            .execute(&mut *journal)
            .await
            .map_err(|_| UNAVAILABLE)?;
        sqlx::query(
            "INSERT INTO hibi_deletion_journal.intents (ordinal, operation, account_id, admission_ids, space_ids)
             VALUES ($1, $2, $3, $4, $5)",
        ).bind(next).bind(operation).bind(plan.account).bind(&plan.admissions).bind(&plan.spaces)
            .execute(&mut *journal).await.map_err(|_| UNAVAILABLE)?;
        sqlx::query("UPDATE hibi_deletion_journal.state SET head = $1 WHERE singleton")
            .bind(next)
            .execute(&mut *journal)
            .await
            .map_err(|_| UNAVAILABLE)?;
        journal.commit().await.map_err(|_| UNAVAILABLE)?;
        sqlx::query("SET LOCAL synchronous_commit = on")
            .execute(&mut *live)
            .await
            .map_err(|_| UNAVAILABLE)?;
        save(live, self.id, next).await.map_err(|_| UNAVAILABLE)
    }
}

async fn complete_head(conn: &mut PgConnection, ordinal: i64) -> Result<(), sqlx::Error> {
    sqlx::query("UPDATE hibi_deletion_journal.intents SET completed = true WHERE ordinal = $1")
        .bind(ordinal)
        .execute(conn)
        .await?;
    Ok(())
}

impl Journal for Store {
    fn record<'a>(
        &'a self,
        conn: &'a mut PgConnection,
        operation: Uuid,
        plan: &'a Plan,
    ) -> JournalResult<'a> {
        Box::pin(async move {
            self.persist(conn, operation, plan)
                .await
                .map_err(|_| ApiError::DeletionUnavailable)
        })
    }

    fn complete(&self, operation: Uuid) -> JournalResult<'_> {
        Box::pin(async move {
            let mut tx = self
                .pool
                .begin()
                .await
                .map_err(|_| ApiError::DeletionUnavailable)?;
            sqlx::query("SET LOCAL synchronous_commit = on")
                .execute(&mut *tx)
                .await
                .map_err(|_| ApiError::DeletionUnavailable)?;
            let result = sqlx::query(
                "UPDATE hibi_deletion_journal.intents SET completed = true WHERE operation = $1",
            )
            .bind(operation)
            .execute(&mut *tx)
            .await
            .map_err(|_| ApiError::DeletionUnavailable)?;
            if result.rows_affected() != 1 {
                return Err(ApiError::DeletionUnavailable);
            }
            tx.commit().await.map_err(|_| ApiError::DeletionUnavailable)
        })
    }
}
