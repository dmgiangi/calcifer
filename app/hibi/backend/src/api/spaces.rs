use super::{Api, ApiError, deletion};
use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, StatusCode},
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};
use sqlx::{PgConnection, types::Uuid};

pub(super) fn routes() -> Router<Api> {
    Router::new()
        .route("/api/v1/spaces", get(list).post(create))
        .route("/api/v1/spaces/{space}", get(detail))
        .route("/api/v1/spaces/{space}/leave", post(leave))
}

#[derive(Deserialize)]
struct SpaceInput {
    name: String,
}

type Space = (Uuid, String);

pub(super) fn space_json((id, name): Space) -> Value {
    json!({"id": id.to_string(), "name": name})
}

pub(super) fn space_id(value: &str) -> Result<Uuid, ApiError> {
    Uuid::parse_str(value).map_err(|_| ApiError::SpaceNotFound)
}

async fn list(State(api): State<Api>, headers: HeaderMap) -> Result<Json<Value>, ApiError> {
    let account = api.account(&headers).await?;
    let spaces: Vec<Space> = sqlx::query_as(
        "SELECT s.id, s.name FROM spaces s JOIN space_memberships m ON m.space_id = s.id \
         WHERE m.account_id = $1 AND m.left_at IS NULL ORDER BY s.name_key, s.id",
    )
    .bind(account)
    .fetch_all(&api.pool)
    .await?;
    Ok(Json(
        json!({"spaces": spaces.into_iter().map(space_json).collect::<Vec<_>>()}),
    ))
}

async fn detail(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let account = api.account(&headers).await?;
    let space = space_id(&space)?;
    let entry: Space = sqlx::query_as(
        "SELECT s.id, s.name FROM spaces s JOIN space_memberships m ON m.space_id = s.id \
         WHERE s.id = $1 AND m.account_id = $2 AND m.left_at IS NULL",
    )
    .bind(space)
    .bind(account)
    .fetch_optional(&api.pool)
    .await?
    .ok_or(ApiError::SpaceNotFound)?;
    Ok(Json(space_json(entry)))
}

async fn create(
    State(api): State<Api>,
    headers: HeaderMap,
    Json(input): Json<SpaceInput>,
) -> Result<(StatusCode, Json<Value>), ApiError> {
    let account = api.account(&headers).await?;
    let name = input.name.trim();
    if name.is_empty() || name.chars().count() > 120 || name.chars().any(char::is_control) {
        return Err(ApiError::InvalidSpaceName);
    }
    let key: String = name.chars().flat_map(char::to_lowercase).collect();
    let mut tx = api.pool.begin().await?;
    lock_account(&mut tx, account).await?;
    let conflict: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM spaces s JOIN space_memberships m ON m.space_id = s.id \
          WHERE m.account_id = $1 AND m.left_at IS NULL AND s.name_key = $2)",
    )
    .bind(account)
    .bind(&key)
    .fetch_one(&mut *tx)
    .await?;
    if conflict {
        return Err(ApiError::SpaceNameConflict);
    }
    let entry: Space =
        sqlx::query_as("INSERT INTO spaces (name, name_key) VALUES ($1, $2) RETURNING id, name")
            .bind(name)
            .bind(key)
            .fetch_one(&mut *tx)
            .await?;
    add_membership(&mut tx, entry.0, account).await?;
    tx.commit().await?;
    Ok((StatusCode::CREATED, Json(space_json(entry))))
}

async fn leave(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
) -> Result<StatusCode, ApiError> {
    let account = api.account(&headers).await?;
    let space = space_id(&space)?;
    let mut tx = api.pool.begin().await?;
    if api.deletion.is_some() {
        crate::deletion_journal::lock(&mut tx).await?;
    }
    lock_account(&mut tx, account).await?;
    lock_space(&mut tx, space).await?;
    let ended = sqlx::query(
        "UPDATE space_memberships SET left_at = GREATEST(clock_timestamp(), joined_at) \
         WHERE space_id = $1 AND account_id = $2 AND left_at IS NULL",
    )
    .bind(space)
    .bind(account)
    .execute(&mut *tx)
    .await?;
    if ended.rows_affected() == 0 {
        return Err(ApiError::SpaceNotFound);
    }
    if let Some(policy) = &api.deletion {
        if deletion::purge_if_orphan(&mut tx, space).await? {
            policy
                .commit(
                    tx,
                    deletion::Plan {
                        account: None,
                        admissions: Vec::new(),
                        spaces: vec![space],
                    },
                )
                .await?;
        } else {
            tx.commit().await?;
        }
    } else {
        sqlx::query(
            "UPDATE space_invitations SET revoked_at = GREATEST(clock_timestamp(), issued_at) \
             WHERE space_id = $1 AND revoked_at IS NULL AND accepted_at IS NULL \
             AND NOT EXISTS (SELECT 1 FROM space_memberships WHERE space_id = $1 AND left_at IS NULL)",
        )
        .bind(space)
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;
    }
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn lock_account(conn: &mut PgConnection, account: Uuid) -> Result<(), ApiError> {
    sqlx::query_scalar::<_, Uuid>(
        "SELECT id FROM accounts WHERE id = $1 AND retired_at IS NULL FOR NO KEY UPDATE",
    )
    .bind(account)
    .fetch_optional(conn)
    .await?
    .ok_or(ApiError::Unauthorized)?;
    Ok(())
}

pub(super) async fn lock_space(conn: &mut PgConnection, space: Uuid) -> Result<Space, ApiError> {
    sqlx::query_as("SELECT id, name FROM spaces WHERE id = $1 FOR NO KEY UPDATE")
        .bind(space)
        .fetch_optional(conn)
        .await?
        .ok_or(ApiError::SpaceNotFound)
}

pub(super) async fn is_member(
    conn: &mut PgConnection,
    space: Uuid,
    account: Uuid,
) -> Result<bool, ApiError> {
    Ok(sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM space_memberships \
         WHERE space_id = $1 AND account_id = $2 AND left_at IS NULL)",
    )
    .bind(space)
    .bind(account)
    .fetch_one(conn)
    .await?)
}

pub(super) async fn add_membership(
    conn: &mut PgConnection,
    space: Uuid,
    account: Uuid,
) -> Result<(), ApiError> {
    sqlx::query("INSERT INTO space_memberships (space_id, account_id) VALUES ($1, $2)")
        .bind(space)
        .bind(account)
        .execute(conn)
        .await?;
    Ok(())
}
