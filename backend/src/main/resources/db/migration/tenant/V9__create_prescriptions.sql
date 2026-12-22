-- Prescription serial allocation, reusable design and bounded print-job receipts.

CREATE SEQUENCE "${flyway:defaultSchema}".prescription_serial_seq
    AS BIGINT START WITH 100000 MINVALUE 100000 NO CYCLE;

CREATE TABLE "${flyway:defaultSchema}".prescription_designs (
    doctor_account_id UUID CONSTRAINT prescription_designs_pkey PRIMARY KEY,
    layout JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT prescription_designs_layout_object_check CHECK (jsonb_typeof(layout) = 'object'),
    CONSTRAINT prescription_designs_updated_at_check CHECK (isfinite(updated_at))
);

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
