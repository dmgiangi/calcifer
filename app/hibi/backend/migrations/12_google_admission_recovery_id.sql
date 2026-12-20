ALTER TABLE hibi_google_admissions
    ADD COLUMN recovery_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE;
