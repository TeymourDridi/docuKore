-- Exact runtime ACLs for tenant tables, sequences, functions and future objects.

REVOKE CREATE ON SCHEMA "${flyway:defaultSchema}" FROM PUBLIC, docukore_app;
GRANT USAGE ON SCHEMA "${flyway:defaultSchema}" TO docukore_app;

REVOKE ALL PRIVILEGES ON TABLE
    "${flyway:defaultSchema}".patients,
    "${flyway:defaultSchema}".patient_names,
    "${flyway:defaultSchema}".patient_identifiers,
    "${flyway:defaultSchema}".patient_administrative_identity,
    "${flyway:defaultSchema}".patient_contacts,
    "${flyway:defaultSchema}".patient_addresses,
    "${flyway:defaultSchema}".patient_emergency_contacts,
    "${flyway:defaultSchema}".staff_profiles,
    "${flyway:defaultSchema}".patient_allergies,
    "${flyway:defaultSchema}".patient_medical_alerts,
    "${flyway:defaultSchema}".patient_conditions,
    "${flyway:defaultSchema}".audit_logs,
    "${flyway:defaultSchema}".import_batches,
    "${flyway:defaultSchema}".import_staging_records,
    "${flyway:defaultSchema}".import_source_snapshots,
    "${flyway:defaultSchema}".import_candidate_matches,
    "${flyway:defaultSchema}".import_events,
    "${flyway:defaultSchema}".import_errors,
    "${flyway:defaultSchema}".consultations,
    "${flyway:defaultSchema}".agenda_settings,
    "${flyway:defaultSchema}".appointments,
    "${flyway:defaultSchema}".appointment_events,
    "${flyway:defaultSchema}".prescription_designs,
    "${flyway:defaultSchema}".prescription_print_jobs,
    "${flyway:defaultSchema}".prescription_print_job_serials,
    "${flyway:defaultSchema}".patient_documents,
    "${flyway:defaultSchema}".patient_document_deletions,
    "${flyway:defaultSchema}".patient_document_upload_attempts
FROM PUBLIC, docukore_app;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE "${flyway:defaultSchema}".patients TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".patient_contacts TO docukore_app;
GRANT UPDATE (is_current) ON TABLE "${flyway:defaultSchema}".patient_contacts TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".audit_logs TO docukore_app;

GRANT SELECT, INSERT, DELETE ON TABLE "${flyway:defaultSchema}".consultations TO docukore_app;
GRANT UPDATE (consultation_date, note, updated_at, motif, symptoms, medical_observations,
    clinical_examination, blood_pressure, heart_rate, temperature_c, weight_kg, diagnosis, treatment,
    recommendations, follow_up)
    ON TABLE "${flyway:defaultSchema}".consultations TO docukore_app;

GRANT SELECT, INSERT, DELETE ON TABLE "${flyway:defaultSchema}".patient_allergies TO docukore_app;
GRANT UPDATE (allergen_type, allergen_name, reaction_severity, reaction_description, onset_date,
    is_active, notes, updated_at)
    ON TABLE "${flyway:defaultSchema}".patient_allergies TO docukore_app;

GRANT SELECT, INSERT, DELETE ON TABLE "${flyway:defaultSchema}".patient_conditions TO docukore_app;
GRANT UPDATE (condition_name, note, is_active, updated_at)
    ON TABLE "${flyway:defaultSchema}".patient_conditions TO docukore_app;

GRANT DELETE ON TABLE "${flyway:defaultSchema}".patient_medical_alerts TO docukore_app;
GRANT SELECT (id, patient_id, alert_description, is_active, created_at)
    ON TABLE "${flyway:defaultSchema}".patient_medical_alerts TO docukore_app;

GRANT SELECT ON TABLE "${flyway:defaultSchema}".agenda_settings TO docukore_app;
GRANT UPDATE (time_zone, initialized_by, initialized_at)
    ON TABLE "${flyway:defaultSchema}".agenda_settings TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".appointments TO docukore_app;
GRANT UPDATE (starts_at, ends_at, duration_minutes, status, reason, notes, cancellation_reason,
    version, updated_at, updated_by)
    ON TABLE "${flyway:defaultSchema}".appointments TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".appointment_events TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".prescription_designs TO docukore_app;
