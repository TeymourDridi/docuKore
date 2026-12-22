-- Least-privilege runtime access to platform tables and views.

REVOKE CREATE ON SCHEMA "${flyway:defaultSchema}" FROM PUBLIC, docukore_app;
GRANT USAGE ON SCHEMA "${flyway:defaultSchema}" TO docukore_app;

GRANT SELECT, INSERT, UPDATE ON TABLE
    "${flyway:defaultSchema}".users,
    "${flyway:defaultSchema}".initial_cabinet_registrations,
    "${flyway:defaultSchema}".email_verification_tokens
TO docukore_app;
GRANT SELECT, UPDATE ON TABLE "${flyway:defaultSchema}".installation_setup TO docukore_app;
GRANT SELECT, INSERT ON TABLE
    "${flyway:defaultSchema}".cabinets,
    "${flyway:defaultSchema}".cabinet_schema_allocations
TO docukore_app;
GRANT SELECT ON TABLE
    "${flyway:defaultSchema}".cabinet_memberships,
    "${flyway:defaultSchema}".membership_permissions,
    "${flyway:defaultSchema}".cabinet_subscriptions,
    "${flyway:defaultSchema}".cabinet_legacy_schema_observations,
    "${flyway:defaultSchema}".cabinet_schema_creation_receipts
TO docukore_app;

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    "${flyway:defaultSchema}".spring_session,
    "${flyway:defaultSchema}".spring_session_attributes
TO docukore_app;

GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA "${flyway:defaultSchema}" TO docukore_app;
REVOKE UPDATE ON ALL SEQUENCES IN SCHEMA "${flyway:defaultSchema}" FROM PUBLIC, docukore_app;

-- Receipts, allocations and subscriptions are write-controlled by provisioning code or triggers.
REVOKE UPDATE, DELETE, TRUNCATE ON TABLE
    "${flyway:defaultSchema}".cabinet_schema_allocations
FROM PUBLIC, docukore_app;
REVOKE DELETE, TRUNCATE ON TABLE
    "${flyway:defaultSchema}".initial_cabinet_registrations
FROM PUBLIC, docukore_app;
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON TABLE
    "${flyway:defaultSchema}".cabinet_schema_creation_receipts,
    "${flyway:defaultSchema}".cabinet_legacy_schema_observations,
    "${flyway:defaultSchema}".cabinet_subscriptions
FROM PUBLIC, docukore_app;
REVOKE UPDATE (migration_status, migration_attempt_id, migration_started_at,
    migration_finished_at, migration_version)
ON TABLE "${flyway:defaultSchema}".cabinets FROM PUBLIC, docukore_app;

REVOKE SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE
    "${flyway:defaultSchema}".flyway_schema_history
FROM PUBLIC, docukore_app;

-- Views restrict permission DML to their permission code and columns.
REVOKE ALL PRIVILEGES ON TABLE
    "${flyway:defaultSchema}".record_deletion_permissions,
    "${flyway:defaultSchema}".read_write_permissions
FROM PUBLIC, docukore_app;
GRANT INSERT (id, membership_id, permission_code, granted_at, granted_by),
      SELECT (membership_id, revoked_at),
      UPDATE (revoked_at)
    ON TABLE "${flyway:defaultSchema}".record_deletion_permissions TO docukore_app;
GRANT INSERT (id, membership_id, permission_code, granted_at, granted_by),
      SELECT (membership_id, revoked_at),
      UPDATE (revoked_at)
    ON TABLE "${flyway:defaultSchema}".read_write_permissions TO docukore_app;

-- Future objects created by the migration owner start least-privileged.
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO docukore_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    REVOKE TRUNCATE, REFERENCES, TRIGGER ON TABLES FROM docukore_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    GRANT USAGE, SELECT ON SEQUENCES TO docukore_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA "${flyway:defaultSchema}"
    REVOKE UPDATE ON SEQUENCES FROM docukore_app;
