-- V20: Journal each physical upload attempt before any scratch or provider operation.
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

CREATE TABLE "${flyway:defaultSchema}".patient_document_upload_attempts (
    id UUID CONSTRAINT patient_document_upload_attempts_pkey PRIMARY KEY,
    document_id UUID NOT NULL,
    owner_id UUID NOT NULL,
    instance_id UUID NOT NULL,
    storage_provider TEXT NOT NULL,
    storage_key TEXT NOT NULL,
    writer_state TEXT NOT NULL,
    provider_phase TEXT NOT NULL,
    multipart_upload_id TEXT,
    cancelled BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT patient_document_upload_attempts_document_fk FOREIGN KEY (document_id)
        REFERENCES "${flyway:defaultSchema}".patient_documents (id) ON DELETE RESTRICT,
    CONSTRAINT patient_document_upload_attempts_storage_key UNIQUE (storage_provider, storage_key),
    CONSTRAINT patient_document_upload_attempts_writer_state_check CHECK
        (writer_state IN ('RESERVED', 'ACTIVE', 'SETTLED', 'UNCERTAIN')),
    CONSTRAINT patient_document_upload_attempts_provider_phase_check CHECK
        (provider_phase IN ('IDLE', 'CREATING', 'TRANSFERRING', 'COMPLETING', 'COMPLETED')),
    CONSTRAINT patient_document_upload_attempts_provider_check CHECK (storage_provider IN ('FILESYSTEM', 'S3')),
    CONSTRAINT patient_document_upload_attempts_key_check CHECK (storage_key ~ '[^[:space:]]')
);
CREATE INDEX patient_document_upload_attempts_document_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (document_id);
CREATE INDEX patient_document_upload_attempts_pending_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (writer_state, updated_at)
    WHERE writer_state <> 'SETTLED';

REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".patient_document_upload_attempts FROM PUBLIC, docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;
GRANT UPDATE (writer_state, provider_phase, multipart_upload_id, cancelled, updated_at)
    ON TABLE "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;

-- Retain V19's accepted-intent fence and keep metadata until every physical attempt is cleaned.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_remove(document_id UUID, operation_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $remove$
BEGIN
    DELETE FROM "${flyway:defaultSchema}".patient_documents d
    USING "${flyway:defaultSchema}".patient_document_deletions x
    WHERE d.id = document_id AND x.id = operation_id AND x.state = 'CLEANING'
        AND d.storage_state = 'DELETING' AND x.patient_id = d.patient_id
        AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id)
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_upload_attempts a
            WHERE a.document_id = d.id);
    RETURN FOUND;
END;
$remove$;

CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_discard_candidate(document_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $discard$
BEGIN
    DELETE FROM "${flyway:defaultSchema}".patient_documents d WHERE d.id = document_id
        AND d.storage_state IN ('UPLOADING', 'FAILED')
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_upload_attempts a
            WHERE a.document_id = d.id);
    RETURN FOUND;
END;
$discard$;

-- Application cleanup must precede this operation. Keep the published original's journal until erasure.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_remove_attempt(attempt_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $attempt$
BEGIN
    DELETE FROM "${flyway:defaultSchema}".patient_document_upload_attempts a
    USING "${flyway:defaultSchema}".patient_documents d
    WHERE a.id = attempt_id AND a.document_id = d.id AND a.writer_state = 'SETTLED'
        AND (d.storage_state IN ('UPLOADING', 'FAILED') OR a.storage_key <> d.storage_key
            OR (d.storage_state = 'DELETING'
                AND EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
                    WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED'
                        AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id))));
    RETURN FOUND;
END;
$attempt$;

REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID),
    "${flyway:defaultSchema}".patient_document_remove_attempt(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID),
    "${flyway:defaultSchema}".patient_document_remove_attempt(UUID) TO docukore_app;
