use super::{Api, ApiError, spaces::lock_account};
use crate::{deletion_web, google_auth::GOOGLE_ISSUER, session_store};
use axum::{
    body::Bytes,
    extract::{OriginalUri, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use sqlx::{PgConnection, PgExecutor, Postgres, Transaction, types::Uuid};
use std::{future::Future, pin::Pin, sync::Arc};

#[derive(sqlx::FromRow)]
pub(crate) struct Plan {
    pub(crate) account: Option<Uuid>,
    pub(crate) admissions: Vec<Uuid>,
    pub(crate) spaces: Vec<Uuid>,
}

pub(crate) type JournalResult<'a> = Pin<Box<dyn Future<Output = Result<(), ApiError>> + Send + 'a>>;

pub(crate) trait Journal: Send + Sync {
    fn record<'a>(
        &'a self,
        conn: &'a mut PgConnection,
        operation: Uuid,
        plan: &'a Plan,
    ) -> JournalResult<'a>;
    fn complete(&self, operation: Uuid) -> JournalResult<'_>;
}

#[derive(Clone)]
pub(crate) enum CommitPolicy {
    DatabaseOnly,
    Journal(Arc<dyn Journal>),
}

impl CommitPolicy {
    pub(super) async fn commit(
        &self,
        mut tx: Transaction<'_, Postgres>,
        plan: Plan,
    ) -> Result<(), ApiError> {
        if let Self::Journal(journal) = self {
            let operation: Uuid = sqlx::query_scalar("SELECT gen_random_uuid()")
                .fetch_one(&mut *tx)
                .await?;
            journal.record(&mut tx, operation, &plan).await?;
            tx.commit().await?;
            return journal.complete(operation).await;
        }
        Ok(tx.commit().await?)
    }
}

pub(super) async fn delete(
    State(api): State<Api>,
    OriginalUri(uri): OriginalUri,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let mut response = delete_account(&api, uri.query().is_some(), &headers, &body)
        .await
        .into_response();
    let portal = deletion_web::portal_origin(&headers);
    deletion_web::cors(response.headers_mut(), portal);
    if portal
        && response.status() == StatusCode::NO_CONTENT
        && deletion_web::grant(&headers).is_some()
    {
        deletion_web::clear_grant(&mut response);
    }
    response
}

pub(super) async fn preflight(headers: HeaderMap) -> Response {
    if !deletion_web::portal_origin(&headers)
        || !headers
            .get(header::ACCESS_CONTROL_REQUEST_METHOD)
            .is_some_and(|method| method == "DELETE")
    {
        return StatusCode::FORBIDDEN.into_response();
    }
    let mut response = (
        StatusCode::NO_CONTENT,
        [(header::ACCESS_CONTROL_ALLOW_METHODS, "DELETE")],
    )
        .into_response();
    deletion_web::cors(response.headers_mut(), true);
    response.headers_mut().insert(
        header::VARY,
        header::HeaderValue::from_static("Origin, Access-Control-Request-Method"),
    );
    response
}

enum Credential<'a> {
    Android(&'a str),
    Web(&'a str),
}

async fn authorized<'c>(
    database: impl PgExecutor<'c>,
    credential: &Credential<'_>,
) -> Result<Uuid, ApiError> {
    let account = match credential {
        Credential::Android(value) => session_store::authorize(database, value)
            .await
            .map_err(|_| ApiError::Database)?
            .map(|access| access.account_id),
        Credential::Web(value) => deletion_web::grant_account(database, value).await?,
    };
    account.ok_or(ApiError::Unauthorized)
}

async fn delete_account(
    api: &Api,
    has_query: bool,
    headers: &HeaderMap,
    body: &[u8],
) -> Result<StatusCode, ApiError> {
    let policy = api.deletion.as_ref().ok_or(ApiError::DeletionUnavailable)?;
    let credential = if headers.contains_key(header::AUTHORIZATION) {
        Credential::Android(crate::bearer(headers).ok_or(ApiError::Unauthorized)?)
    } else {
        Credential::Web(deletion_web::grant(headers).ok_or(ApiError::Unauthorized)?)
    };
    let account = authorized(&api.pool, &credential).await?;
    if has_query || !body.is_empty() {
        return Err(ApiError::InvalidDeletionRequest);
    }
    let mut tx = api.pool.begin().await?;
    crate::deletion_journal::lock(&mut tx).await?;
    // Google sign-in takes its admission lock before issuing a session.
    let admissions = lock_admissions(&mut tx, account).await?;
    lock_account(&mut tx, account).await?;
    // Renewal rotates the access digest under a session lock; recheck after it.
    sqlx::query("SELECT id FROM hibi_sessions WHERE account_id = $1 ORDER BY id FOR UPDATE")
        .bind(account)
        .execute(&mut *tx)
        .await?;
    if authorized(&mut *tx, &credential).await? != account {
        return Err(ApiError::Unauthorized);
    }
    let spaces = retire_account(&mut tx, account, true).await?;
    policy
        .commit(
            tx,
            Plan {
                account: Some(account),
                admissions,
                spaces,
            },
        )
        .await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn lock_admissions(conn: &mut PgConnection, account: Uuid) -> Result<Vec<Uuid>, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT recovery_id FROM hibi_google_admissions WHERE existing_account_id = $1 OR subject IN (
             SELECT subject FROM login_identities WHERE account_id = $1 AND issuer = $2
         ) ORDER BY subject FOR UPDATE",
    )
    .bind(account)
    .bind(GOOGLE_ISSUER)
    .fetch_all(conn)
    .await
}

