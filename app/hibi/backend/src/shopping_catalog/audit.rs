use super::{MAX_REVISION, PUBLICATION_LOCK, kebab_case};
use serde::{Deserialize, Serialize, de::Error};
use serde_json::value::RawValue;
use sqlx::{Postgres, Transaction, types::Json};

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Locale {
    It,
    En,
}

impl Locale {
    fn as_str(self) -> &'static str {
        match self {
            Self::It => "it",
            Self::En => "en",
        }
    }
}

#[derive(Clone, Copy, Deserialize, sqlx::Type)]
#[serde(rename_all = "lowercase")]
#[sqlx(type_name = "shopping_product_source", rename_all = "lowercase")]
pub(crate) enum ProductSource {
    Catalog,
    Manual,
}

#[derive(Clone, Copy, Deserialize, sqlx::Type)]
#[serde(rename_all = "lowercase")]
#[sqlx(type_name = "shopping_quantity_source", rename_all = "lowercase")]
pub(crate) enum QuantitySource {
    Preset,
    Manual,
    None,
}

#[derive(Clone, Copy, Deserialize, Serialize, PartialEq, Eq, sqlx::Type)]
#[serde(rename_all = "lowercase")]
#[sqlx(type_name = "shopping_quantity_unit", rename_all = "lowercase")]
pub(crate) enum Unit {
    Piece,
    Gram,
}

#[derive(Clone, Copy, Deserialize, Serialize, PartialEq, Eq)]
pub(crate) struct Quantity {
    pub milli: i64,
    pub unit: Unit,
}

