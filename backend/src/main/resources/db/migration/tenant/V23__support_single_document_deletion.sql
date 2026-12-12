-- V23: Add exact document intents without changing existing patient or consultation intents.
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

-- Like patient_id and consultation_id, document_id remains in the journal after its target is gone.
-- The existing table SELECT/INSERT grants cover it; lifecycle UPDATE grants do not permit retargeting.
ALTER TABLE "${flyway:defaultSchema}".patient_document_deletions
    ADD COLUMN document_id UUID,
    DROP CONSTRAINT patient_document_deletions_target_check,
    ADD CONSTRAINT patient_document_deletions_target_check CHECK (
        (target_kind = 'PATIENT' AND consultation_id IS NULL AND document_id IS NULL)
        OR (target_kind = 'CONSULTATION' AND consultation_id IS NOT NULL AND document_id IS NULL)
        OR (target_kind = 'DOCUMENT' AND consultation_id IS NULL AND document_id IS NOT NULL));

CREATE UNIQUE INDEX patient_document_deletions_document_pending_key
    ON "${flyway:defaultSchema}".patient_document_deletions (document_id)
    WHERE target_kind = 'DOCUMENT' AND state <> 'COMPLETED';

-- Target identity only: callers must separately verify operation state, claim and erasure evidence.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_target_ids(operation_id UUID)
RETURNS SETOF UUID LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $ids$
    SELECT d.id FROM "${flyway:defaultSchema}".patient_document_deletions x
    JOIN "${flyway:defaultSchema}".patient_documents d ON d.patient_id = x.patient_id
    WHERE x.id = $1 AND (x.target_kind = 'PATIENT'
        OR (x.target_kind = 'CONSULTATION' AND d.consultation_id = x.consultation_id)
        OR (x.target_kind = 'DOCUMENT' AND d.id = x.document_id));
$ids$;

-- Publication and ordinary attempt cleanup start from a known document. Check only unfinished
-- intents for its patient; a document intent never acts as a consultation or patient fence.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_candidate(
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
    WHERE d.id = $1 AND d.storage_state IN ('UPLOADING', 'FAILED')
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED' AND (x.target_kind = 'PATIENT'
                OR (x.target_kind = 'CONSULTATION' AND x.consultation_id = d.consultation_id)
                OR (x.target_kind = 'DOCUMENT' AND x.document_id = d.id)));
    RETURN FOUND;
END;
$candidate$;

CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_mark_deleting(operation_id UUID)
RETURNS VOID LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $mark$
    UPDATE "${flyway:defaultSchema}".patient_documents d SET storage_state = 'DELETING', updated_at = now()
    WHERE d.id IN (SELECT t.id FROM "${flyway:defaultSchema}".patient_document_deletions x
        CROSS JOIN LATERAL "${flyway:defaultSchema}".patient_document_target_ids(x.id) AS t(id)
        WHERE x.id = $1 AND x.state <> 'COMPLETED');
$mark$;

CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_remove_attempt(attempt_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $attempt$
BEGIN
    PERFORM d.id FROM "${flyway:defaultSchema}".patient_documents d
    JOIN "${flyway:defaultSchema}".patient_document_upload_attempts a ON a.document_id = d.id
    WHERE a.id = $1 AND a.erased AND d.storage_state IN ('AVAILABLE', 'UPLOADING', 'FAILED')
        AND (a.storage_provider, a.storage_key) <> (d.storage_provider, d.storage_key)
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED' AND (x.target_kind = 'PATIENT'
                OR (x.target_kind = 'CONSULTATION' AND x.consultation_id = d.consultation_id)
                OR (x.target_kind = 'DOCUMENT' AND x.document_id = d.id)))
    FOR UPDATE OF d;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    DELETE FROM "${flyway:defaultSchema}".patient_document_upload_attempts a WHERE a.id = $1 AND a.erased;
    RETURN FOUND;
END;
$attempt$;

CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_discard_candidate(document_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $discard$
BEGIN
    PERFORM d.id FROM "${flyway:defaultSchema}".patient_documents d
    WHERE d.id = $1 AND d.storage_state IN ('UPLOADING', 'FAILED')
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED' AND (x.target_kind = 'PATIENT'
                OR (x.target_kind = 'CONSULTATION' AND x.consultation_id = d.consultation_id)
                OR (x.target_kind = 'DOCUMENT' AND x.document_id = d.id)))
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

-- Both existing removal wrappers retain their original signatures and call this private finalizer.
-- Lock target metadata before examining receipts; the restrictive attempt FK remains the final backstop.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_finalize_erasure(
    operation_id UUID, owning_cabinet UUID, only_document UUID)
RETURNS BOOLEAN LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $finalize$
DECLARE
    intent RECORD;
    expected_count BIGINT;
    removed_count BIGINT;
    audited_count BIGINT;
    all_ready BOOLEAN;
