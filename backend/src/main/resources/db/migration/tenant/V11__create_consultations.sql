-- V11: Store patient consultation history in the tenant schema only.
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

CREATE TABLE "${flyway:defaultSchema}".consultations (
    id UUID PRIMARY KEY,
    patient_id UUID NOT NULL,
    consultation_date TIMESTAMPTZ NOT NULL,
    note TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT consultations_patient_fk FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT
);

CREATE INDEX idx_consultations_patient_history
    ON "${flyway:defaultSchema}".consultations (patient_id, consultation_date DESC, id DESC);

-- Override V8's broader default DML privileges; this version supports creation and reads only.
REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".consultations FROM PUBLIC, docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".consultations TO docukore_app;
