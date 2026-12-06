-- V17: Add reusable, account-owned designs without creating or changing any clinical record.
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

CREATE TABLE "${flyway:defaultSchema}".prescription_designs (
    doctor_account_id UUID CONSTRAINT prescription_designs_pkey PRIMARY KEY,
    layout JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT prescription_designs_layout_object_check CHECK (jsonb_typeof(layout) = 'object'),
    CONSTRAINT prescription_designs_updated_at_check CHECK (isfinite(updated_at))
);

-- Revoke broad V8 defaults; the application cannot reassign or delete a doctor's design.
REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".prescription_designs FROM PUBLIC, docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".prescription_designs TO docukore_app;
GRANT UPDATE (layout, updated_at) ON TABLE "${flyway:defaultSchema}".prescription_designs TO docukore_app;
