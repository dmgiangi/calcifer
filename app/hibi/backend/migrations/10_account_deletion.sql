ALTER TABLE accounts ADD COLUMN retired_at timestamptz CHECK (isfinite(retired_at));

CREATE TABLE hibi_deletion_web_logins (
    state_digest bytea PRIMARY KEY CHECK (octet_length(state_digest) = 32),
    browser_digest bytea NOT NULL CHECK (octet_length(browser_digest) = 32),
    pkce_verifier text NOT NULL CHECK (char_length(pkce_verifier) BETWEEN 43 AND 128),
    nonce_digest bytea NOT NULL CHECK (octet_length(nonce_digest) = 32),
    expires_at timestamptz NOT NULL
);

CREATE INDEX hibi_deletion_web_logins_expiry ON hibi_deletion_web_logins (expires_at);

CREATE TABLE hibi_deletion_web_grants (
    grant_digest bytea PRIMARY KEY CHECK (octet_length(grant_digest) = 32),
    account_id uuid NOT NULL REFERENCES accounts(id),
    expires_at timestamptz NOT NULL
);

CREATE INDEX hibi_deletion_web_grants_account ON hibi_deletion_web_grants (account_id);
CREATE INDEX hibi_deletion_web_grants_expiry ON hibi_deletion_web_grants (expires_at);
