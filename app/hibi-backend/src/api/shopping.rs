use super::{
    Api, ApiError,
    spaces::{is_member, lock_space},
};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, State, rejection::JsonRejection},
    http::{HeaderMap, StatusCode},
    routing::{delete, get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};
use sqlx::{Postgres, Transaction, types::Uuid};
use std::collections::HashMap;

pub(super) fn routes() -> Router<Api> {
    Router::new()
        .route(
            "/api/v1/spaces/{space}/shopping/carts",
            get(list).post(create_cart),
        )
        .route(
            "/api/v1/spaces/{space}/shopping/carts/{cart}",
            delete(delete_cart),
        )
        .route(
            "/api/v1/spaces/{space}/shopping/carts/{cart}/items",
            post(create_item),
        )
        .route(
            "/api/v1/spaces/{space}/shopping/carts/{cart}/items/{item}",
            delete(delete_item),
        )
        // Max-length inputs also fit when supplementary Unicode characters use JSON escapes.
        .layer(DefaultBodyLimit::max(8192))
}

#[derive(Deserialize)]
struct CartInput {
    name: String,
}

#[derive(Deserialize)]
struct ItemInput {
    name: String,
    quantity: Option<String>,
    note: Option<String>,
}

#[derive(sqlx::FromRow)]
struct Item {
    id: Uuid,
    cart_id: Uuid,
    name: String,
    quantity: Option<String>,
    note: Option<String>,
}

impl Item {
    fn into_json(self) -> Value {
        json!({"id": self.id.to_string(), "name": self.name, "quantity": self.quantity, "note": self.note})
    }
}

fn cart_json((id, name): (Uuid, String), items: Vec<Value>) -> Value {
    json!({"id": id.to_string(), "name": name, "items": items})
}

fn resource_id(value: &str) -> Result<Uuid, ApiError> {
    Uuid::parse_str(value).map_err(|_| ApiError::ShoppingNotFound)
}

fn optional_text(value: Option<&str>, max: usize) -> Result<Option<&str>, ApiError> {
    let Some(value) = value else { return Ok(None) };
    let trimmed = value.trim();
    if value.chars().any(char::is_control) || trimmed.chars().count() > max {
        return Err(ApiError::InvalidShoppingInput);
    }
    Ok((!trimmed.is_empty()).then_some(trimmed))
}

fn name(value: &str) -> Result<&str, ApiError> {
    optional_text(Some(value), 120)?.ok_or(ApiError::InvalidShoppingInput)
}

async fn locked_member_space(
    api: &Api,
    headers: &HeaderMap,
    space: &str,
) -> Result<(Transaction<'static, Postgres>, Uuid), ApiError> {
    let account = api.account(headers).await?;
    let space = resource_id(space)?;
    let mut tx = api.pool.begin().await?;
    // Leave and invitation acceptance take the same lock before changing membership.
    lock_space(&mut tx, space)
        .await
        .map_err(|error| match error {
            ApiError::SpaceNotFound => ApiError::ShoppingNotFound,
            error => error,
        })?;
    if !is_member(&mut tx, space, account).await? {
        return Err(ApiError::ShoppingNotFound);
    }
    Ok((tx, space))
}

async fn list(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let (mut tx, space) = locked_member_space(&api, &headers, &space).await?;
    let carts: Vec<(Uuid, String)> = sqlx::query_as(
        "SELECT id, name FROM shopping_carts WHERE space_id = $1 ORDER BY created_at, id",
    )
    .bind(space)
    .fetch_all(&mut *tx)
    .await?;
    let items: Vec<Item> = sqlx::query_as(
        "SELECT i.id, i.cart_id, i.name, i.quantity, i.note FROM shopping_items i \
         JOIN shopping_carts c ON c.id = i.cart_id WHERE c.space_id = $1 \
         ORDER BY i.cart_id, i.created_at, i.id",
    )
    .bind(space)
    .fetch_all(&mut *tx)
    .await?;
    tx.commit().await?;

    let mut by_cart = HashMap::<_, Vec<_>>::new();
    for item in items {
        by_cart
            .entry(item.cart_id)
            .or_default()
            .push(item.into_json());
    }
    let carts: Vec<_> = carts
        .into_iter()
        .map(|(id, name)| cart_json((id, name), by_cart.remove(&id).unwrap_or_default()))
        .collect();
    Ok(Json(json!({"carts": carts})))
}

