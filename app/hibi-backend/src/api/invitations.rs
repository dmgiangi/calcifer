use super::{
    Api, ApiError,
    spaces::{add_membership, lock_account, lock_space, space_id, space_json},
};
use aws_lc_rs::{digest, rand};
use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, StatusCode},
    routing::{delete, get, post},
};
use chrono::{DateTime, SecondsFormat, Utc};
use serde::Deserialize;
use serde_json::{Value, json};
use sqlx::{PgConnection, types::Uuid};
use std::fmt::Write;

const CODE_BYTES: usize = 24;

type Invite = (Uuid, DateTime<Utc>);

pub(super) fn routes() -> Router<Api> {
    Router::new()
        .route("/api/v1/spaces/{space}/invitations", get(list).post(issue))
        .route(
            "/api/v1/spaces/{space}/invitations/{invite}",
            delete(revoke),
        )
        .route("/api/v1/invitations/accept", post(accept))
}

fn invite_json((id, expiry): Invite) -> Value {
    json!({"id": id.to_string(), "expires_at": expiry.to_rfc3339_opts(SecondsFormat::Millis, true)})
}

fn new_code() -> Result<String, ApiError> {
    let mut random = [0_u8; CODE_BYTES];
    rand::fill(&mut random).map_err(|_| ApiError::CodeUnavailable)?;
    let mut text = String::with_capacity(2 * CODE_BYTES);
    for byte in random {
        write!(text, "{byte:02x}").expect("writing to a string is infallible");
    }
    Ok(text)
}

fn code_digest(code: &str) -> digest::Digest {
    digest::digest(&digest::SHA256, code.as_bytes())
}

async fn is_member(conn: &mut PgConnection, space: Uuid, account: Uuid) -> Result<bool, ApiError> {
    Ok(sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM space_memberships WHERE space_id = $1 AND account_id = $2 AND left_at IS NULL)")
        .bind(space).bind(account).fetch_one(conn).await?)
}

async fn require_member(
    conn: &mut PgConnection,
    space: Uuid,
    account: Uuid,
) -> Result<(), ApiError> {
    if is_member(conn, space, account).await? {
        Ok(())
    } else {
        Err(ApiError::SpaceNotFound)
    }
}

async fn list(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let account = api.account(&headers).await?;
    let space = space_id(&space)?;
    let rows: Vec<(Option<Uuid>, Option<DateTime<Utc>>)> = sqlx::query_as(
        "SELECT i.id, i.expires_at FROM space_memberships m LEFT JOIN space_invitations i \
         ON i.space_id = m.space_id AND i.accepted_at IS NULL AND i.revoked_at IS NULL AND i.expires_at > statement_timestamp() \
         WHERE m.space_id = $1 AND m.account_id = $2 AND m.left_at IS NULL ORDER BY i.expires_at, i.id",
    ).bind(space).bind(account).fetch_all(&api.pool).await?;
    if rows.is_empty() {
        return Err(ApiError::SpaceNotFound);
    }
    let invitations: Vec<Value> = rows
        .into_iter()
        .filter_map(|(id, expiry)| id.zip(expiry))
        .map(invite_json)
        .collect();
    Ok(Json(json!({"invitations": invitations})))
}

async fn issue(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
) -> Result<(StatusCode, Json<Value>), ApiError> {
    let account = api.account(&headers).await?;
    let space = space_id(&space)?;
    let mut tx = api.pool.begin().await?;
    lock_space(&mut tx, space).await?;
    require_member(&mut tx, space, account).await?;
    let code = new_code()?;
    let digest = code_digest(&code);
    let invitation: Invite = sqlx::query_as(
        "INSERT INTO space_invitations (space_id, created_by, code_digest, issued_at, expires_at) \
         VALUES ($1, $2, $3, statement_timestamp(), statement_timestamp() + interval '168 hours') RETURNING id, expires_at",
    ).bind(space).bind(account).bind(digest.as_ref()).fetch_one(&mut *tx).await?;
    tx.commit().await?;
    let mut response = invite_json(invitation);
    response["code"] = json!(code);
    Ok((StatusCode::CREATED, Json(response)))
}

async fn revoke(
    State(api): State<Api>,
    headers: HeaderMap,
    Path((space, invite)): Path<(String, String)>,
) -> Result<StatusCode, ApiError> {
    let account = api.account(&headers).await?;
    let space = space_id(&space)?;
    let invite = Uuid::parse_str(&invite).map_err(|_| ApiError::InvitationUnavailable)?;
    let mut tx = api.pool.begin().await?;
    lock_space(&mut tx, space).await?;
    require_member(&mut tx, space, account).await?;
    let changed = sqlx::query(
        "UPDATE space_invitations SET revoked_at = GREATEST(statement_timestamp(), issued_at) \
         WHERE id = $1 AND space_id = $2 AND revoked_at IS NULL AND accepted_at IS NULL AND expires_at > statement_timestamp()",
    ).bind(invite).bind(space).execute(&mut *tx).await?;
    if changed.rows_affected() == 0 {
        return Err(ApiError::InvitationUnavailable);
    }
    tx.commit().await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
struct AcceptInput {
    code: String,
}

async fn accept(
    State(api): State<Api>,
    headers: HeaderMap,
    Json(input): Json<AcceptInput>,
) -> Result<Json<Value>, ApiError> {
    let account = api.account(&headers).await?;
    let code = input.code.trim();
    if code.len() != 2 * CODE_BYTES || !code.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(ApiError::InvitationUnavailable);
    }
    let digest = code_digest(&code.to_ascii_lowercase());
    let mut tx = api.pool.begin().await?;
    lock_account(&mut tx, account).await?;
    let (invitation, space): (Uuid, Uuid) = sqlx::query_as(
        "SELECT id, space_id FROM space_invitations WHERE code_digest = $1 AND revoked_at IS NULL AND accepted_at IS NULL AND expires_at > statement_timestamp()",
    ).bind(digest.as_ref()).fetch_optional(&mut *tx).await?.ok_or(ApiError::InvitationUnavailable)?;
    let entry = lock_space(&mut tx, space).await?;
    let consumed = sqlx::query(
        "UPDATE space_invitations SET accepted_at = GREATEST(statement_timestamp(), issued_at), accepted_by = $2 \
         WHERE id = $1 AND revoked_at IS NULL AND accepted_at IS NULL AND expires_at > statement_timestamp()",
    ).bind(invitation).bind(account).execute(&mut *tx).await?;
    if consumed.rows_affected() == 0 {
        return Err(ApiError::InvitationUnavailable);
    }
    if is_member(&mut tx, space, account).await? {
        tx.rollback().await?;
        return Err(ApiError::AlreadyMember);
    }
    add_membership(&mut tx, space, account).await?;
    tx.commit().await?;
    Ok(Json(space_json(entry)))
}
