-- Patient document metadata, deletion intents and durable upload-attempt journals.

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
        (storage_state <> 'AVAILABLE'
            OR (media_type IS NOT NULL AND file_size_bytes IS NOT NULL AND sha256 IS NOT NULL)),
    CONSTRAINT patient_documents_deactivated_check CHECK ((deactivated_at IS NULL) = (deactivated_by IS NULL))
);

CREATE INDEX patient_documents_patient_page_idx
    ON "${flyway:defaultSchema}".patient_documents (patient_id, uploaded_at DESC, id DESC);
CREATE INDEX patient_documents_consultation_page_idx
    ON "${flyway:defaultSchema}".patient_documents (consultation_id, uploaded_at DESC, id DESC)
    WHERE consultation_id IS NOT NULL;
CREATE INDEX patient_documents_recovery_idx
    ON "${flyway:defaultSchema}".patient_documents (storage_state, retry_at)
    WHERE storage_state <> 'AVAILABLE';

CREATE TABLE "${flyway:defaultSchema}".patient_document_deletions (
    id UUID CONSTRAINT patient_document_deletions_pkey PRIMARY KEY,
    target_kind VARCHAR(20) NOT NULL,
    patient_id UUID NOT NULL,
    consultation_id UUID,
    document_id UUID,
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
    CONSTRAINT patient_document_deletions_target_check CHECK (
        (target_kind = 'PATIENT' AND consultation_id IS NULL AND document_id IS NULL)
        OR (target_kind = 'CONSULTATION' AND consultation_id IS NOT NULL AND document_id IS NULL)
        OR (target_kind = 'DOCUMENT' AND consultation_id IS NULL AND document_id IS NOT NULL)
    ),
    CONSTRAINT patient_document_deletions_state_check CHECK
        (state IN ('PENDING', 'CLEANING', 'FAILED', 'COMPLETED')),
    CONSTRAINT patient_document_deletions_completion_check CHECK
        ((state = 'COMPLETED') = (completed_at IS NOT NULL))
);

CREATE UNIQUE INDEX patient_document_deletions_patient_pending_key
    ON "${flyway:defaultSchema}".patient_document_deletions (patient_id)
    WHERE target_kind = 'PATIENT' AND state <> 'COMPLETED';
CREATE UNIQUE INDEX patient_document_deletions_consultation_pending_key
    ON "${flyway:defaultSchema}".patient_document_deletions (consultation_id)
    WHERE target_kind = 'CONSULTATION' AND state <> 'COMPLETED';
CREATE UNIQUE INDEX patient_document_deletions_document_pending_key
    ON "${flyway:defaultSchema}".patient_document_deletions (document_id)
    WHERE target_kind = 'DOCUMENT' AND state <> 'COMPLETED';
CREATE INDEX patient_document_deletions_retry_idx
    ON "${flyway:defaultSchema}".patient_document_deletions (state, retry_at)
    WHERE state <> 'COMPLETED';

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
    reserved_by UUID,
    writer_instance_id UUID,
    part_number INTEGER,
    single_dispatch BOOLEAN NOT NULL DEFAULT false,
    scratch_clean BOOLEAN NOT NULL DEFAULT false,
    erased BOOLEAN NOT NULL DEFAULT false,
    reserve_until TIMESTAMPTZ NOT NULL DEFAULT (now() + interval '15 minutes'),
    recover_after TIMESTAMPTZ NOT NULL DEFAULT (now() + interval '15 minutes'),
    settlement_recovery TEXT NOT NULL DEFAULT 'UNTRIED',
    CONSTRAINT patient_document_upload_attempts_document_fk FOREIGN KEY (document_id)
        REFERENCES "${flyway:defaultSchema}".patient_documents (id) ON DELETE RESTRICT,
    CONSTRAINT patient_document_upload_attempts_storage_key UNIQUE (storage_provider, storage_key),
    CONSTRAINT patient_document_upload_attempts_writer_state_check CHECK
        (writer_state IN ('RESERVED', 'ACTIVE', 'SETTLED', 'UNCERTAIN')),
    CONSTRAINT patient_document_upload_attempts_provider_phase_check CHECK
        (provider_phase IN ('IDLE', 'CREATING', 'TRANSFERRING', 'COMPLETING', 'COMPLETED') OR
         (storage_provider = 'S3' AND single_dispatch AND provider_phase IN
            ('CREATE_NOT_SENT', 'PART_NOT_SENT', 'COMPLETE_NOT_SENT'))),
    CONSTRAINT patient_document_upload_attempts_provider_check CHECK (storage_provider IN ('FILESYSTEM', 'S3')),
    CONSTRAINT patient_document_upload_attempts_key_check CHECK (storage_key ~ '[^[:space:]]'),
    CONSTRAINT patient_document_attempt_part_check CHECK (part_number BETWEEN 1 AND 10000),
    CONSTRAINT patient_document_attempt_dispatch_check CHECK (NOT single_dispatch OR reserved_by IS NOT NULL),
    CONSTRAINT patient_document_attempt_erased_check CHECK
        (NOT erased OR (single_dispatch AND cancelled AND writer_state = 'SETTLED'
            AND scratch_clean AND provider_phase = 'IDLE' AND part_number IS NULL)),
    CONSTRAINT patient_document_settlement_recovery_check CHECK
        (settlement_recovery = 'UNTRIED' OR (storage_provider = 'S3' AND single_dispatch AND NOT erased
            AND provider_phase IN ('CREATING', 'TRANSFERRING', 'COMPLETING')
            AND (settlement_recovery IN ('RETRY_1M', 'RETRY_15M', 'RETRY_OVERNIGHT')
                 OR (settlement_recovery = 'NEEDS_MANUAL_REVIEW' AND cancelled))))
);

CREATE INDEX patient_document_upload_attempts_document_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (document_id);
CREATE INDEX patient_document_upload_attempts_pending_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (writer_state, updated_at)
    WHERE writer_state <> 'SETTLED';
CREATE INDEX patient_document_attempts_due_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (owner_id, storage_provider, recover_after, id)
    WHERE NOT erased AND single_dispatch AND reserved_by IS NOT NULL
        AND settlement_recovery <> 'NEEDS_MANUAL_REVIEW'
        AND (writer_state <> 'SETTLED' OR NOT scratch_clean OR cancelled);