async fn create_cart(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
    input: Result<Json<CartInput>, JsonRejection>,
) -> Result<(StatusCode, Json<Value>), ApiError> {
    let (mut tx, space) = locked_member_space(&api, &headers, &space).await?;
    let Json(input) = input.map_err(|_| ApiError::InvalidShoppingInput)?;
    let cart = sqlx::query_as(
        "INSERT INTO shopping_carts (space_id, name) VALUES ($1, $2) RETURNING id, name",
    )
    .bind(space)
    .bind(name(&input.name)?)
    .fetch_one(&mut *tx)
    .await?;
    tx.commit().await?;
    Ok((StatusCode::CREATED, Json(cart_json(cart, vec![]))))
}

async fn delete_cart(
    State(api): State<Api>,
    headers: HeaderMap,
    Path((space, cart)): Path<(String, String)>,
) -> Result<StatusCode, ApiError> {
    let (mut tx, space) = locked_member_space(&api, &headers, &space).await?;
    let changed = sqlx::query("DELETE FROM shopping_carts WHERE space_id = $1 AND id = $2")
        .bind(space)
        .bind(resource_id(&cart)?)
        .execute(&mut *tx)
        .await?;
    if changed.rows_affected() == 0 {
        return Err(ApiError::ShoppingNotFound);
    }
    tx.commit().await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn create_item(
    State(api): State<Api>,
    headers: HeaderMap,
    Path((space, cart)): Path<(String, String)>,
    input: Result<Json<ItemInput>, JsonRejection>,
) -> Result<(StatusCode, Json<Value>), ApiError> {
    let (mut tx, space) = locked_member_space(&api, &headers, &space).await?;
    let cart = resource_id(&cart)?;
    let exists: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM shopping_carts WHERE space_id = $1 AND id = $2)",
    )
    .bind(space)
    .bind(cart)
    .fetch_one(&mut *tx)
    .await?;
    if !exists {
        return Err(ApiError::ShoppingNotFound);
    }
    let Json(input) = input.map_err(|_| ApiError::InvalidShoppingInput)?;
    let item: Item = sqlx::query_as(
        "INSERT INTO shopping_items (cart_id, name, quantity, note) VALUES ($1, $2, $3, $4) \
         RETURNING id, cart_id, name, quantity, note",
    )
    .bind(cart)
    .bind(name(&input.name)?)
    .bind(optional_text(input.quantity.as_deref(), 60)?)
    .bind(optional_text(input.note.as_deref(), 280)?)
    .fetch_one(&mut *tx)
    .await?;
    tx.commit().await?;
    Ok((StatusCode::CREATED, Json(item.into_json())))
}

async fn delete_item(
    State(api): State<Api>,
    headers: HeaderMap,
    Path((space, cart, item)): Path<(String, String, String)>,
) -> Result<StatusCode, ApiError> {
    let (mut tx, space) = locked_member_space(&api, &headers, &space).await?;
    let changed = sqlx::query(
        "DELETE FROM shopping_items i USING shopping_carts c \
         WHERE c.space_id = $1 AND c.id = $2 AND i.cart_id = c.id AND i.id = $3",
    )
    .bind(space)
    .bind(resource_id(&cart)?)
    .bind(resource_id(&item)?)
    .execute(&mut *tx)
    .await?;
    if changed.rows_affected() == 0 {
        return Err(ApiError::ShoppingNotFound);
    }
    tx.commit().await?;
    Ok(StatusCode::NO_CONTENT)
}
