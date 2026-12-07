-- V18: Durable non-recycling serial state and temporary owner-scoped print allocations only.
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

CREATE SEQUENCE "${flyway:defaultSchema}".prescription_serial_seq
    AS BIGINT START WITH 100000 MINVALUE 100000 NO CYCLE;

CREATE TABLE "${flyway:defaultSchema}".prescription_print_jobs (
    doctor_account_id UUID NOT NULL,
    job_id UUID NOT NULL,
    serial_count INTEGER NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT prescription_print_jobs_pkey PRIMARY KEY (doctor_account_id, job_id),
    CONSTRAINT prescription_print_jobs_count_check CHECK (serial_count BETWEEN 1 AND 50),
    CONSTRAINT prescription_print_jobs_expiry_check CHECK (isfinite(expires_at))
);
CREATE INDEX prescription_print_jobs_expiry_idx
    ON "${flyway:defaultSchema}".prescription_print_jobs (expires_at);

CREATE TABLE "${flyway:defaultSchema}".prescription_print_job_serials (
    doctor_account_id UUID NOT NULL,
    job_id UUID NOT NULL,
    ordinal INTEGER NOT NULL,
    number BIGINT NOT NULL,
    CONSTRAINT prescription_print_job_serials_pkey PRIMARY KEY (doctor_account_id, job_id, ordinal),
    CONSTRAINT prescription_print_job_serials_job_fkey FOREIGN KEY (doctor_account_id, job_id)
        REFERENCES "${flyway:defaultSchema}".prescription_print_jobs (doctor_account_id, job_id) ON DELETE CASCADE,
    CONSTRAINT prescription_print_job_serials_number_key UNIQUE (number),
    CONSTRAINT prescription_print_job_serials_ordinal_check CHECK (ordinal BETWEEN 0 AND 49),
    CONSTRAINT prescription_print_job_serials_number_check CHECK (number >= 100000)
);

-- Remove broad defaults; runtime cannot mutate allocations or rewind the sequence.
REVOKE ALL PRIVILEGES ON SEQUENCE "${flyway:defaultSchema}".prescription_serial_seq FROM PUBLIC, docukore_app;
GRANT USAGE ON SEQUENCE "${flyway:defaultSchema}".prescription_serial_seq TO docukore_app;
REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".prescription_print_jobs,
    "${flyway:defaultSchema}".prescription_print_job_serials FROM PUBLIC, docukore_app;
GRANT SELECT, INSERT, DELETE ON TABLE "${flyway:defaultSchema}".prescription_print_jobs,
    "${flyway:defaultSchema}".prescription_print_job_serials TO docukore_app;
