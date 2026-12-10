CREATE TYPE shopping_catalog_outcome AS ENUM ('unknown', 'not_applicable', 'present', 'absent');
CREATE TYPE shopping_product_source AS ENUM ('manual', 'catalog');
CREATE TYPE shopping_quantity_source AS ENUM ('manual', 'preset', 'none');
CREATE TYPE shopping_quantity_unit AS ENUM ('piece', 'gram');

ALTER TABLE shopping_items
    ADD COLUMN created_by uuid,
    ADD COLUMN catalog_reported_revision bigint CHECK (catalog_reported_revision BETWEEN 1 AND 9007199254740991),
    ADD COLUMN catalog_server_revision bigint CHECK (catalog_server_revision BETWEEN 1 AND 9007199254740991),
    ADD COLUMN catalog_locale text CHECK (catalog_locale IN ('it', 'en')),
    ADD COLUMN catalog_product_source shopping_product_source,
    ADD COLUMN catalog_quantity_source shopping_quantity_source,
    ADD COLUMN catalog_reported_product_id text,
    ADD COLUMN catalog_resolved_product_id text,
    ADD COLUMN catalog_quantity_milli bigint CHECK (catalog_quantity_milli BETWEEN 1 AND 999999999),
    ADD COLUMN catalog_quantity_unit shopping_quantity_unit,
    ADD COLUMN catalog_draft_product shopping_catalog_outcome NOT NULL DEFAULT 'unknown',
    ADD COLUMN catalog_draft_quantity shopping_catalog_outcome NOT NULL DEFAULT 'unknown',
    ADD COLUMN catalog_server_product shopping_catalog_outcome NOT NULL DEFAULT 'unknown',
    ADD COLUMN catalog_server_quantity shopping_catalog_outcome NOT NULL DEFAULT 'unknown',
    ADD CHECK ((catalog_quantity_milli IS NULL) = (catalog_quantity_unit IS NULL));

-- LIKE copies NOT NULL and CHECK constraints, not foreign keys or indexes.
-- Retain original IDs, even after the cart, space or accounts cease to exist.
CREATE TABLE shopping_item_archive (
    LIKE shopping_items INCLUDING CONSTRAINTS,
    space_id uuid NOT NULL,
    removed_by uuid NOT NULL,
    removal_cause text NOT NULL CHECK (removal_cause IN ('item_deleted', 'cart_deleted')),
    removed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (id)
);
