-- V22: Route physical recovery by owner and provider; never infer settlement for an existing row.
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

ALTER TABLE "${flyway:defaultSchema}".patient_document_upload_attempts
    DROP CONSTRAINT patient_document_upload_attempts_provider_phase_check,
    ADD CONSTRAINT patient_document_upload_attempts_provider_phase_check CHECK
        (provider_phase IN ('IDLE', 'CREATING', 'TRANSFERRING', 'COMPLETING', 'COMPLETED') OR
         (storage_provider = 'S3' AND single_dispatch AND provider_phase IN
            ('CREATE_NOT_SENT', 'PART_NOT_SENT', 'COMPLETE_NOT_SENT'))),
    ADD COLUMN settlement_recovery TEXT NOT NULL DEFAULT 'UNTRIED',
    ADD CONSTRAINT patient_document_settlement_recovery_check CHECK
        (settlement_recovery = 'UNTRIED' OR (storage_provider = 'S3' AND single_dispatch AND NOT erased
            AND provider_phase IN ('CREATING', 'TRANSFERRING', 'COMPLETING')
            AND (settlement_recovery IN ('RETRY_1M', 'RETRY_15M', 'RETRY_OVERNIGHT')
                 OR (settlement_recovery = 'NEEDS_MANUAL_REVIEW' AND cancelled))));

GRANT UPDATE (settlement_recovery) ON "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;

DROP INDEX "${flyway:defaultSchema}".patient_document_attempts_due_idx;
CREATE INDEX patient_document_attempts_due_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (owner_id, storage_provider, recover_after, id)
    WHERE NOT erased AND single_dispatch AND reserved_by IS NOT NULL AND settlement_recovery <> 'NEEDS_MANUAL_REVIEW'
        AND (writer_state <> 'SETTLED' OR NOT scratch_clean OR cancelled);

-- Count ALL unfinished work for readiness. Only locally due work can make a worker eligible;
-- a retry request cannot shorten an uncertain attempt's deadline or reopen manual review.
DROP FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(UUID);
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(owner_id UUID, provider TEXT)
RETURNS TABLE (operation_id UUID, patient_id UUID)
LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $due$
    SELECT x.id, x.patient_id FROM "${flyway:defaultSchema}".patient_document_deletions x
    CROSS JOIN LATERAL (
        SELECT count(*) AS unfinished,
            bool_or(a.owner_id = $1 AND a.storage_provider = $2 AND d.storage_state = 'DELETING'
                AND a.settlement_recovery <> 'NEEDS_MANUAL_REVIEW'
                AND (a.recover_after <= now() OR (a.settlement_recovery = 'UNTRIED' AND x.retry_at IS NULL))) AS locally_due
        FROM "${flyway:defaultSchema}".patient_documents d
        JOIN "${flyway:defaultSchema}".patient_document_upload_attempts a ON a.document_id = d.id
        WHERE d.patient_id = x.patient_id AND (x.target_kind = 'PATIENT' OR d.consultation_id = x.consultation_id)
            AND a.single_dispatch AND a.reserved_by IS NOT NULL AND NOT a.erased
    ) work
    WHERE x.state <> 'COMPLETED' AND (x.retry_at IS NULL OR x.retry_at <= now())
        AND (x.claim_id IS NULL OR x.claimed_until < now()) AND (work.unfinished = 0 OR work.locally_due)
    ORDER BY x.retry_at NULLS FIRST, x.accepted_at, x.id LIMIT 20;
$due$;
REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(UUID, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(UUID, TEXT) TO docukore_app;
