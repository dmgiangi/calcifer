CREATE TABLE accounts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid()
);

CREATE TABLE login_identities (
    issuer text COLLATE "C" NOT NULL CHECK (issuer <> ''),
    subject text COLLATE "C" NOT NULL CHECK (subject <> ''),
    account_id uuid NOT NULL REFERENCES accounts(id),
    PRIMARY KEY (issuer, subject)
);
