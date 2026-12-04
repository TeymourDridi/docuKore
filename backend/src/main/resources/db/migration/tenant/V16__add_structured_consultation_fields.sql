-- V16: Add optional clinical data without changing any existing consultation.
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

ALTER TABLE "${flyway:defaultSchema}".consultations
    ADD COLUMN motif TEXT,
    ADD COLUMN symptoms TEXT,
    ADD COLUMN medical_observations TEXT,
    ADD COLUMN clinical_examination TEXT,
    ADD COLUMN blood_pressure VARCHAR(32),
    ADD COLUMN heart_rate INTEGER,
    ADD COLUMN temperature_c NUMERIC(4,1),
    ADD COLUMN weight_kg NUMERIC(6,2),
    ADD COLUMN diagnosis TEXT,
    ADD COLUMN treatment TEXT,
    ADD COLUMN recommendations TEXT,
    ADD COLUMN follow_up TEXT,
    ADD CONSTRAINT consultations_heart_rate_check CHECK (heart_rate > 0),
    ADD CONSTRAINT consultations_temperature_c_check CHECK (temperature_c BETWEEN -999.9 AND 999.9),
    ADD CONSTRAINT consultations_weight_kg_check CHECK (weight_kg BETWEEN 0.01 AND 9999.99);

GRANT UPDATE (motif, symptoms, medical_observations, clinical_examination, blood_pressure, heart_rate,
    temperature_c, weight_kg, diagnosis, treatment, recommendations, follow_up)
    ON TABLE "${flyway:defaultSchema}".consultations TO docukore_app;
