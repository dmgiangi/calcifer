CREATE TABLE spaces (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120),
    name_key text COLLATE "C" NOT NULL CHECK (name_key <> ''),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE space_memberships (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    space_id uuid NOT NULL REFERENCES spaces(id),
    account_id uuid NOT NULL REFERENCES accounts(id),
    role text NOT NULL DEFAULT 'member' CHECK (role = 'member'),
    joined_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    left_at timestamptz CHECK (left_at >= joined_at)
);

CREATE UNIQUE INDEX space_memberships_active_pair
    ON space_memberships (space_id, account_id) WHERE left_at IS NULL;
CREATE INDEX space_memberships_active_by_account
    ON space_memberships (account_id, space_id) WHERE left_at IS NULL;

CREATE TABLE space_invitations (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    space_id uuid NOT NULL REFERENCES spaces(id),
    created_by uuid NOT NULL REFERENCES accounts(id),
    code_digest bytea NOT NULL UNIQUE CHECK (octet_length(code_digest) = 32),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > issued_at),
    accepted_at timestamptz CHECK (accepted_at >= issued_at AND accepted_at < expires_at),
    accepted_by uuid REFERENCES accounts(id),
    revoked_at timestamptz CHECK (revoked_at >= issued_at),
    CHECK ((accepted_at IS NULL) = (accepted_by IS NULL)),
    CHECK (accepted_at IS NULL OR revoked_at IS NULL)
);

CREATE INDEX space_invitations_pending_by_space
    ON space_invitations (space_id, expires_at)
    WHERE accepted_at IS NULL AND revoked_at IS NULL;
