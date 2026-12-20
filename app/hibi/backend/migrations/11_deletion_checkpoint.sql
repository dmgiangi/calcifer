CREATE TABLE hibi_deletion_checkpoint (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    journal_id uuid NOT NULL,
    applied bigint NOT NULL CHECK (applied >= 0)
);
