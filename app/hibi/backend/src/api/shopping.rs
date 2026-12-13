use super::{
    Api, ApiError,
    spaces::{is_member, lock_space},
};
use crate::shopping_catalog::audit;
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, State, rejection::JsonRejection},
    http::{HeaderMap, StatusCode},
    routing::{delete, get, post, put},
};
use serde::Deserialize;
use serde_json::{Value, json, value::RawValue};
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
            "/api/v1/spaces/{space}/shopping/carts/{cart}/position",
            put(move_cart),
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
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct CartPosition {
    #[serde(deserialize_with = "Deserialize::deserialize")]
    after_cart_id: Option<String>,
}

#[derive(Deserialize)]
struct ItemInput {
    name: String,
    quantity: Option<String>,
    note: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct OptionalContext<'a> {
    #[serde(borrow)]
    catalog_context: Option<&'a RawValue>,
}

#[derive(sqlx::FromRow)]
struct Item {
    id: Uuid,
    cart_id: Uuid,
    name: String,
    quantity: Option<String>,
    note: Option<String>,
    catalog_product_id: Option<String>,
}

impl Item {
    fn into_json(self) -> Value {
        let mut item = json!({"id": self.id.to_string(), "name": self.name, "quantity": self.quantity, "note": self.note});
        if let Some(product_id) = self.catalog_product_id {
            item["catalogProductId"] = json!(product_id);
        }
        item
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
) -> Result<(Transaction<'static, Postgres>, Uuid, Uuid), ApiError> {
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
    Ok((tx, space, account))
}

async fn ordered_carts(
    tx: &mut Transaction<'_, Postgres>,
    space: Uuid,
    account: Uuid,
) -> Result<Vec<(Uuid, String)>, ApiError> {
    Ok(sqlx::query_as(
        "SELECT c.id, c.name FROM shopping_carts c \
         LEFT JOIN shopping_cart_positions p \
           ON p.space_id = c.space_id AND p.cart_id = c.id AND p.account_id = $2 \
         WHERE c.space_id = $1 ORDER BY p.position NULLS LAST, c.created_at, c.id",
    )
    .bind(space)
    .bind(account)
    .fetch_all(&mut **tx)
    .await?)
}

async fn list(
    State(api): State<Api>,
    headers: HeaderMap,
    Path(space): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let (mut tx, space, account) = locked_member_space(&api, &headers, &space).await?;
    let carts = ordered_carts(&mut tx, space, account).await?;
    let items: Vec<Item> = sqlx::query_as(
        "SELECT i.id, i.cart_id, i.name, i.quantity, i.note, \
         CASE WHEN i.catalog_product_source = 'catalog' THEN i.catalog_resolved_product_id END AS catalog_product_id \
         FROM shopping_items i \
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
    let (mut tx, space, _) = locked_member_space(&api, &headers, &space).await?;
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

async fn move_cart(
    State(api): State<Api>,
    headers: HeaderMap,
    Path((space, cart)): Path<(String, String)>,
    input: Result<Json<CartPosition>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    let (mut tx, space, account) = locked_member_space(&api, &headers, &space).await?;
    let cart = resource_id(&cart)?;
    let Json(input) = input.map_err(|_| ApiError::InvalidShoppingInput)?;
    let after = input
        .after_cart_id
        .as_deref()
        .map(resource_id)
        .transpose()?;
    let mut order: Vec<_> = ordered_carts(&mut tx, space, account)
        .await?
        .into_iter()
        .map(|(id, _)| id)
        .collect();
    let from = order
        .iter()
        .position(|id| *id == cart)
        .ok_or(ApiError::ShoppingNotFound)?;
    if after == Some(cart) {
        return Err(ApiError::InvalidShoppingInput);
    }
    order.remove(from);
    let to = match after {
        Some(after) => {
            order
                .iter()
                .position(|id| *id == after)
                .ok_or(ApiError::ShoppingNotFound)?
                + 1
        }
        None => 0,
    };
    order.insert(to, cart);
    sqlx::query("DELETE FROM shopping_cart_positions WHERE space_id = $1 AND account_id = $2")
        .bind(space)
        .bind(account)
        .execute(&mut *tx)
        .await?;
    sqlx::query(
        "INSERT INTO shopping_cart_positions (space_id, account_id, cart_id, position) \
         SELECT $1, $2, id, position FROM unnest($3::uuid[]) WITH ORDINALITY AS sorted(id, position)",
    )
    .bind(space)
    .bind(account)
    .bind(&order)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn delete_cart(
    State(api): State<Api>,
    headers: HeaderMap,
    Path((space, cart)): Path<(String, String)>,
) -> Result<StatusCode, ApiError> {
    let (mut tx, space, actor) = locked_member_space(&api, &headers, &space).await?;
    let cart = resource_id(&cart)?;
    // The space lock serializes this with API item creation and removal.
    // The archive mirrors the live row fields, then adds space and removal fields.
    sqlx::query(
        "INSERT INTO shopping_item_archive \
         SELECT i.*, c.space_id, $3, 'cart_deleted', clock_timestamp() FROM shopping_items i \
         JOIN shopping_carts c ON c.id = i.cart_id WHERE c.space_id = $1 AND c.id = $2",
    )
    .bind(space)
    .bind(cart)
    .bind(actor)
    .execute(&mut *tx)
    .await?;
    let changed = sqlx::query("DELETE FROM shopping_carts WHERE space_id = $1 AND id = $2")
        .bind(space)
        .bind(cart)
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
    input: Result<Json<Box<RawValue>>, JsonRejection>,
) -> Result<(StatusCode, Json<Value>), ApiError> {
    let (mut tx, space, actor) = locked_member_space(&api, &headers, &space).await?;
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
    let Json(raw) = input.map_err(|_| ApiError::InvalidShoppingInput)?;
    let input: ItemInput =
        serde_json::from_str(raw.get()).map_err(|_| ApiError::InvalidShoppingInput)?;
    // Parse context separately so duplicate or malformed optional context never invalidates text.
    let context = if raw.get().starts_with('{') {
        serde_json::from_str::<OptionalContext<'_>>(raw.get())
            .ok()
            .and_then(|fields| fields.catalog_context)
    } else {
        None
    };
    let confirmed_name = name(&input.name)?;
    let quantity = optional_text(input.quantity.as_deref(), 60)?;
    let note = optional_text(input.note.as_deref(), 280)?;
    let audit = audit::capture(&mut tx, context, confirmed_name, quantity).await?;
    let item: Item = sqlx::query_as(
        "INSERT INTO shopping_items (cart_id, name, quantity, note, created_by, \
         catalog_reported_revision, catalog_server_revision, catalog_locale, \
         catalog_product_source, catalog_quantity_source, catalog_reported_product_id, \
         catalog_resolved_product_id, catalog_quantity_milli, catalog_quantity_unit, \
         catalog_draft_product, catalog_draft_quantity, catalog_server_product, catalog_server_quantity) \
         VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17,$18) \
         RETURNING id, cart_id, name, quantity, note, \
         CASE WHEN catalog_product_source = 'catalog' THEN catalog_resolved_product_id END AS catalog_product_id",
    )
    .bind(cart)
    .bind(confirmed_name)
    .bind(quantity)
    .bind(note)
    .bind(actor)
    .bind(audit.reported)
    .bind(audit.server)
    .bind(audit.locale)
    .bind(audit.product_source)
    .bind(audit.quantity_source)
    .bind(audit.reported_id)
    .bind(audit.resolved_id)
    .bind(audit.quantity.map(|q| q.milli))
    .bind(audit.quantity.map(|q| q.unit))
    .bind(audit.draft_product)
    .bind(audit.draft_quantity)
    .bind(audit.server_product)
    .bind(audit.server_quantity)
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
    let (mut tx, space, actor) = locked_member_space(&api, &headers, &space).await?;
    let changed = sqlx::query(
        "WITH removed AS (DELETE FROM shopping_items i USING shopping_carts c \
         WHERE c.space_id = $1 AND c.id = $2 AND i.cart_id = c.id AND i.id = $3 RETURNING i.*) \
         INSERT INTO shopping_item_archive \
         SELECT removed.*, $1, $4, 'item_deleted', clock_timestamp() FROM removed",
    )
    .bind(space)
    .bind(resource_id(&cart)?)
    .bind(resource_id(&item)?)
    .bind(actor)
    .execute(&mut *tx)
    .await?;
    if changed.rows_affected() == 0 {
        return Err(ApiError::ShoppingNotFound);
    }
    tx.commit().await?;
    Ok(StatusCode::NO_CONTENT)
}
