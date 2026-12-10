-- V19: Immutable patient originals, durable upload receipts and parent-erasure intents.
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
    ADD CONSTRAINT consultations_id_patient_key UNIQUE (id, patient_id);

CREATE TABLE "${flyway:defaultSchema}".patient_documents (
    id UUID CONSTRAINT patient_documents_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    consultation_id UUID,
    upload_request_id UUID NOT NULL,
    original_filename VARCHAR(255) NOT NULL,
    declared_media_type VARCHAR(100) NOT NULL,
    media_type VARCHAR(100),
    declared_size_bytes BIGINT,
    file_size_bytes BIGINT,
    sha256 CHAR(64),
    uploaded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    uploaded_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by UUID,
    category VARCHAR(32) NOT NULL DEFAULT 'OTHER',
    storage_provider VARCHAR(32) NOT NULL,
    storage_key VARCHAR(200) NOT NULL,
    storage_version TEXT,
    multipart_upload_id TEXT,
    storage_state VARCHAR(32) NOT NULL,
    failure_category VARCHAR(32),
    retry_at TIMESTAMPTZ,
    deactivated_at TIMESTAMPTZ,
    deactivated_by UUID,
    CONSTRAINT patient_documents_patient_fk FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT patient_documents_consultation_patient_fk FOREIGN KEY (consultation_id, patient_id)
        REFERENCES "${flyway:defaultSchema}".consultations (id, patient_id) ON DELETE RESTRICT,
    CONSTRAINT patient_documents_request_key UNIQUE (upload_request_id),
    CONSTRAINT patient_documents_storage_key UNIQUE (storage_provider, storage_key),
    CONSTRAINT patient_documents_category_check CHECK
        (category IN ('PRIOR_RECORD', 'LAB_RESULT', 'IMAGING', 'REPORT', 'OTHER')),
    CONSTRAINT patient_documents_state_check CHECK
        (storage_state IN ('UPLOADING', 'AVAILABLE', 'FAILED', 'DELETING')),
    CONSTRAINT patient_documents_provider_check CHECK (storage_provider IN ('FILESYSTEM', 'S3')),
    CONSTRAINT patient_documents_media_check CHECK
        (media_type IS NULL OR media_type IN ('application/pdf', 'image/jpeg', 'image/png')),
    CONSTRAINT patient_documents_declared_size_check CHECK (declared_size_bytes IS NULL OR declared_size_bytes > 0),
    CONSTRAINT patient_documents_size_check CHECK (file_size_bytes IS NULL OR file_size_bytes > 0),
    CONSTRAINT patient_documents_digest_check CHECK (sha256 IS NULL OR sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT patient_documents_available_check CHECK
        (storage_state <> 'AVAILABLE' OR (media_type IS NOT NULL AND file_size_bytes IS NOT NULL AND sha256 IS NOT NULL)),
    CONSTRAINT patient_documents_deactivated_check CHECK ((deactivated_at IS NULL) = (deactivated_by IS NULL))
);
CREATE INDEX patient_documents_patient_page_idx ON "${flyway:defaultSchema}".patient_documents
    (patient_id, uploaded_at DESC, id DESC);
CREATE INDEX patient_documents_consultation_page_idx ON "${flyway:defaultSchema}".patient_documents
    (consultation_id, uploaded_at DESC, id DESC) WHERE consultation_id IS NOT NULL;
CREATE INDEX patient_documents_recovery_idx ON "${flyway:defaultSchema}".patient_documents
    (storage_state, retry_at) WHERE storage_state <> 'AVAILABLE';

CREATE TABLE "${flyway:defaultSchema}".patient_document_deletions (
    id UUID CONSTRAINT patient_document_deletions_pkey PRIMARY KEY,
    target_kind VARCHAR(20) NOT NULL,
    patient_id UUID NOT NULL,
    consultation_id UUID,
    accepted_by UUID NOT NULL,
    accepted_role VARCHAR(32) NOT NULL DEFAULT 'OWNER',
    accepted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    impact_fingerprint BYTEA NOT NULL,
    state VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    retry_at TIMESTAMPTZ,
    claim_id UUID,
    claimed_until TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    failure_category VARCHAR(32),
    CONSTRAINT patient_document_deletions_target_check CHECK
        ((target_kind = 'PATIENT' AND consultation_id IS NULL)
            OR (target_kind = 'CONSULTATION' AND consultation_id IS NOT NULL)),
    CONSTRAINT patient_document_deletions_state_check CHECK
        (state IN ('PENDING', 'CLEANING', 'FAILED', 'COMPLETED')),
    CONSTRAINT patient_document_deletions_completion_check CHECK ((state = 'COMPLETED') = (completed_at IS NOT NULL))
);
CREATE UNIQUE INDEX patient_document_deletions_patient_pending_key
    ON "${flyway:defaultSchema}".patient_document_deletions (patient_id)
    WHERE target_kind = 'PATIENT' AND state <> 'COMPLETED';
CREATE UNIQUE INDEX patient_document_deletions_consultation_pending_key
    ON "${flyway:defaultSchema}".patient_document_deletions (consultation_id)
    WHERE target_kind = 'CONSULTATION' AND state <> 'COMPLETED';
CREATE INDEX patient_document_deletions_retry_idx
    ON "${flyway:defaultSchema}".patient_document_deletions (state, retry_at) WHERE state <> 'COMPLETED';

REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".patient_documents,
    "${flyway:defaultSchema}".patient_document_deletions FROM PUBLIC, docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".patient_documents,
    "${flyway:defaultSchema}".patient_document_deletions TO docukore_app;
GRANT UPDATE (category, deactivated_at, deactivated_by, updated_at, updated_by)
    ON TABLE "${flyway:defaultSchema}".patient_documents TO docukore_app;
GRANT UPDATE (state, retry_at, claim_id, claimed_until, completed_at, failure_category)
    ON TABLE "${flyway:defaultSchema}".patient_document_deletions TO docukore_app;

-- Retain V14's protected clinical snapshot and compose it with every document receipt/state.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_deletion_impact(cabinet_id UUID, patient_id UUID)
RETURNS TABLE (consultations BIGINT, allergies BIGINT, conditions BIGINT, medical_alerts BIGINT,
    documents BIGINT, document_bytes BIGINT, incomplete_uploads BIGINT, fingerprint BYTEA)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
SET TimeZone = 'UTC' SET DateStyle = 'ISO, YMD' AS $impact$
    SELECT i.consultations, i.allergies, i.conditions, i.medical_alerts,
        d.documents, d.document_bytes, d.incomplete_uploads,
        pg_catalog.sha256(i.fingerprint || d.document_fingerprint)
    FROM "${flyway:defaultSchema}".patient_deletion_impact($1, $2) i
    CROSS JOIN LATERAL (
        SELECT count(*) FILTER (WHERE x.file_size_bytes IS NOT NULL) AS documents,
            COALESCE(sum(x.file_size_bytes), 0)::BIGINT AS document_bytes,
            count(*) FILTER (WHERE x.storage_state IN ('UPLOADING', 'FAILED')) AS incomplete_uploads,
            COALESCE(pg_catalog.sha256(pg_catalog.string_agg(
                pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.to_jsonb(x)::TEXT, 'UTF8')),
                ''::BYTEA ORDER BY x.id)), ''::BYTEA) AS document_fingerprint
        FROM "${flyway:defaultSchema}".patient_documents x WHERE x.patient_id = $2
    ) d;
