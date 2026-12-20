BEGIN;
CREATE SCHEMA hibi_deletion_journal;

CREATE TABLE hibi_deletion_journal.state (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    journal_id uuid NOT NULL DEFAULT gen_random_uuid(),
    head bigint NOT NULL DEFAULT 0,
    trimmed_through bigint NOT NULL DEFAULT 0 CHECK (trimmed_through BETWEEN 0 AND head)
);

CREATE TABLE hibi_deletion_journal.intents (
    ordinal bigint PRIMARY KEY CHECK (ordinal > 0),
    operation uuid NOT NULL UNIQUE,
    account_id uuid,
    admission_ids uuid[] NOT NULL CHECK (array_position(admission_ids, NULL) IS NULL),
    space_ids uuid[] NOT NULL CHECK (array_position(space_ids, NULL) IS NULL),
    completed boolean NOT NULL DEFAULT false,
    CHECK (account_id IS NOT NULL OR (cardinality(admission_ids) = 0 AND cardinality(space_ids) = 1))
);

INSERT INTO hibi_deletion_journal.state DEFAULT VALUES;
REVOKE ALL ON SCHEMA hibi_deletion_journal FROM PUBLIC;
COMMIT;