#[derive(Clone, Copy, Default, PartialEq, Eq, sqlx::Type)]
#[sqlx(type_name = "shopping_catalog_outcome", rename_all = "snake_case")]
pub(crate) enum Outcome {
    #[default]
    Unknown,
    NotApplicable,
    Present,
    Absent,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Context {
    #[serde(deserialize_with = "positive_integer")]
    schema_version: i64,
    #[serde(deserialize_with = "positive_integer")]
    revision: i64,
    locale: Locale,
    product_source: ProductSource,
    #[serde(default, deserialize_with = "non_null_id")]
    product_id: Option<String>,
    quantity_source: QuantitySource,
}

fn non_null_id<'de, D: serde::Deserializer<'de>>(de: D) -> Result<Option<String>, D::Error> {
    let id = String::deserialize(de)?;
    kebab_case(&id)
        .then_some(Some(id))
        .ok_or_else(|| D::Error::custom("invalid catalog ID"))
}

fn positive_integer<'de, D: serde::Deserializer<'de>>(de: D) -> Result<i64, D::Error> {
    let raw = <&RawValue>::deserialize(de)?;
    exact_integer(raw.get()).ok_or_else(|| D::Error::custom("invalid catalog integer"))
}

// JSON Schema treats 41.0 and 4.1e1 as integers. Never round fractional values
// into valid revisions (especially close to the limit of binary64 precision).
fn exact_integer(raw: &str) -> Option<i64> {
    let (base, exponent) = match raw.split_once(['e', 'E']) {
        Some((base, exponent)) => (base, exponent.parse::<i32>().ok()?),
        None => (raw, 0),
    };
    let (whole, fraction) = base.split_once('.').unwrap_or((base, ""));
    if !ascii_digits(whole) || !fraction.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let digits = format!("{whole}{fraction}");
    let digits = digits.trim_start_matches('0');
    let significant = digits.trim_end_matches('0');
    let trailing = i32::try_from(digits.len() - significant.len()).ok()?;
    let power = exponent
        .checked_sub(i32::try_from(fraction.len()).ok()?)?
        .checked_add(trailing)?;
    let number = significant
        .parse::<i64>()
        .ok()?
        .checked_mul(10_i64.checked_pow(power.try_into().ok()?)?)?;
    (1..=MAX_REVISION).contains(&number).then_some(number)
}

#[derive(Deserialize)]
struct ReportedRevision {
    #[serde(deserialize_with = "positive_integer")]
    revision: i64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReportedFormat {
    #[serde(deserialize_with = "positive_integer")]
    schema_version: i64,
}

#[derive(Deserialize, Serialize)]
pub(super) struct Product {
    pub id: String,
    pub it: Vec<String>,
    pub en: Vec<String>,
    pub presets: Vec<Quantity>,
}

impl Product {
    fn named(&self, locale: Locale, name: &str) -> bool {
        let names = match locale {
            Locale::It => &self.it,
            Locale::En => &self.en,
        };
        names.iter().any(|candidate| candidate == name)
    }
}

#[derive(Default)]
pub(crate) struct Audit {
    pub reported: Option<i64>,
    pub server: Option<i64>,
    pub locale: Option<&'static str>,
    pub product_source: Option<ProductSource>,
    pub quantity_source: Option<QuantitySource>,
    pub reported_id: Option<String>,
    pub resolved_id: Option<String>,
    pub quantity: Option<Quantity>,
    pub draft_product: Outcome,
    pub draft_quantity: Outcome,
    pub server_product: Outcome,
    pub server_quantity: Outcome,
}

pub(crate) async fn capture(
    tx: &mut Transaction<'_, Postgres>,
    raw: Option<&RawValue>,
    name: &str,
    quantity: Option<&str>,
) -> Result<Audit, sqlx::Error> {
    let unspecified = if quantity.is_none() {
        Outcome::NotApplicable
    } else {
        Outcome::Unknown
    };
    let mut audit = Audit {
        draft_quantity: unspecified,
        server_quantity: unspecified,
        ..Audit::default()
    };
    // Derived struct deserialization also accepts JSON arrays; object is required here.
    let Some(raw) = raw.map(RawValue::get).filter(|raw| raw.starts_with('{')) else {
        return Ok(audit);
    };
    audit.reported = serde_json::from_str::<ReportedRevision>(raw)
        .ok()
        .map(|r| r.revision);
    let format = serde_json::from_str::<ReportedFormat>(raw)
        .ok()
        .map(|r| r.schema_version);
    if format != Some(1) {
        return Ok(audit);
    }
    // Hold the selected server publication stable until the insert commits.
    sqlx::query("SELECT pg_advisory_xact_lock_shared($1)")
        .bind(PUBLICATION_LOCK)
        .execute(&mut **tx)
        .await?;
    audit.server = sqlx::query_scalar(
        "SELECT revision FROM shopping_catalog_publications WHERE schema_version = 1 ORDER BY revision DESC LIMIT 1",
    )
    .fetch_optional(&mut **tx)
    .await?;
    let Ok(context) = serde_json::from_str::<Context>(raw) else {
        return Ok(audit);
    };
    if context.schema_version != 1
        || matches!(context.product_source, ProductSource::Catalog) != context.product_id.is_some()
    {
        return Ok(audit);
    }
    audit.locale = Some(context.locale.as_str());
    audit.product_source = Some(context.product_source);
    audit.quantity_source = Some(context.quantity_source);
    audit.reported_id = context.product_id;
    let rows = sqlx::query_as::<_, (i64, Option<Json<Vec<Product>>>)>(
        "SELECT revision, lookup FROM shopping_catalog_publications \
         WHERE schema_version = 1 AND (revision = $1 OR revision = $2)",
    )
    .bind(context.revision)
    .bind(audit.server)
    .fetch_all(&mut **tx)
    .await?;
    let lookup = |revision| {
        rows.iter()
            .find(|r| Some(r.0) == revision)
            .and_then(|r| r.1.as_ref())
            .map(|r| r.0.as_slice())
    };
    let Some(draft) = lookup(Some(context.revision)) else {
        return Ok(audit);
    };
    let nfc = sqlx::query_scalar::<_, String>("SELECT normalize($1, NFC)")
        .bind(name)
        .fetch_one(&mut **tx)
        .await?;
    let name = normalized(&nfc);
    let draft_match = if let Some(id) = &audit.reported_id {
        // A claimed selection must resolve by both ID and confirmed text; do not guess.
        draft
            .iter()
            .find(|p| p.id == *id && p.named(context.locale, &name))
            .map_or(Matched::Unknown, Matched::Product)
    } else {
        manual_match(draft, context.locale, &name)
    };
    let server_match = match (draft_match, lookup(audit.server)) {
        (Matched::Product(product), Some(server)) => server
            .iter()
            .find(|p| p.id == product.id)
            .map_or(Matched::Absent, Matched::Product),
        (Matched::Absent, Some(server)) => manual_match(server, context.locale, &name),
        _ => Matched::Unknown,
    };
    let canonical = quantity.and_then(|quantity| parse_quantity(quantity, context.locale));
    (audit.draft_product, audit.draft_quantity) =
        draft_match.outcomes(quantity.is_none(), canonical);
    (audit.server_product, audit.server_quantity) =
        server_match.outcomes(quantity.is_none(), canonical);
    if let Matched::Product(product) = draft_match {
        audit.resolved_id = Some(product.id.clone());
    } else if let Matched::Product(product) = server_match {
        audit.resolved_id = Some(product.id.clone());
    }
    audit.quantity = audit.resolved_id.as_ref().and(canonical);
    Ok(audit)
}

pub(super) fn normalized(nfc: &str) -> String {
    nfc.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

#[derive(Clone, Copy)]
enum Matched<'a> {
    Unknown,
    Absent,
    Product(&'a Product),
}

impl Matched<'_> {
    fn outcomes(self, empty: bool, canonical: Option<Quantity>) -> (Outcome, Outcome) {
        let product = match self {
            Self::Unknown => Outcome::Unknown,
            Self::Absent => Outcome::Absent,
            Self::Product(_) => Outcome::Present,
        };
        let quantity = match (self, canonical) {
            (Self::Absent, _) => Outcome::NotApplicable,
            _ if empty => Outcome::NotApplicable,
            (Self::Product(product), Some(quantity)) if product.presets.contains(&quantity) => {
                Outcome::Present
            }
            (Self::Product(_), Some(_)) => Outcome::Absent,
            _ => Outcome::Unknown,
        };
        (product, quantity)
    }
}

fn manual_match<'a>(products: &'a [Product], locale: Locale, name: &str) -> Matched<'a> {
    let mut matches = products.iter().filter(|p| p.named(locale, name));
    match (matches.next(), matches.next()) {
        (None, _) => Matched::Absent,
        (Some(product), None) => Matched::Product(product),
        _ => Matched::Unknown,
    }
}

