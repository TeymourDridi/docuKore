-- V13: Reuse V3 allergies and record chronic conditions separately from medical alerts.
DO $$
BEGIN
    IF NOT (
        (current_database() = 'docukore_test' AND current_user = 'docukore_test_runner')
        OR (current_database() = 'docukore' AND current_user = 'docukore_migrator')
    ) THEN
        RAISE EXCEPTION 'Invalid migration database and owner role';
    END IF;
    IF '${flyway:defaultSchema}' !~ '^[a-z][a-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'Invalid tenant schema identifier';
    END IF;
END;
$$;

ALTER TABLE "${flyway:defaultSchema}".patient_allergies ADD COLUMN updated_at TIMESTAMPTZ;
UPDATE "${flyway:defaultSchema}".patient_allergies SET updated_at = created_at;
ALTER TABLE "${flyway:defaultSchema}".patient_allergies
    ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP,
    ALTER COLUMN updated_at SET NOT NULL;

CREATE TABLE "${flyway:defaultSchema}".patient_conditions (
    id UUID PRIMARY KEY,
    patient_id UUID NOT NULL,
    condition_name VARCHAR(255) NOT NULL,
    note VARCHAR(500),
    is_active BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by UUID NOT NULL,
    CONSTRAINT patient_conditions_patient_fk FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT patient_conditions_name_not_blank CHECK (condition_name ~ '[^[:space:]]')
);

CREATE INDEX idx_patient_conditions_patient_id ON "${flyway:defaultSchema}".patient_conditions (patient_id);

-- Narrow broad default grants for new tables and make provenance columns read-only after creation.
REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".patient_allergies,
    "${flyway:defaultSchema}".patient_conditions FROM PUBLIC, docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".patient_allergies,
    "${flyway:defaultSchema}".patient_conditions TO docukore_app;
GRANT UPDATE (allergen_type, allergen_name, reaction_severity, reaction_description, onset_date,
    is_active, notes, updated_at) ON TABLE "${flyway:defaultSchema}".patient_allergies TO docukore_app;
GRANT UPDATE (condition_name, note, is_active, updated_at)
    ON TABLE "${flyway:defaultSchema}".patient_conditions TO docukore_app;
