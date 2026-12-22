-- Legacy import tracking: batches, staging rows, snapshots, matches, events and errors.

CREATE TABLE "${flyway:defaultSchema}".import_batches (
    id UUID CONSTRAINT import_batches_pkey PRIMARY KEY,
    cabinet_id UUID NOT NULL,
    source_system_id UUID NOT NULL,
    batch_label VARCHAR(255) NOT NULL,
    import_type VARCHAR(50) NOT NULL,
    status VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    started_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    initiated_by UUID NOT NULL,
    total_records INTEGER DEFAULT 0,
    processed_records INTEGER DEFAULT 0,
    successful_records INTEGER DEFAULT 0,
    failed_records INTEGER DEFAULT 0,
    skipped_records INTEGER DEFAULT 0,
    metadata JSONB,
    CONSTRAINT valid_import_type CHECK (
        import_type IN ('PATIENT_IDENTITY', 'MEDICAL_RECORDS', 'APPOINTMENTS',
                        'PRESCRIPTIONS', 'DOCUMENTS', 'FULL_MIGRATION')
    ),
    CONSTRAINT valid_status CHECK (
        status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED')
    )
);

CREATE INDEX idx_import_batches_cabinet
    ON "${flyway:defaultSchema}".import_batches (cabinet_id, started_at DESC);
CREATE INDEX idx_import_batches_status
    ON "${flyway:defaultSchema}".import_batches (cabinet_id, status);
CREATE INDEX idx_import_batches_source
    ON "${flyway:defaultSchema}".import_batches (source_system_id, started_at DESC);

CREATE TABLE "${flyway:defaultSchema}".import_staging_records (
    id UUID CONSTRAINT import_staging_records_pkey PRIMARY KEY,
    batch_id UUID NOT NULL,
    source_record_id VARCHAR(255) NOT NULL,
    record_type VARCHAR(50) NOT NULL,
    raw_data JSONB NOT NULL,
    normalized_data JSONB,
    processing_status VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    matched_entity_type VARCHAR(50),
    matched_entity_id UUID,
    match_confidence VARCHAR(50),
    match_method VARCHAR(50),
    processed_at TIMESTAMPTZ,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT import_staging_records_batch_id_fkey FOREIGN KEY (batch_id)
        REFERENCES "${flyway:defaultSchema}".import_batches (id) ON DELETE CASCADE,
    CONSTRAINT import_staging_records_batch_source_key UNIQUE (batch_id, source_record_id),
    CONSTRAINT valid_processing_status CHECK (
        processing_status IN ('PENDING', 'MATCHED', 'CREATED', 'UPDATED', 'FAILED', 'SKIPPED')
    ),
    CONSTRAINT valid_match_confidence CHECK (
        match_confidence IS NULL OR match_confidence IN ('EXACT', 'HIGH', 'MEDIUM', 'LOW', 'MANUAL')
    )
);

CREATE INDEX idx_import_staging_batch
    ON "${flyway:defaultSchema}".import_staging_records (batch_id, processing_status);
CREATE INDEX idx_import_staging_matched
    ON "${flyway:defaultSchema}".import_staging_records (matched_entity_type, matched_entity_id)
    WHERE matched_entity_id IS NOT NULL;

CREATE TABLE "${flyway:defaultSchema}".import_source_snapshots (
    id UUID CONSTRAINT import_source_snapshots_pkey PRIMARY KEY,
    batch_id UUID NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    file_size_bytes BIGINT NOT NULL,
    file_hash VARCHAR(64) NOT NULL,
    encryption_key_id VARCHAR(255) NOT NULL,
    storage_location TEXT NOT NULL,
    mime_type VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ,
    CONSTRAINT import_source_snapshots_batch_id_fkey FOREIGN KEY (batch_id)
        REFERENCES "${flyway:defaultSchema}".import_batches (id) ON DELETE RESTRICT,
    CONSTRAINT positive_file_size CHECK (file_size_bytes > 0)
);

CREATE INDEX idx_import_source_snapshots_batch
    ON "${flyway:defaultSchema}".import_source_snapshots (batch_id);

