-- Protected deletion impact, fenced document transitions and verified erasure finalization.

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

-- Target identity only: callers must separately verify operation state, claim and erasure evidence.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_target_ids(operation_id UUID)
RETURNS SETOF UUID LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $ids$
    SELECT d.id FROM "${flyway:defaultSchema}".patient_document_deletions x
    JOIN "${flyway:defaultSchema}".patient_documents d ON d.patient_id = x.patient_id
    WHERE x.id = $1 AND (x.target_kind = 'PATIENT'
        OR (x.target_kind = 'CONSULTATION' AND d.consultation_id = x.consultation_id)
        OR (x.target_kind = 'DOCUMENT' AND d.id = x.document_id));
$ids$;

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

-- Publication and ordinary attempt cleanup start from a known document. Check only unfinished
-- intents for its patient; a document intent never acts as a consultation or patient fence.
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
    WHERE d.id = $1 AND d.storage_state IN ('UPLOADING', 'FAILED')
        AND NOT EXISTS (SELECT 1 FROM "${flyway:defaultSchema}".patient_document_deletions x
            WHERE x.patient_id = d.patient_id AND x.state <> 'COMPLETED' AND (x.target_kind = 'PATIENT'
                OR (x.target_kind = 'CONSULTATION' AND x.consultation_id = d.consultation_id)
                OR (x.target_kind = 'DOCUMENT' AND x.document_id = d.id)));
    RETURN FOUND;
END;
$candidate$;

-- Accepting the intent fences publication. Parent locking/authorization precedes this fixed operation.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_mark_deleting(operation_id UUID)
RETURNS VOID LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $mark$
    UPDATE "${flyway:defaultSchema}".patient_documents d SET storage_state = 'DELETING', updated_at = now()
    WHERE d.id IN (SELECT t.id FROM "${flyway:defaultSchema}".patient_document_deletions x
        CROSS JOIN LATERAL "${flyway:defaultSchema}".patient_document_target_ids(x.id) AS t(id)
        WHERE x.id = $1 AND x.state <> 'COMPLETED');
$mark$;

-- Never consume a primary by itself, or any attempt after acceptance. A disposable replay may
-- be forgotten only after positive erasure and while its locked document is outside deletion.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_remove_attempt(attempt_id UUID)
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

-- Consume the unpublished primary only together with its metadata and all other erased attempts.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_discard_candidate(document_id UUID)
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

-- Removal wrappers delegate to this private finalizer.
-- Lock target metadata before examining receipts; the restrictive attempt FK remains the final backstop.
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
        -- Unlike a false eligibility result, an unexpected write count must roll back the statement.
        RAISE EXCEPTION 'Document finalization count mismatch';
    END IF;
    RETURN true;
END;
$finalize$;

CREATE FUNCTION "${flyway:defaultSchema}".patient_document_remove(document_id UUID, operation_id UUID)
RETURNS BOOLEAN LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $remove$
    SELECT "${flyway:defaultSchema}".patient_document_finalize_erasure($2, NULL, $1);
$remove$;

CREATE FUNCTION "${flyway:defaultSchema}".patient_document_remove_targets(operation_id UUID, owning_cabinet UUID)
RETURNS BOOLEAN LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $targets$
    SELECT "${flyway:defaultSchema}".patient_document_finalize_erasure($1, $2, NULL);
$targets$;

-- Return due deletion work for one storage owner and provider across every target kind.
-- Count all unfinished work for readiness. Only locally due work can make a worker eligible;
-- a retry request cannot shorten an uncertain attempt's deadline or reopen manual review.
CREATE FUNCTION "${flyway:defaultSchema}".patient_document_deletions_due(owner_id UUID, provider TEXT)
RETURNS TABLE (operation_id UUID, patient_id UUID)
LANGUAGE sql STABLE SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS $due$
    SELECT intent.id, intent.patient_id
    FROM "${flyway:defaultSchema}".patient_document_deletions intent
    CROSS JOIN LATERAL (
        SELECT count(*) AS unfinished,
            bool_or(
                attempt.owner_id = $1
                AND attempt.storage_provider = $2
                AND document.storage_state = 'DELETING'
                AND attempt.settlement_recovery <> 'NEEDS_MANUAL_REVIEW'
                AND (attempt.recover_after <= now()
                    OR (attempt.settlement_recovery = 'UNTRIED' AND intent.retry_at IS NULL))
            ) AS locally_due
        FROM "${flyway:defaultSchema}".patient_document_target_ids(intent.id) AS target_document(id)
        JOIN "${flyway:defaultSchema}".patient_documents document ON document.id = target_document.id
        JOIN "${flyway:defaultSchema}".patient_document_upload_attempts attempt
            ON attempt.document_id = document.id
        WHERE attempt.single_dispatch AND attempt.reserved_by IS NOT NULL AND NOT attempt.erased
    ) work
    WHERE intent.target_kind IN ('PATIENT', 'CONSULTATION', 'DOCUMENT')
        AND intent.state <> 'COMPLETED'
        AND (intent.retry_at IS NULL OR intent.retry_at <= now())
        AND (intent.claim_id IS NULL OR intent.claimed_until < now())
        AND (work.unfinished = 0 OR work.locally_due)
    ORDER BY intent.retry_at NULLS FIRST, intent.accepted_at, intent.id
    LIMIT 20;
$due$;
