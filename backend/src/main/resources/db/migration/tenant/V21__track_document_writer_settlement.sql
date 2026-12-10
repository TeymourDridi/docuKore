-- V21: Preserve physical write ownership and positive erasure evidence until finalization.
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

-- V19/V20 writers must be drained separately. Neither an old row nor a later INSERT from an
-- old binary proves single dispatch. Never manufacture primary attempts or backfill erasure.
ALTER TABLE "${flyway:defaultSchema}".patient_document_upload_attempts
    ADD COLUMN reserved_by UUID,
    ADD COLUMN writer_instance_id UUID,
    ADD COLUMN part_number INTEGER,
    ADD COLUMN single_dispatch BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN scratch_clean BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN erased BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN reserve_until TIMESTAMPTZ NOT NULL DEFAULT (now() + interval '15 minutes'),
    ADD COLUMN recover_after TIMESTAMPTZ NOT NULL DEFAULT (now() + interval '15 minutes'),
    ADD CONSTRAINT patient_document_attempt_part_check CHECK (part_number BETWEEN 1 AND 10000),
    ADD CONSTRAINT patient_document_attempt_dispatch_check CHECK (NOT single_dispatch OR reserved_by IS NOT NULL),
    ADD CONSTRAINT patient_document_attempt_erased_check CHECK
        (NOT erased OR (single_dispatch AND cancelled AND writer_state = 'SETTLED'
            AND scratch_clean AND provider_phase = 'IDLE' AND part_number IS NULL));

CREATE INDEX patient_document_attempts_due_idx
    ON "${flyway:defaultSchema}".patient_document_upload_attempts (owner_id, recover_after, id)
    WHERE NOT erased AND single_dispatch AND reserved_by IS NOT NULL
        AND (writer_state <> 'SETTLED' OR NOT scratch_clean OR cancelled);

-- Default the deadline and empty receipts in the database. The runtime may schedule a probe but
-- cannot insert an erased receipt, extend an admission deadline, or retrofit an old protocol flag.
REVOKE INSERT ON "${flyway:defaultSchema}".patient_document_upload_attempts FROM docukore_app;
GRANT INSERT (id, document_id, owner_id, instance_id, storage_provider, storage_key, writer_state, provider_phase,
    multipart_upload_id, cancelled, created_at, updated_at, reserved_by, single_dispatch)
    ON "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;
GRANT UPDATE (writer_instance_id, part_number, scratch_clean, erased, recover_after)
    ON "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;

-- Both facts are necessary. In particular, zero journal rows, a replay, or the same key at a
-- different provider cannot attest to erasure of the immutable original.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_erasure_ready(document_id UUID)
RETURNS BOOLEAN LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $ready$
    SELECT EXISTS (
        SELECT 1 FROM "${flyway:defaultSchema}".patient_documents d
        JOIN "${flyway:defaultSchema}".patient_document_upload_attempts a ON a.document_id = d.id
            AND a.storage_provider = d.storage_provider AND a.storage_key = d.storage_key
        WHERE d.id = $1 AND a.erased)
    AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_upload_attempts a
        WHERE a.document_id = $1 AND NOT a.erased);
$ready$;

-- Do not claim an operation that only another volume can advance. No new-protocol work left
-- includes zero attempts and legacy-only targets: these still need the separate readiness gate.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(owner_id UUID)
RETURNS TABLE (operation_id UUID, patient_id UUID)
LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $due$
    SELECT x.id, x.patient_id FROM "${flyway:defaultSchema}".patient_document_deletions x
    CROSS JOIN LATERAL (
        SELECT count(*) AS unfinished,
            bool_or(a.owner_id = $1 AND d.storage_state = 'DELETING'
                AND (x.retry_at IS NULL OR a.recover_after <= now())) AS locally_due
        FROM "${flyway:defaultSchema}".patient_documents d
        JOIN "${flyway:defaultSchema}".patient_document_upload_attempts a ON a.document_id = d.id
        WHERE d.patient_id = x.patient_id AND (x.target_kind = 'PATIENT' OR d.consultation_id = x.consultation_id)
            AND a.single_dispatch AND a.reserved_by IS NOT NULL AND NOT a.erased
    ) work
    WHERE x.state <> 'COMPLETED' AND (x.retry_at IS NULL OR x.retry_at <= now())
        AND (x.claim_id IS NULL OR x.claimed_until < now()) AND (work.unfinished = 0 OR work.locally_due)
    ORDER BY x.retry_at NULLS FIRST, x.accepted_at, x.id LIMIT 20;
$due$;

