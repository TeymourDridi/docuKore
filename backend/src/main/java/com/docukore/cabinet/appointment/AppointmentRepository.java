package com.docukore.cabinet.appointment;

import org.springframework.security.access.AccessDeniedException;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.TenantContext;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Appointment persistence primitives on the connection already enlisted in the authorized tenant transaction. */
@Repository
class AppointmentRepository
{
    /** Only runtime-readable catalogs are inspected; tenant Flyway history remains inaccessible. */
    private static final String READY = """
        WITH required(table_name, privilege) AS (
            VALUES ('agenda_settings', 'SELECT'), ('appointments', 'SELECT'), ('appointments', 'INSERT'),
                ('appointment_events', 'SELECT'), ('appointment_events', 'INSERT')
        )
        SELECT NOT EXISTS (
            SELECT 1 FROM required WHERE pg_catalog.has_table_privilege(pg_catalog.to_regclass(
                pg_catalog.format('%I.%I', ?, table_name)), privilege) IS DISTINCT FROM true
        ) AND (
            SELECT count(*) = 4 FROM pg_catalog.pg_constraint c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.connamespace
            WHERE n.nspname = ? AND c.convalidated AND c.conname IN (
                'agenda_settings_singleton', 'appointments_patient_fk',
                'appointments_no_overlap', 'appointment_events_appointment_fk')
        )
        """;

    /** Shared JDBC execution boundary on the already-enlisted tenant Hibernate session. */
    private final AppointmentPersistence persistence;
    /** Resolves the authenticated actor; timezone provenance is never accepted from a client. */
    private final CurrentAccount currentAccount;
    /** Timezone setup/correction is OWNER-only, independently of ordinary READ_WRITE permission. */
    private final CabinetAuthorizationService authorization;

    AppointmentRepository(AppointmentPersistence persistence, CurrentAccount currentAccount,
            CabinetAuthorizationService authorization)
    {
        this.persistence = persistence;
        this.currentAccount = currentAccount;
        this.authorization = authorization;
    }

    void requireReady()
    {
        persistence.execute("READINESS", statements ->
        {
            try (var statement = statements.prepareStatement(READY))
            {
                statement.setString(1, TenantContext.getSchemaName());
                statement.setString(2, TenantContext.getSchemaName());
                try (var rows = statement.executeQuery())
                {
                    if (!rows.next() || !rows.getBoolean(1))
                    {
                        throw new AppointmentUnavailable();
                    }
                }
            }
            return null;
        });
    }

    String timeZone()
    {
        return persistence.execute("TIME_ZONE_READ", statements -> readTimeZone(statements, false));
    }