$impact$;
REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_deletion_impact(UUID, UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".patient_document_deletion_impact(UUID, UUID) TO docukore_app;

-- Runtime may update a candidate receipt but cannot replace an AVAILABLE original.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_candidate(
    document_id UUID, next_state TEXT, verified_type TEXT, actual_size BIGINT, digest TEXT,
    version_receipt TEXT, multipart_receipt TEXT, error_category TEXT)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $candidate$
BEGIN
    IF next_state NOT IN ('UPLOADING', 'AVAILABLE', 'FAILED') THEN
        RAISE EXCEPTION 'Invalid candidate state';
    END IF;
    UPDATE "${flyway:defaultSchema}".patient_documents d
    SET storage_state = next_state, media_type = verified_type, file_size_bytes = actual_size,
        sha256 = digest, storage_version = version_receipt, multipart_upload_id = multipart_receipt,
        failure_category = error_category, updated_at = now()
    WHERE d.id = document_id AND d.storage_state IN ('UPLOADING', 'FAILED')
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED'
                AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id));
    RETURN FOUND;
END;
$candidate$;

-- Accepting the intent fences publication. Parent locking/authorization precedes this fixed operation.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_mark_deleting(operation_id UUID)
RETURNS VOID LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $mark$
    UPDATE "${flyway:defaultSchema}".patient_documents d SET storage_state = 'DELETING', updated_at = now()
    FROM "${flyway:defaultSchema}".patient_document_deletions x
    WHERE x.id = $1 AND x.state <> 'COMPLETED' AND x.patient_id = d.patient_id
        AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id);
$mark$;

-- Only a claimed accepted intent permits removal of its DELETING rows. No general DELETE grant.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_remove(document_id UUID, operation_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $remove$
BEGIN
    DELETE FROM "${flyway:defaultSchema}".patient_documents d
    USING "${flyway:defaultSchema}".patient_document_deletions x
    WHERE d.id = document_id AND x.id = operation_id AND x.state = 'CLEANING'
        AND d.storage_state = 'DELETING' AND x.patient_id = d.patient_id
        AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id);
    RETURN FOUND;
END;
$remove$;

CREATE FUNCTION "${flyway:defaultSchema}".patient_document_discard_candidate(document_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $discard$
BEGIN
    DELETE FROM "${flyway:defaultSchema}".patient_documents WHERE id = document_id
        AND storage_state IN ('UPLOADING', 'FAILED');
    RETURN FOUND;
END;
$discard$;

REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_candidate(UUID, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, TEXT),
    "${flyway:defaultSchema}".patient_document_mark_deleting(UUID),
    "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION
    "${flyway:defaultSchema}".patient_document_candidate(UUID, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, TEXT),
    "${flyway:defaultSchema}".patient_document_mark_deleting(UUID),
    "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID) TO docukore_app;