-- The journal FK is RESTRICT. Lock the metadata first to serialize with new FK references;
-- deleting only erased attempts leaves that FK as a final backstop against unsettled writes.
-- Single-document and whole-target callers share the same proof, locks and transactional audit.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_finalize_erasure(
    operation_id UUID, owning_cabinet UUID, only_document UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $finalize$
DECLARE
    intent RECORD;
    expected_count BIGINT;
    removed_count BIGINT;
    audited_count BIGINT;
    all_ready BOOLEAN;
BEGIN
    SELECT p.cabinet_id, x.patient_id, x.target_kind, x.consultation_id, x.accepted_by, x.accepted_role
    INTO intent FROM "${flyway:defaultSchema}".patients p
    JOIN "${flyway:defaultSchema}".patient_document_deletions x ON x.patient_id = p.id
    WHERE x.id = $1 AND x.state = 'CLEANING'
        AND (p.cabinet_id = $2 OR ($2 IS NULL AND $3 IS NOT NULL))
    FOR UPDATE OF p, x;
    IF NOT FOUND THEN
        RETURN false;
    END IF;

    SELECT count(*), COALESCE(bool_and(t.storage_state = 'DELETING'
        AND "${flyway:defaultSchema}".patient_document_erasure_ready(t.id)), true)
    INTO expected_count, all_ready FROM (
        SELECT d.id, d.storage_state FROM "${flyway:defaultSchema}".patient_documents d
        WHERE d.patient_id = intent.patient_id AND ($3 IS NULL OR d.id = $3)
            AND (intent.target_kind = 'PATIENT' OR d.consultation_id = intent.consultation_id)
        ORDER BY d.id FOR UPDATE OF d
    ) t;
    IF NOT all_ready OR ($3 IS NOT NULL AND expected_count <> 1) THEN
        RETURN false;
    END IF;

    DELETE FROM "${flyway:defaultSchema}".patient_document_upload_attempts a
    USING "${flyway:defaultSchema}".patient_documents d
    WHERE a.document_id = d.id AND a.erased AND d.storage_state = 'DELETING'
        AND d.patient_id = intent.patient_id AND ($3 IS NULL OR d.id = $3)
        AND (intent.target_kind = 'PATIENT' OR d.consultation_id = intent.consultation_id);

    WITH removed AS (
        DELETE FROM "${flyway:defaultSchema}".patient_documents d
        WHERE d.storage_state = 'DELETING' AND d.patient_id = intent.patient_id AND ($3 IS NULL OR d.id = $3)
            AND (intent.target_kind = 'PATIENT' OR d.consultation_id = intent.consultation_id)
        RETURNING d.id
    ), audited AS (
        INSERT INTO "${flyway:defaultSchema}".audit_logs
            (id, cabinet_id, entity_type, entity_id, operation, user_id, user_role, timestamp)
        SELECT pg_catalog.gen_random_uuid(), intent.cabinet_id, 'document', r.id, 'DELETE',
            intent.accepted_by, intent.accepted_role, now() FROM removed r
        RETURNING id
    )
    SELECT (SELECT count(*) FROM removed), (SELECT count(*) FROM audited) INTO removed_count, audited_count;
    IF removed_count <> expected_count OR audited_count <> expected_count THEN
        -- Unlike a false eligibility result, an unexpected write count must roll back the statement.
        RAISE EXCEPTION 'Document finalization count mismatch';
    END IF;
    RETURN true;
END;
$finalize$;

CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_remove(document_id UUID, operation_id UUID)
RETURNS BOOLEAN LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $remove$
    SELECT "${flyway:defaultSchema}".patient_document_finalize_erasure($2, NULL, $1);
$remove$;

CREATE FUNCTION "${flyway:defaultSchema}".patient_document_remove_targets(operation_id UUID, owning_cabinet UUID)
RETURNS BOOLEAN LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $targets$
    SELECT "${flyway:defaultSchema}".patient_document_finalize_erasure($1, $2, NULL);
$targets$;

-- Never consume a primary by itself, or any attempt after acceptance. A disposable replay may
-- be forgotten only after positive erasure and while its locked document is outside deletion.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_remove_attempt(attempt_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $attempt$
BEGIN
    PERFORM d.id FROM "${flyway:defaultSchema}".patient_documents d
    JOIN "${flyway:defaultSchema}".patient_document_upload_attempts a ON a.document_id = d.id
    WHERE a.id = $1 AND a.erased AND d.storage_state IN ('AVAILABLE', 'UPLOADING', 'FAILED')
        AND (a.storage_provider, a.storage_key) <> (d.storage_provider, d.storage_key)
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED'
                AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id))
    FOR UPDATE OF d;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    DELETE FROM "${flyway:defaultSchema}".patient_document_upload_attempts a WHERE a.id = $1 AND a.erased;
    RETURN FOUND;
END;
$attempt$;

-- V20's zero-attempt test cannot distinguish a cleaned orphan from missing historical proof.
-- Consume the unpublished primary only together with its metadata and all other erased attempts.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_discard_candidate(document_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $discard$
BEGIN
    PERFORM d.id FROM "${flyway:defaultSchema}".patient_documents d
    WHERE d.id = $1 AND d.storage_state IN ('UPLOADING', 'FAILED')
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED'
                AND (x.target_kind = 'PATIENT' OR x.consultation_id = d.consultation_id))
    FOR UPDATE OF d;
    IF NOT FOUND OR NOT "${flyway:defaultSchema}".patient_document_erasure_ready($1) THEN
        RETURN false;
    END IF;
    DELETE FROM "${flyway:defaultSchema}".patient_document_upload_attempts a WHERE a.document_id = $1 AND a.erased;
    DELETE FROM "${flyway:defaultSchema}".patient_documents d WHERE d.id = $1;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Document discard count mismatch';
    END IF;
    RETURN true;
END;
$discard$;

REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_finalize_erasure(UUID, UUID, UUID)
    FROM PUBLIC, docukore_app;
REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_erasure_ready(UUID),
    "${flyway:defaultSchema}".patient_document_deletions_due(UUID),
    "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove_targets(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove_attempt(UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".patient_document_erasure_ready(UUID),
    "${flyway:defaultSchema}".patient_document_deletions_due(UUID),
    "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove_targets(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove_attempt(UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID) TO docukore_app;