CREATE TABLE "${flyway:defaultSchema}".import_candidate_matches (
    id UUID CONSTRAINT import_candidate_matches_pkey PRIMARY KEY,
    staging_record_id UUID NOT NULL,
    candidate_entity_type VARCHAR(50) NOT NULL,
    candidate_entity_id UUID NOT NULL,
    match_score NUMERIC(5,2) NOT NULL,
    match_reasons JSONB,
    resolution_status VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    resolved_by UUID,
    resolved_at TIMESTAMPTZ,
    resolution_action VARCHAR(50),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT import_candidate_matches_staging_record_id_fkey FOREIGN KEY (staging_record_id)
        REFERENCES "${flyway:defaultSchema}".import_staging_records (id) ON DELETE CASCADE,
    CONSTRAINT valid_match_score CHECK (match_score >= 0 AND match_score <= 100),
    CONSTRAINT valid_resolution_status CHECK (
        resolution_status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'SKIPPED')
    ),
    CONSTRAINT valid_resolution_action CHECK (
        resolution_action IS NULL OR resolution_action IN ('MERGE', 'CREATE_NEW', 'SKIP')
    )
);

CREATE INDEX idx_import_candidate_matches_staging
    ON "${flyway:defaultSchema}".import_candidate_matches (staging_record_id);
CREATE INDEX idx_import_candidate_matches_pending
    ON "${flyway:defaultSchema}".import_candidate_matches (resolution_status)
    WHERE resolution_status = 'PENDING';

CREATE TABLE "${flyway:defaultSchema}".import_events (
    id UUID CONSTRAINT import_events_pkey PRIMARY KEY,
    batch_id UUID NOT NULL,
    staging_record_id UUID,
    event_type VARCHAR(50) NOT NULL,
    event_timestamp TIMESTAMPTZ NOT NULL,
    severity VARCHAR(50) NOT NULL DEFAULT 'INFO',
    message TEXT NOT NULL,
    details JSONB,
    CONSTRAINT import_events_batch_id_fkey FOREIGN KEY (batch_id)
        REFERENCES "${flyway:defaultSchema}".import_batches (id) ON DELETE CASCADE,
    CONSTRAINT import_events_staging_record_id_fkey FOREIGN KEY (staging_record_id)
        REFERENCES "${flyway:defaultSchema}".import_staging_records (id) ON DELETE CASCADE,
    CONSTRAINT valid_event_type CHECK (
        event_type IN ('BATCH_START', 'BATCH_COMPLETE', 'RECORD_PROCESSED',
                       'MATCH_FOUND', 'MANUAL_REVIEW_REQUIRED', 'ERROR', 'WARNING')
    ),
    CONSTRAINT valid_severity CHECK (
        severity IN ('INFO', 'WARNING', 'ERROR', 'CRITICAL')
    )
);

CREATE INDEX idx_import_events_batch
    ON "${flyway:defaultSchema}".import_events (batch_id, event_timestamp DESC);
CREATE INDEX idx_import_events_severity
    ON "${flyway:defaultSchema}".import_events (batch_id, severity, event_timestamp DESC)
    WHERE severity IN ('ERROR', 'CRITICAL');

CREATE TABLE "${flyway:defaultSchema}".import_errors (
    id UUID CONSTRAINT import_errors_pkey PRIMARY KEY,
    batch_id UUID NOT NULL,
    staging_record_id UUID,
    error_code VARCHAR(50) NOT NULL,
    error_message TEXT NOT NULL,
    error_context JSONB,
    occurred_at TIMESTAMPTZ NOT NULL,
    retry_count INTEGER DEFAULT 0,
    resolved BOOLEAN DEFAULT false,
    resolved_at TIMESTAMPTZ,
    CONSTRAINT import_errors_batch_id_fkey FOREIGN KEY (batch_id)
        REFERENCES "${flyway:defaultSchema}".import_batches (id) ON DELETE CASCADE,
    CONSTRAINT import_errors_staging_record_id_fkey FOREIGN KEY (staging_record_id)
        REFERENCES "${flyway:defaultSchema}".import_staging_records (id) ON DELETE CASCADE
);

CREATE INDEX idx_import_errors_batch
    ON "${flyway:defaultSchema}".import_errors (batch_id, occurred_at DESC);
CREATE INDEX idx_import_errors_unresolved
    ON "${flyway:defaultSchema}".import_errors (batch_id, resolved)
    WHERE resolved = false;