BEGIN
    SELECT p.cabinet_id, x.target_kind, x.accepted_by, x.accepted_role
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
        JOIN "${flyway:defaultSchema}".patient_document_target_ids($1) AS target(id) ON target.id = d.id
        WHERE $3 IS NULL OR d.id = $3
        ORDER BY d.id FOR UPDATE OF d
    ) t;
    -- An empty parent can finish after a covered child; an absent exact document is not an erasure receipt.
    IF NOT all_ready OR (($3 IS NOT NULL OR intent.target_kind = 'DOCUMENT') AND expected_count <> 1) THEN
        RETURN false;
    END IF;

    DELETE FROM "${flyway:defaultSchema}".patient_document_upload_attempts a
    USING "${flyway:defaultSchema}".patient_documents d, "${flyway:defaultSchema}".patient_document_target_ids($1) AS t(id)
    WHERE a.document_id = d.id AND d.id = t.id AND a.erased AND d.storage_state = 'DELETING'
        AND ($3 IS NULL OR d.id = $3);

    WITH removed AS (
        DELETE FROM "${flyway:defaultSchema}".patient_documents d
        USING "${flyway:defaultSchema}".patient_document_target_ids($1) AS t(id)
        WHERE d.id = t.id AND d.storage_state = 'DELETING' AND ($3 IS NULL OR d.id = $3)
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
        RAISE EXCEPTION 'Document finalization count mismatch';
    END IF;
    RETURN true;
END;
$finalize$;

-- Both worker generations use the same V22 settlement, backoff and ownership checks. Apply the
-- kind filter before LIMIT so new document work cannot hide a due parent from an old worker.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due_scoped(
    owner_id UUID, provider TEXT, include_documents BOOLEAN)
RETURNS TABLE (operation_id UUID, patient_id UUID)
LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $due$
    SELECT x.id, x.patient_id FROM "${flyway:defaultSchema}".patient_document_deletions x
    CROSS JOIN LATERAL (
        SELECT count(*) AS unfinished,
            bool_or(a.owner_id = $1 AND a.storage_provider = $2 AND d.storage_state = 'DELETING'
                AND a.settlement_recovery <> 'NEEDS_MANUAL_REVIEW'
                AND (a.recover_after <= now() OR (a.settlement_recovery = 'UNTRIED' AND x.retry_at IS NULL))) AS locally_due
        FROM "${flyway:defaultSchema}".patient_document_target_ids(x.id) AS t(id)
        JOIN "${flyway:defaultSchema}".patient_documents d ON d.id = t.id
        JOIN "${flyway:defaultSchema}".patient_document_upload_attempts a ON a.document_id = d.id
        WHERE a.single_dispatch AND a.reserved_by IS NOT NULL AND NOT a.erased
    ) work
    WHERE (x.target_kind IN ('PATIENT', 'CONSULTATION') OR ($3 AND x.target_kind = 'DOCUMENT'))
        AND x.state <> 'COMPLETED' AND (x.retry_at IS NULL OR x.retry_at <= now())
        AND (x.claim_id IS NULL OR x.claimed_until < now()) AND (work.unfinished = 0 OR work.locally_due)
    ORDER BY x.retry_at NULLS FIRST, x.accepted_at, x.id LIMIT 20;
$due$;

-- A pre-V23 worker interprets a null consultation as a patient deletion. Its discovery AND claim
-- paths use this signature and must never receive a DOCUMENT intent. Upgrade mutation/admission
-- paths before enabling single-document acceptance: old writers do not check for parent overlap.
CREATE OR REPLACE FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(owner_id UUID, provider TEXT)
RETURNS TABLE (operation_id UUID, patient_id UUID)
LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $parents$
    SELECT w.operation_id, w.patient_id FROM "${flyway:defaultSchema}".patient_document_deletions_due_scoped($1, $2, false) w;
$parents$;

CREATE FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due_v23(owner_id UUID, provider TEXT)
RETURNS TABLE (operation_id UUID, patient_id UUID)
LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $all_kinds$
    SELECT w.operation_id, w.patient_id FROM "${flyway:defaultSchema}".patient_document_deletions_due_scoped($1, $2, true) w;
$all_kinds$;

-- CREATE OR REPLACE retains existing owners and ACLs, including the private V21 finalizer and
-- its restricted wrappers. The three new functions are read-only and run with the caller's privileges.
REVOKE ALL ON FUNCTION "${flyway:defaultSchema}".patient_document_target_ids(UUID),
    "${flyway:defaultSchema}".patient_document_deletions_due_scoped(UUID, TEXT, BOOLEAN),
    "${flyway:defaultSchema}".patient_document_deletions_due_v23(UUID, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".patient_document_target_ids(UUID),
    "${flyway:defaultSchema}".patient_document_deletions_due_scoped(UUID, TEXT, BOOLEAN),
    "${flyway:defaultSchema}".patient_document_deletions_due_v23(UUID, TEXT) TO docukore_app;
