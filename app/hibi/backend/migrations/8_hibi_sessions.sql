CREATE TABLE hibi_sessions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id uuid NOT NULL REFERENCES accounts(id),
    subject text COLLATE "C" NOT NULL,
    time_read boolean NOT NULL,
    access_digest bytea NOT NULL UNIQUE CHECK (octet_length(access_digest) = 32),
    access_expires_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    CHECK (access_expires_at <= expires_at)
);

CREATE INDEX hibi_sessions_expiry ON hibi_sessions (expires_at);

-- Keep the lookup stable across rotations: even a consumed refresh can revoke
-- its own session. Deleting the session also deletes all its refresh digests.
CREATE TABLE hibi_session_refreshes (
    refresh_digest bytea PRIMARY KEY CHECK (octet_length(refresh_digest) = 32),
    session_id uuid NOT NULL REFERENCES hibi_sessions(id) ON DELETE CASCADE,
    consumed boolean NOT NULL DEFAULT false
);

CREATE INDEX hibi_session_refreshes_session ON hibi_session_refreshes (session_id);
CREATE UNIQUE INDEX hibi_session_refreshes_current
    ON hibi_session_refreshes (session_id) WHERE NOT consumed;
