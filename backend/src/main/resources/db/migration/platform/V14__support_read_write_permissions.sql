-- The backend/Flyway configuration validates this identifier before placeholder replacement.
DO $$
BEGIN
    IF NOT (
        (current_database() = 'docukore_test' AND current_user = 'docukore_test_runner')
        OR (current_database() = 'docukore' AND current_user = 'docukore_migrator')
    ) THEN
        RAISE EXCEPTION 'Invalid migration database and owner role';
    END IF;
    IF '${flyway:defaultSchema}' !~ '^[a-z][a-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'Invalid platform schema identifier';
    END IF;
END;
$$;

-- Keep membership_permissions read-only to runtime. The view limits writes to READ_WRITE rows
-- and shares the base table's active-grant uniqueness constraint and grant history.
CREATE VIEW "${flyway:defaultSchema}".read_write_permissions AS
    SELECT id, membership_id, permission_code, granted_at, granted_by, revoked_at
    FROM "${flyway:defaultSchema}".membership_permissions
    WHERE permission_code = 'READ_WRITE'
    WITH LOCAL CHECK OPTION;

REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".read_write_permissions FROM PUBLIC, docukore_app;
GRANT INSERT (id, membership_id, permission_code, granted_at, granted_by),
      SELECT (membership_id, revoked_at),
      UPDATE (revoked_at)
    ON TABLE "${flyway:defaultSchema}".read_write_permissions TO docukore_app;
