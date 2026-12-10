CREATE TABLE shopping_catalog_publications (
    revision bigint PRIMARY KEY CHECK (revision BETWEEN 1 AND 9007199254740991),
    schema_version bigint NOT NULL CHECK (schema_version > 0),
    published_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    manifest bytea NOT NULL,
    manifest_digest text NOT NULL CHECK (manifest_digest ~ '^[0-9a-f]{64}$'),
    -- A self-contained comparison index; NULL means historical data is unavailable.
    lookup jsonb CHECK (lookup IS NULL OR jsonb_typeof(lookup) = 'array')
);

CREATE INDEX shopping_catalog_by_format
    ON shopping_catalog_publications (schema_version, revision DESC);

CREATE TABLE shopping_catalog_files (
    revision bigint NOT NULL REFERENCES shopping_catalog_publications(revision),
    path text NOT NULL,
    sha256 text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    media_type text NOT NULL CHECK (media_type IN ('application/json', 'image/svg+xml')),
    PRIMARY KEY (revision, path)
);

CREATE INDEX shopping_catalog_by_digest ON shopping_catalog_files (sha256);