pub(crate) async fn replay(conn: &mut PgConnection, plan: Plan) -> Result<(), sqlx::Error> {
    if let Some(account) = plan.account {
        sqlx::query("DELETE FROM hibi_google_admissions WHERE recovery_id = ANY($1)")
            .bind(&plan.admissions)
            .execute(&mut *conn)
            .await?;
        retire_account(conn, account, false).await?;
    }
    for space in plan.spaces {
        sqlx::query("SELECT id FROM spaces WHERE id = $1 FOR NO KEY UPDATE")
            .bind(space)
            .execute(&mut *conn)
            .await?;
        purge_space(conn, space).await?;
    }
    Ok(())
}

async fn retire_account(
    conn: &mut PgConnection,
    account: Uuid,
    purge_orphans: bool,
) -> Result<Vec<Uuid>, sqlx::Error> {
    sqlx::query(
        "SELECT id FROM spaces WHERE id IN (SELECT space_id FROM space_memberships WHERE account_id = $1)
         ORDER BY id FOR NO KEY UPDATE",
    )
    .bind(account)
    .execute(&mut *conn)
    .await?;
    sqlx::query(
        "UPDATE accounts SET retired_at = clock_timestamp() WHERE id = $1 AND retired_at IS NULL",
    )
    .bind(account)
    .execute(&mut *conn)
    .await?;
    sqlx::query(
        "DELETE FROM hibi_google_admissions WHERE existing_account_id = $1 OR subject IN (
             SELECT subject FROM login_identities WHERE account_id = $1 AND issuer = $2
         )",
    )
    .bind(account)
    .bind(GOOGLE_ISSUER)
    .execute(&mut *conn)
    .await?;
    for statement in [
        "DELETE FROM login_identities WHERE account_id = $1",
        "DELETE FROM hibi_google_challenges WHERE link_account_id = $1",
        "DELETE FROM hibi_sessions WHERE account_id = $1",
        "DELETE FROM hibi_deletion_web_grants WHERE account_id = $1",
        "DELETE FROM shopping_cart_positions WHERE account_id = $1",
        "UPDATE space_invitations SET revoked_at = GREATEST(clock_timestamp(), issued_at)
         WHERE created_by = $1 AND accepted_at IS NULL AND revoked_at IS NULL",
    ] {
        execute(conn, statement, account).await?;
    }
    let departed: Vec<Uuid> = sqlx::query_scalar(
        "UPDATE space_memberships SET left_at = GREATEST(clock_timestamp(), joined_at)
         WHERE account_id = $1 AND left_at IS NULL RETURNING space_id",
    )
    .bind(account)
    .fetch_all(&mut *conn)
    .await?;
    let mut purged = Vec::new();
    for space in departed {
        if purge_orphans && purge_if_orphan(conn, space).await? {
            purged.push(space);
        }
    }
    execute(
        conn,
        "DELETE FROM shopping_item_archive WHERE created_by = $1",
        account,
    )
    .await?;
    execute(
        conn,
        "WITH attributable AS (
             SELECT id, (catalog_product_source = 'catalog' AND catalog_draft_product = 'present'
                        AND catalog_resolved_product_id IS NOT NULL) IS TRUE AS keep_name
             FROM shopping_items WHERE created_by = $1
         ) UPDATE shopping_items AS item SET
             name = CASE WHEN keep_name THEN item.name ELSE 'Item' END,
             quantity = CASE WHEN catalog_quantity_milli IS NOT NULL THEN quantity END,
             note = NULL,
             catalog_reported_product_id = NULL,
             catalog_product_source = CASE WHEN keep_name THEN catalog_product_source END,
             catalog_resolved_product_id = CASE WHEN keep_name THEN catalog_resolved_product_id END
         FROM attributable WHERE item.id = attributable.id",
        account,
    )
    .await?;
    purged.sort_unstable();
    Ok(purged)
}

pub(super) async fn purge_if_orphan(
    conn: &mut PgConnection,
    space: Uuid,
) -> Result<bool, sqlx::Error> {
    let occupied: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM space_memberships WHERE space_id = $1 AND left_at IS NULL)",
    )
    .bind(space)
    .fetch_one(&mut *conn)
    .await?;
    if occupied {
        return Ok(false);
    }
    purge_space(conn, space).await?;
    Ok(true)
}

async fn purge_space(conn: &mut PgConnection, space: Uuid) -> Result<(), sqlx::Error> {
    for statement in [
        "DELETE FROM shopping_item_archive WHERE space_id = $1",
        "DELETE FROM space_invitations WHERE space_id = $1",
        "DELETE FROM space_memberships WHERE space_id = $1",
        "DELETE FROM spaces WHERE id = $1",
    ] {
        execute(conn, statement, space).await?;
    }
    Ok(())
}

async fn execute(
    conn: &mut PgConnection,
    statement: &'static str,
    id: Uuid,
) -> Result<(), sqlx::Error> {
    sqlx::query(statement).bind(id).execute(conn).await?;
    Ok(())
}
