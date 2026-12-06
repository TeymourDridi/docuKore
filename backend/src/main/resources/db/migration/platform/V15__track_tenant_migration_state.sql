-- Existing tenants stay closed until this application's startup validates and upgrades them.
-- Administrative suspension and provisioning lifecycle remain independent.
ALTER TABLE cabinets
    ADD COLUMN migration_status VARCHAR(24) NOT NULL DEFAULT 'MIGRATING',
    ADD COLUMN migration_attempt_id UUID,
    ADD COLUMN migration_started_at TIMESTAMPTZ,
    ADD COLUMN migration_finished_at TIMESTAMPTZ,
    ADD COLUMN migration_version VARCHAR(50),
    ADD CONSTRAINT cabinets_migration_status_check
        CHECK (migration_status IN ('READY', 'MIGRATING', 'MIGRATION_FAILED'));

-- Default table grants from V12 must not let runtime requests publish migration health.
REVOKE UPDATE (migration_status, migration_attempt_id, migration_started_at,
    migration_finished_at, migration_version) ON cabinets FROM PUBLIC, docukore_app;
