-- V14: Enable scoped clinical deletion without changing any patient foreign keys.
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

GRANT DELETE ON TABLE
    "${flyway:defaultSchema}".patients,
    "${flyway:defaultSchema}".consultations,
    "${flyway:defaultSchema}".patient_allergies,
    "${flyway:defaultSchema}".patient_conditions,
    "${flyway:defaultSchema}".patient_medical_alerts
TO docukore_app;
GRANT SELECT (id, patient_id, alert_description, is_active, created_at)
    ON TABLE "${flyway:defaultSchema}".patient_medical_alerts TO docukore_app;

-- The only new read boundary for protected identity history. This fixed query returns counts and a digest,
-- not row values. Each canonical JSONB row keeps every column, including nulls; the table tag identifies its
-- column types. Hash the UTF-8 row data and frame each fixed-length hash with its table tag before aggregation.
CREATE FUNCTION "${flyway:defaultSchema}".patient_deletion_impact(cabinet_id UUID, patient_id UUID)
RETURNS TABLE (consultations BIGINT, allergies BIGINT, conditions BIGINT, medical_alerts BIGINT, fingerprint BYTEA)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
SET TimeZone = 'UTC'
SET DateStyle = 'ISO, YMD'
AS $impact$
    WITH target AS (
        SELECT p.id, pg_catalog.to_jsonb(p) AS row_data
        FROM "${flyway:defaultSchema}".patients p
        WHERE p.cabinet_id = $1 AND p.id = $2
    ), snapshot_rows AS (
        SELECT 'patients' AS table_tag, p.id, p.row_data FROM target p
        UNION ALL
        SELECT 'patient_names', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_names c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_identifiers', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_identifiers c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_administrative_identity', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_administrative_identity c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_contacts', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_contacts c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_addresses', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_addresses c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_emergency_contacts', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_emergency_contacts c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'consultations', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".consultations c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_allergies', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_allergies c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_conditions', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_conditions c JOIN target p ON c.patient_id = p.id
        UNION ALL
        SELECT 'patient_medical_alerts', c.id, pg_catalog.to_jsonb(c)
        FROM "${flyway:defaultSchema}".patient_medical_alerts c JOIN target p ON c.patient_id = p.id
    )
    SELECT count(*) FILTER (WHERE table_tag = 'consultations'),
           count(*) FILTER (WHERE table_tag = 'patient_allergies'),
           count(*) FILTER (WHERE table_tag = 'patient_conditions'),
           count(*) FILTER (WHERE table_tag = 'patient_medical_alerts'),
           pg_catalog.sha256(pg_catalog.string_agg(
               pg_catalog.convert_to(table_tag || ':', 'UTF8')
                   || pg_catalog.sha256(pg_catalog.convert_to(row_data::text, 'UTF8')),
               ''::bytea ORDER BY table_tag COLLATE pg_catalog."C", id))
    FROM snapshot_rows
    HAVING count(*) > 0;
$impact$;

REVOKE ALL PRIVILEGES ON FUNCTION "${flyway:defaultSchema}".patient_deletion_impact(UUID, UUID)
    FROM PUBLIC, docukore_app;
GRANT EXECUTE ON FUNCTION "${flyway:defaultSchema}".patient_deletion_impact(UUID, UUID) TO docukore_app;
