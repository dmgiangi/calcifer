-- Installed by an operator; no codes are seeded by the migration.
CREATE TABLE hibi_google_activation_codes (
    code_digest bytea PRIMARY KEY CHECK (octet_length(code_digest) = 32),
    issued_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz,
    CHECK (isfinite(issued_at) AND expires_at > issued_at
        AND expires_at <= issued_at + interval '15 minutes'),
    CHECK (consumed_at >= issued_at AND consumed_at < expires_at),
    -- Allow the next approval after expiry or consumption without deleting old digests.
    EXCLUDE USING gist (tstzrange(issued_at, expires_at, '[)') WITH &&)
        WHERE (consumed_at IS NULL)
);