    /**
     * Serializes first setup and corrections with all future appointment insertions.
     * Initial actor/time remain the provenance of the original selection, even after a pre-booking correction.
     * This method must be called inside the trusted gateway and a READ_COMMITTED tenant transaction.
     *
     * @param timeZone the explicit supported region or UTC
     * @return the selected cabinet timezone
     */
    String setTimeZone(String timeZone)
    {
        UUID cabinet = TenantContext.requireCabinetId();
        UUID actor = currentAccount.requireId();
        if (!authorization.requireSoleAvailableCabinet(actor).equals(cabinet) || !authorization.isOwner(cabinet, actor))
        {
            throw new AccessDeniedException("Agenda timezone setup is denied");
        }
        String selected = AgendaTime.requireTimeZone(timeZone).getId();
        return persistence.executeReadCommitted("TIME_ZONE_LOCK", statements ->
        {
            String existing = readTimeZone(statements, true);
            if (selected.equals(existing))
            {
                return existing;
            }
            String schema = schema();
            String checkSql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM %s.appointments
                )
                """.formatted(schema);
            try (var statement = statements.prepareStatement("TIME_ZONE_LOCK_CHECK", checkSql))
            {
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    if (rows.getBoolean(1))
                    {
                        throw new AppointmentTimeZoneLocked();
                    }
                }
            }
            String updateSql = """
                UPDATE %s.agenda_settings
                SET time_zone = ?,
                    initialized_by = COALESCE(initialized_by, ?),
                    initialized_at = COALESCE(initialized_at, CURRENT_TIMESTAMP)
                WHERE id
                """.formatted(schema);
            try (var statement = statements.prepareStatement("TIME_ZONE_UPDATE", updateSql))
            {
                statement.setString(1, selected);
                statement.setObject(2, actor);
                if (statement.executeUpdate() != 1)
                {
                    throw new AppointmentUnavailable();
                }
            }
            return selected;
        });
    }

    /**
     * Locks the configured timezone singleton and returns its current value, including an unset value.
     * The lock is held by the caller's existing READ_COMMITTED tenant transaction.
     *
     * @return the locked timezone, or null before owner setup
     */
    String lockTimeZone()
    {
        return persistence.executeReadCommitted("TIME_ZONE_LOCK", statements -> readTimeZone(statements, true));
    }

    /**
     * Future appointment creation must obtain this lock before resolving wall times or locking a patient.
     * Holding it until commit prevents timezone correction racing the first persisted appointment.
     *
     * @return the locked configured timezone
     */
    String lockConfiguredTimeZone()
    {
        return persistence.executeReadCommitted("TIME_ZONE_LOCK", statements ->
        {
            String timeZone = readTimeZone(statements, true);
            if (timeZone == null)
            {
                throw new AppointmentSetupRequired();
            }
            return timeZone;
        });
    }

    /**
     * Locks the tenant/cabinet-scoped parent before any appointment row lock or write.
     * The caller decides whether archived patients are allowed for the operation.
     *
     * @param patientId the patient target, not proof of access
     * @return whether the locked patient is archived
     */
    boolean lockPatient(UUID patientId)
    {
        return persistence.execute("PATIENT_LOCK", statements ->
        {
            String schema = schema();
            String lockSql = """
                SELECT archived_at IS NOT NULL AS archived
                FROM %s.patients
                WHERE cabinet_id = ?
                    AND id = ?
                FOR KEY SHARE
                """.formatted(schema);
            try (var statement = statements.prepareStatement(lockSql))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                try (var rows = statement.executeQuery())
                {
                    if (!rows.next())
                    {
                        throw new AppointmentPatientNotFound();
                    }
                    boolean archived = rows.getBoolean("archived");
                    // Preserve appointment support for pre-document schemas; V19 adds the erasure journal.
                    try (var relation = statements.prepareStatement("PATIENT_ERASURE_CHECK",
                        "SELECT pg_catalog.to_regclass(?) IS NOT NULL"))
                    {
                        relation.setString(1, schema + ".patient_document_deletions");
                        try (var catalog = relation.executeQuery())
                        {
                            catalog.next();
                            if (!catalog.getBoolean(1))
                            {
                                return archived;
                            }
                        }
                    }
                    String pendingSql = """
                        SELECT EXISTS (
                            SELECT 1
                            FROM %s.patient_document_deletions
                            WHERE patient_id = ?
                                AND target_kind = 'PATIENT'
                                AND state <> 'COMPLETED'
                        )
                        """.formatted(schema);
                    try (var pending = statements.prepareStatement("PATIENT_ERASURE_CHECK", pendingSql))
                    {
                        pending.setObject(1, patientId);
                        try (var intents = pending.executeQuery())
                        {
                            intents.next();
                            if (intents.getBoolean(1))
                            {
                                throw new AppointmentConflict();
                            }
                        }
                    }
                    return archived;
                }
            }
        });
    }

    /**
     * Finds an appointment only when its patient belongs to the trusted cabinet.
     *
     * @param id the appointment identifier
     * @return the current row, or null for a missing or foreign appointment
     */
    AppointmentRow find(UUID id)
    {
        return findRow(id, null, false);
    }

    /**
     * Locks an appointment in the trusted cabinet and patient scope.
     * The caller must have already acquired the patient KEY SHARE lock.
     *
     * @param id the appointment identifier
     * @param patientId the already locked patient identifier
     * @return the locked row, or null for a missing or foreign appointment
     */
    AppointmentRow lock(UUID id, UUID patientId)
    {
        return findRow(id, patientId, true);
    }

    /**
     * Reads one stable, bounded page of complete appointment rows overlapping a civil day.
     *
     * @param day the cabinet-zone day boundaries
     * @param page the zero-based page
     * @param size the bounded page size, 1 through 100
     * @return ordered appointment rows, including cancelled history
     */
    List<AppointmentRow> findDay(AgendaTime.DayBoundaries day, int page, int size)
    {
        validateDayPage(day, page, size);
        return persistence.execute("DAY_READ", statements ->
        {
            if (day.isEmpty())
            {
                return List.of();
            }
            String sql = rowSelect(schema(),
                "p.cabinet_id = ? AND a.starts_at < ? AND a.ends_at > ?",
                "\nORDER BY a.starts_at ASC, a.id ASC\nLIMIT ? OFFSET ?");
            try (var statement = statements.prepareStatement(sql))
            {
                int index = 0;
                statement.setObject(++index, TenantContext.requireCabinetId());
                statement.setObject(++index, timestamp(day.dayEnd()));
                statement.setObject(++index, timestamp(day.dayStart()));
                statement.setInt(++index, size);
                statement.setLong(++index, (long) page * size);
                try (var rows = statement.executeQuery())
                {
                    List<AppointmentRow> appointments = new ArrayList<>();
                    while (rows.next())
                    {
                        appointments.add(readRow(rows));
                    }
                    return List.copyOf(appointments);
                }
            }
        });
    }

    /**
     * Counts appointment rows overlapping a non-skipped civil day in the trusted cabinet.
     *
     * @param day the cabinet-zone day boundaries
     * @return the matching appointment count
     */
    long countDay(AgendaTime.DayBoundaries day)
    {
        validateDay(day);
        return persistence.execute("DAY_COUNT", statements ->
        {
            if (day.isEmpty())
            {
                return 0L;
            }
            String schema = schema();
            String sql = """
                SELECT count(*) AS total
                FROM %s.appointments a
                JOIN %s.patients p ON p.id = a.patient_id
                WHERE p.cabinet_id = ?
                    AND a.starts_at < ?
                    AND a.ends_at > ?
                """.formatted(schema, schema);
            try (var statement = statements.prepareStatement(sql))
            {
                int index = 0;
                statement.setObject(++index, TenantContext.requireCabinetId());
                statement.setObject(++index, timestamp(day.dayEnd()));
                statement.setObject(++index, timestamp(day.dayStart()));
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    return rows.getLong("total");
                }
            }
        });
    }

    /**
     * Inserts an appointment row using only the columns writable by the runtime role.
     *
     * @param row the complete new appointment row
     */
    void insert(AppointmentRow row)
    {
        persistence.execute("APPOINTMENT_INSERT", statements ->
        {
            String schema = schema();
            String sql = """
                INSERT INTO %s.appointments (
                    id, patient_id, starts_at, ends_at, duration_minutes, status, reason, notes,
                    cancellation_reason, version, created_at, updated_at, created_by, updated_by
                )
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                FROM %s.patients p
                WHERE p.id = ?
                    AND p.cabinet_id = ?
                """.formatted(schema, schema);
            try (var statement = statements.prepareStatement(sql))
            {
                int index = bindInsert(statement, row);
                statement.setObject(++index, row.patientId());
                statement.setObject(++index, TenantContext.requireCabinetId());
                if (statement.executeUpdate() != 1)
                {
                    throw new AppointmentPatientNotFound();
                }
            }
            return null;
        });
    }

    /**
     * Updates mutable appointment fields only and uses optimistic version matching.
     * Patient identity and creation provenance are intentionally absent from this SQL.
     *
     * @param row the row containing the new mutable values and version
     * @param expectedVersion the version supplied by the caller
     */
    void update(AppointmentRow row, long expectedVersion)
    {
        persistence.execute("APPOINTMENT_UPDATE", statements ->
        {
            String schema = schema();
            String sql = """
                UPDATE %s.appointments AS a
                SET starts_at = ?,
                    ends_at = ?,
                    duration_minutes = ?,
                    status = ?,
                    reason = ?,
                    notes = ?,
                    cancellation_reason = ?,
                    version = ?,
                    updated_at = ?,
                    updated_by = ?
                FROM %s.patients AS p
                WHERE p.id = a.patient_id
                    AND p.cabinet_id = ?
                    AND a.id = ?
                    AND a.version = ?
                """.formatted(schema, schema);
            try (var statement = statements.prepareStatement(sql))
            {
                int index = 0;
                statement.setObject(++index, timestamp(row.startsAt()));
                statement.setObject(++index, timestamp(row.endsAt()));
                statement.setInt(++index, row.durationMinutes());
                statement.setString(++index, row.status().name());
                statement.setString(++index, row.reason());
                statement.setString(++index, row.notes());
                statement.setString(++index, row.cancellationReason());
                statement.setLong(++index, row.version());
                statement.setObject(++index, timestamp(row.updatedAt()));
                statement.setObject(++index, row.updatedBy());
                statement.setObject(++index, TenantContext.requireCabinetId());
                statement.setObject(++index, row.id());
                statement.setLong(++index, expectedVersion);
                if (statement.executeUpdate() != 1)
                {
                    throw new AppointmentStale();
                }
            }
            return null;
        });
    }

    /**
     * Reads the trusted cabinet projection, restricting the patient as well whenever an appointment is locked.
     *
     * @param id the appointment identifier
     * @param patientId the patient scope when locking, or null for an ordinary read
     * @param lock whether to lock the appointment row for update
     * @return the appointment projection, or null when it is outside the trusted scope
     */
    private AppointmentRow findRow(UUID id, UUID patientId, boolean lock)
    {
        return persistence.execute(lock ? "APPOINTMENT_LOCK" : "APPOINTMENT_READ", statements ->
        {
            String predicate = lock
                ? "p.cabinet_id = ? AND a.id = ? AND a.patient_id = ?"
                : "p.cabinet_id = ? AND a.id = ?";
            String suffix = lock ? "\nFOR UPDATE OF a" : "";
            try (var statement = statements.prepareStatement(rowSelect(schema(), predicate, suffix)))
            {
                int index = 0;
                statement.setObject(++index, TenantContext.requireCabinetId());
                statement.setObject(++index, id);
                if (lock)
                {
                    statement.setObject(++index, patientId);
                }
                try (var rows = statement.executeQuery())
                {
                    return rows.next() ? readRow(rows) : null;
                }
            }
        });
    }

    /**
     * Builds one fixed scalar projection with trusted schema and caller-selected predicates/order only.
     *
     * @param schema the trusted, quoted tenant schema
     * @param predicate the fixed query predicate and placeholders
     * @param suffix the fixed ordering, pagination or locking suffix
     * @return the fully qualified scalar row query
     */
    private static String rowSelect(String schema, String predicate, String suffix)
    {
        return """
            SELECT a.id AS appointment_id,
                a.patient_id AS patient_id,
                p.patient_number AS patient_number,
                p.legal_given_name AS first_name,
                p.legal_family_name AS family_name,
                (
                    SELECT contact.value_normalized
                    FROM %s.patient_contacts contact
                    WHERE contact.patient_id = p.id
                        AND contact.contact_type IN ('PHONE', 'MOBILE')
                        AND contact.is_current = true
                    ORDER BY contact.is_primary_for_type DESC NULLS LAST,
                        CASE WHEN contact.contact_type = 'PHONE' THEN 0 ELSE 1 END,
                        contact.created_at DESC,
                        contact.id DESC
                    LIMIT 1
                ) AS phone,
                a.starts_at AS starts_at,
                a.ends_at AS ends_at,
                a.duration_minutes AS duration_minutes,
                a.status AS status,
                a.reason AS reason,
                a.notes AS notes,
                a.cancellation_reason AS cancellation_reason,
                a.version AS version,
                a.created_at AS created_at,
                a.updated_at AS updated_at,
                a.created_by AS created_by,
                a.updated_by AS updated_by
            FROM %s.appointments a
            JOIN %s.patients p ON p.id = a.patient_id
            WHERE %s%s
            """.formatted(schema, schema, schema, predicate, suffix);
    }

    /**
     * Maps the fixed appointment projection without default-zone timestamp conversion.
     *
     * @param rows the current result-set row
     * @return the appointment projection
     * @throws SQLException if the row cannot be read
     */
    private static AppointmentRow readRow(ResultSet rows) throws SQLException
    {
        return new AppointmentRow(
            rows.getObject("appointment_id", UUID.class),
            rows.getObject("patient_id", UUID.class),
            rows.getString("patient_number"),
            rows.getString("first_name"),
            rows.getString("family_name"),
            rows.getString("phone"),
            instant(rows, "starts_at"),
            instant(rows, "ends_at"),
            rows.getInt("duration_minutes"),
            AppointmentStatus.valueOf(rows.getString("status")),
            rows.getString("reason"),
            rows.getString("notes"),
            rows.getString("cancellation_reason"),
            rows.getLong("version"),
            instant(rows, "created_at"),
            instant(rows, "updated_at"),
            rows.getObject("created_by", UUID.class),
            rows.getObject("updated_by", UUID.class));
    }

    /**
     * Converts a nullable PostgreSQL timestamptz column using the returned offset, never the JVM zone.
     *
     * @param rows the current result-set row
     * @param columnLabel the explicit SQL column alias
     * @return the timestamp instant, or null for SQL NULL
     * @throws SQLException if the value cannot be read
     */
    private static Instant instant(ResultSet rows, String columnLabel) throws SQLException
    {
        OffsetDateTime value = rows.getObject(columnLabel, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /**
     * Binds only persisted appointment columns; current patient demographics are never stored.
     *
     * @param statement the appointment insert statement
     * @param row the appointment values to bind
     * @return the final bound parameter index
     * @throws SQLException if a value cannot be bound
     */
    private static int bindInsert(PreparedStatement statement, AppointmentRow row) throws SQLException
    {
        int index = 0;
        statement.setObject(++index, row.id());
        statement.setObject(++index, row.patientId());
        statement.setObject(++index, timestamp(row.startsAt()));
        statement.setObject(++index, timestamp(row.endsAt()));
        statement.setInt(++index, row.durationMinutes());
        statement.setString(++index, row.status().name());
        statement.setString(++index, row.reason());
        statement.setString(++index, row.notes());
        statement.setString(++index, row.cancellationReason());
        statement.setLong(++index, row.version());
        statement.setObject(++index, timestamp(row.createdAt()));
        statement.setObject(++index, timestamp(row.updatedAt()));
        statement.setObject(++index, row.createdBy());
        statement.setObject(++index, row.updatedBy());
        return index;
    }

    /**
     * Converts an instant to an explicit UTC offset for PostgreSQL timestamptz binding.
     *
     * @param value the instant, or null
     * @return the UTC offset timestamp, or null when the input is null
     */
    private static OffsetDateTime timestamp(Instant value)
    {
        return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    /**
     * Enforces the shared zero-based page bounds for an appointment day.
     *
     * @param day the cabinet civil-day boundaries
     * @param page the zero-based page index
     * @param size the requested page size
     */
    private static void validateDayPage(AgendaTime.DayBoundaries day, int page, int size)
    {
        validateDay(day);
        if (page < 0 || size < 1 || size > 100)
        {
            throw new IllegalArgumentException("Agenda day and pagination must be valid");
        }
    }

    /**
     * Validates backend-computed boundaries while retaining empty skipped civil dates.
     *
     * @param day the cabinet civil-day boundaries
     */
    private static void validateDay(AgendaTime.DayBoundaries day)
    {
        if (day == null || day.dayStart() == null || day.dayEnd() == null
                || day.dayEnd().isBefore(day.dayStart()))
        {
            throw new IllegalArgumentException("Agenda day and pagination must be valid");
        }
    }

    private String readTimeZone(AppointmentPersistence.Statements statements, boolean lock) throws SQLException
    {
        String sql = """
            SELECT time_zone
            FROM %s.agenda_settings
            WHERE id%s
            """.formatted(schema(), lock ? "\nFOR UPDATE" : "");
        try (var statement = statements.prepareStatement(sql); var rows = statement.executeQuery())
        {
            if (!rows.next())
            {
                throw new AppointmentUnavailable();
            }
            return rows.getString("time_zone");
        }
    }

    private String schema()
    {
        return persistence.schema();
    }
}