fn parse_quantity(text: &str, locale: Locale) -> Option<Quantity> {
    // The amount and unit can be separated by whitespace (500 g) or adjacent (500g).
    let (amount, unit) =
        text.split_at(text.find(|c: char| !c.is_ascii_digit() && !matches!(c, '.' | ','))?);
    let unit = match (locale, unit.trim()) {
        (_, "g") => Unit::Gram,
        (Locale::It, "pezzo" | "pezzi") | (Locale::En, "piece" | "pieces") => Unit::Piece,
        _ => return None,
    };
    if matches!(locale, Locale::En) && amount.contains(',') {
        return None;
    }
    Some(Quantity {
        milli: decimal_milli(amount)?,
        unit,
    })
}

fn ascii_digits(text: &str) -> bool {
    !text.is_empty() && text.bytes().all(|b| b.is_ascii_digit())
}

pub(super) fn decimal_milli(text: &str) -> Option<i64> {
    let (whole, fraction) = match text.split_once(['.', ',']) {
        Some((whole, fraction)) if ascii_digits(fraction) && fraction.len() <= 3 => {
            (whole, fraction)
        }
        Some(_) => return None,
        None => (text, ""),
    };
    if !ascii_digits(whole) {
        return None;
    }
    let whole = whole.parse::<i64>().ok()?.checked_mul(1000)?;
    let fraction = fraction.parse::<i64>().unwrap_or(0) * 10_i64.pow(3 - fraction.len() as u32);
    let milli = whole.checked_add(fraction)?;
    (1..=999_999_999).contains(&milli).then_some(milli)
}
