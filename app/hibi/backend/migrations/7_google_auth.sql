CREATE TABLE hibi_google_admissions (
    subject text COLLATE "C" PRIMARY KEY CHECK (octet_length(subject) BETWEEN 1 AND 255),
    -- NULL explicitly permits new account provisioning. A migration must name the
    -- existing account, and sign-in must wait until the separate link succeeds.
    existing_account_id uuid REFERENCES accounts(id),
    time_read boolean NOT NULL DEFAULT false
);

CREATE TABLE hibi_google_challenges (
    nonce_hash bytea PRIMARY KEY CHECK (octet_length(nonce_hash) = 32),
    expires_at timestamptz NOT NULL,
    link_account_id uuid REFERENCES accounts(id)
);

CREATE INDEX hibi_google_challenges_expiry ON hibi_google_challenges (expires_at);