GRANT UPDATE (layout, updated_at)
    ON TABLE "${flyway:defaultSchema}".prescription_designs TO docukore_app;

GRANT SELECT, INSERT, DELETE ON TABLE
    "${flyway:defaultSchema}".prescription_print_jobs,
    "${flyway:defaultSchema}".prescription_print_job_serials
TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".patient_documents TO docukore_app;
GRANT UPDATE (category, deactivated_at, deactivated_by, updated_at, updated_by)
    ON TABLE "${flyway:defaultSchema}".patient_documents TO docukore_app;

GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".patient_document_deletions TO docukore_app;
GRANT UPDATE (state, retry_at, claim_id, claimed_until, completed_at, failure_category)
    ON TABLE "${flyway:defaultSchema}".patient_document_deletions TO docukore_app;

GRANT SELECT ON TABLE "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;
GRANT INSERT (id, document_id, owner_id, instance_id, storage_provider, storage_key, writer_state,
    provider_phase, multipart_upload_id, cancelled, created_at, updated_at, reserved_by, single_dispatch)
    ON TABLE "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;
GRANT UPDATE (writer_state, provider_phase, multipart_upload_id, cancelled, updated_at,
    writer_instance_id, part_number, scratch_clean, erased, recover_after, settlement_recovery)
    ON TABLE "${flyway:defaultSchema}".patient_document_upload_attempts TO docukore_app;

REVOKE ALL PRIVILEGES ON SEQUENCE "${flyway:defaultSchema}".patient_number_seq FROM PUBLIC, docukore_app;
GRANT USAGE, SELECT ON SEQUENCE "${flyway:defaultSchema}".patient_number_seq TO docukore_app;

REVOKE ALL PRIVILEGES ON SEQUENCE "${flyway:defaultSchema}".prescription_serial_seq FROM PUBLIC, docukore_app;
GRANT USAGE ON SEQUENCE "${flyway:defaultSchema}".prescription_serial_seq TO docukore_app;

-- Migration history is not a runtime object.
REVOKE SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE
    "${flyway:defaultSchema}".flyway_schema_history_tenant
FROM PUBLIC, docukore_app;

REVOKE ALL ON FUNCTION
    "${flyway:defaultSchema}".patient_deletion_impact(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_deletion_impact(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_target_ids(UUID),
    "${flyway:defaultSchema}".patient_document_erasure_ready(UUID),
    "${flyway:defaultSchema}".patient_document_candidate(UUID, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, TEXT),
    "${flyway:defaultSchema}".patient_document_mark_deleting(UUID),
    "${flyway:defaultSchema}".patient_document_remove_attempt(UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID),
    "${flyway:defaultSchema}".patient_document_finalize_erasure(UUID, UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove_targets(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_deletions_due(UUID, TEXT)
FROM PUBLIC, docukore_app;

GRANT EXECUTE ON FUNCTION
    "${flyway:defaultSchema}".patient_deletion_impact(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_deletion_impact(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_target_ids(UUID),
    "${flyway:defaultSchema}".patient_document_erasure_ready(UUID),
    "${flyway:defaultSchema}".patient_document_candidate(UUID, TEXT, TEXT, BIGINT, TEXT, TEXT, TEXT, TEXT),
    "${flyway:defaultSchema}".patient_document_mark_deleting(UUID),
    "${flyway:defaultSchema}".patient_document_remove_attempt(UUID),
    "${flyway:defaultSchema}".patient_document_discard_candidate(UUID),
    "${flyway:defaultSchema}".patient_document_remove(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_remove_targets(UUID, UUID),
    "${flyway:defaultSchema}".patient_document_deletions_due(UUID, TEXT)
TO docukore_app;

-- CURRENT_USER is the effective owner (docukore_migrator or docukore_test_runner).
-- Per-schema defaults apply only to future objects and do not transfer ownership.
-- A future append-only table must explicitly narrow these general DML defaults.
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO docukore_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    REVOKE TRUNCATE, REFERENCES, TRIGGER ON TABLES FROM docukore_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    GRANT USAGE, SELECT ON SEQUENCES TO docukore_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    REVOKE UPDATE ON SEQUENCES FROM docukore_app;
