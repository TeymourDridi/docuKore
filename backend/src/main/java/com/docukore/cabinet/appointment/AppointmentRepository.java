package com.docukore.cabinet.appointment;

import org.springframework.security.access.AccessDeniedException;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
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

    /** Factory for the existing joined tenant entity manager, never a second connection. */
    private final EntityManagerFactory entityManagers;
    /** Resolves the authenticated actor; timezone provenance is never accepted from a client. */
    private final CurrentAccount currentAccount;
    /** Timezone setup/correction is OWNER-only, independently of ordinary READ_WRITE permission. */
    private final CabinetAuthorizationService authorization;

    AppointmentRepository(EntityManagerFactory entityManagers, CurrentAccount currentAccount,
            CabinetAuthorizationService authorization)
    {
        this.entityManagers = entityManagers;
        this.currentAccount = currentAccount;
        this.authorization = authorization;
    }

    void requireReady()
    {
        inTransaction("READINESS", READY, connection ->
        {
            try (var statement = connection.prepareStatement(READY))
            {
                statement.setString(1, TenantContext.getSchemaName());
                statement.setString(2, TenantContext.getSchemaName());
                try (var rows = statement.executeQuery())
                {
                    if (!rows.next() || !rows.getBoolean(1))
                    {
                        throw new Unavailable();
                    }
                }
            }
            return null;
        });
    }

    String timeZone()
    {
        return inTransaction("TIME_ZONE_READ", null, connection -> readTimeZone(connection, false));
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
        return inTransaction(connection ->
        {
            requireReadCommitted(connection);
            String existing = readTimeZone(connection, true);
            if (selected.equals(existing))
            {
                return existing;
            }
            try (var statement = connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM "
                    + schema() + ".appointments)"))
            {
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    if (rows.getBoolean(1))
                    {
                        throw new TimeZoneLocked();
                    }
                }
            }
            try (var statement = connection.prepareStatement("UPDATE " + schema() + ".agenda_settings"
                    + " SET time_zone = ?, initialized_by = COALESCE(initialized_by, ?),"
                    + " initialized_at = COALESCE(initialized_at, CURRENT_TIMESTAMP) WHERE id"))
            {
                statement.setString(1, selected);
                statement.setObject(2, actor);
                if (statement.executeUpdate() != 1)
                {
                    throw new Unavailable();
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
        return inTransaction(connection ->
        {
            requireReadCommitted(connection);
            return readTimeZone(connection, true);
        });
    }

    /**
     * Future appointment creation must obtain this lock before resolving wall times or locking a patient.
     * Holding it until commit prevents timezone correction racing the first persisted appointment.
     *
     * @return the locked configured timezone
     */
    String lockConfiguredTimeZone()
    {
        return inTransaction(connection ->
        {
            requireReadCommitted(connection);
            String timeZone = readTimeZone(connection, true);
            if (timeZone == null)
            {
                throw new SetupRequired();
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
        return inTransaction(connection ->
        {
            try (var statement = connection.prepareStatement("SELECT archived_at IS NOT NULL FROM " + schema()
                    + ".patients WHERE cabinet_id = ? AND id = ? FOR KEY SHARE"))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                try (var rows = statement.executeQuery())
                {
                    if (!rows.next())
                    {
                        throw new PatientNotFound();
                    }
                    boolean archived = rows.getBoolean(1);
                    // Preserve appointment support for pre-document schemas; V19 adds the erasure journal.
                    try (var relation = connection.prepareStatement("SELECT pg_catalog.to_regclass(?) IS NOT NULL"))
                    {
                        relation.setString(1, schema() + ".patient_document_deletions");
                        try (var catalog = relation.executeQuery())
                        {
                            catalog.next();
                            if (!catalog.getBoolean(1))
                            {
                                return archived;
                            }
                        }
                    }
                    try (var pending = connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM " + schema()
                        + ".patient_document_deletions WHERE patient_id = ? AND target_kind = 'PATIENT'"
                        + " AND state <> 'COMPLETED')"))
                    {
                        pending.setObject(1, patientId);
                        try (var intents = pending.executeQuery())
                        {
                            intents.next();
                            if (intents.getBoolean(1))
                            {
                                throw new Conflict();
                            }
                        }
                    }
                    return archived;
                }
            }
        });
    }

    /**
     * Reads a bounded stable page of identifiers overlapping the backend-computed civil day.
     * A skipped civil date is empty, not a point against which cross-midnight intervals can match.
     *
     * @param day the cabinet-zone day boundaries
     * @param page the zero-based page
     * @param size the bounded page size, 1 through 100
     * @return ordered appointment identifiers, including cancelled history
     */
    List<UUID> findDayIds(AgendaTime.DayBoundaries day, int page, int size)
    {
        if (day == null || day.dayStart() == null || day.dayEnd() == null
                || day.dayEnd().isBefore(day.dayStart()) || page < 0 || size < 1 || size > 100)
        {
            throw new IllegalArgumentException("Agenda day and pagination must be valid");
        }
        return inTransaction(connection ->
        {
            if (day.isEmpty())
            {
                return List.of();
            }
            String sql = "SELECT a.id FROM " + schema() + ".appointments a JOIN " + schema()
                + ".patients p ON p.id = a.patient_id WHERE p.cabinet_id = ?"
                + " AND a.starts_at < ? AND a.ends_at > ? ORDER BY a.starts_at, a.id LIMIT ? OFFSET ?";
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, OffsetDateTime.ofInstant(day.dayEnd(), ZoneOffset.UTC));
                statement.setObject(3, OffsetDateTime.ofInstant(day.dayStart(), ZoneOffset.UTC));
                statement.setInt(4, size);
                statement.setLong(5, (long) page * size);
                try (var rows = statement.executeQuery())
                {
                    List<UUID> ids = new ArrayList<>();
                    while (rows.next())
                    {
                        ids.add(rows.getObject(1, UUID.class));
                    }
                    return List.copyOf(ids);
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
    Row find(UUID id)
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
    Row lock(UUID id, UUID patientId)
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
    List<Row> findDay(AgendaTime.DayBoundaries day, int page, int size)
    {
        validateDayPage(day, page, size);
        return inTransaction(connection ->
        {
            if (day.isEmpty())
            {
                return List.of();
            }
            String sql = rowSelect(schema(), "p.cabinet_id = ? AND a.starts_at < ? AND a.ends_at > ?",
                " ORDER BY a.starts_at ASC, a.id ASC LIMIT ? OFFSET ?");
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, OffsetDateTime.ofInstant(day.dayEnd(), ZoneOffset.UTC));
                statement.setObject(3, OffsetDateTime.ofInstant(day.dayStart(), ZoneOffset.UTC));
                statement.setInt(4, size);
                statement.setLong(5, (long) page * size);
                try (var rows = statement.executeQuery())
                {
                    List<Row> appointments = new ArrayList<>();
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
        return inTransaction(connection ->
        {
            if (day.isEmpty())
            {
                return 0L;
            }
            String sql = "SELECT count(*) FROM " + schema() + ".appointments a JOIN " + schema()
                + ".patients p ON p.id = a.patient_id WHERE p.cabinet_id = ?"
                + " AND a.starts_at < ? AND a.ends_at > ?";
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, OffsetDateTime.ofInstant(day.dayEnd(), ZoneOffset.UTC));
                statement.setObject(3, OffsetDateTime.ofInstant(day.dayStart(), ZoneOffset.UTC));
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        });
    }

    /**
     * Inserts an appointment row using only the columns writable by the runtime role.
     *
     * @param row the complete new appointment row
     */
    void insert(Row row)
    {
        String sql = "INSERT INTO " + schema() + ".appointments (id, patient_id, starts_at, ends_at,"
            + " duration_minutes, status, reason, notes, cancellation_reason, version, created_at, updated_at,"
            + " created_by, updated_by) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ? FROM "
            + schema() + ".patients p WHERE p.id = ? AND p.cabinet_id = ?";
        inTransaction("APPOINTMENT_INSERT", sql, connection ->
        {
            try (var statement = connection.prepareStatement(sql))
            {
                bindInsert(statement, row);
                statement.setObject(15, row.patientId());
                statement.setObject(16, TenantContext.requireCabinetId());
                if (statement.executeUpdate() != 1)
                {
                    throw new PatientNotFound();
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
    void update(Row row, long expectedVersion)
    {
        String sql = "UPDATE " + schema() + ".appointments AS a SET starts_at = ?, ends_at = ?,"
            + " duration_minutes = ?, status = ?, reason = ?, notes = ?, cancellation_reason = ?, version = ?,"
            + " updated_at = ?, updated_by = ? FROM " + schema() + ".patients AS p"
            + " WHERE p.id = a.patient_id AND p.cabinet_id = ? AND a.id = ? AND a.version = ?";
        inTransaction("APPOINTMENT_UPDATE", sql, connection ->
        {
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, timestamp(row.startsAt()));
                statement.setObject(2, timestamp(row.endsAt()));
                statement.setInt(3, row.durationMinutes());
                statement.setString(4, row.status().name());
                statement.setString(5, row.reason());
                statement.setString(6, row.notes());
                statement.setString(7, row.cancellationReason());
                statement.setLong(8, row.version());
                statement.setObject(9, timestamp(row.updatedAt()));
                statement.setObject(10, row.updatedBy());
                statement.setObject(11, TenantContext.requireCabinetId());
                statement.setObject(12, row.id());
                statement.setLong(13, expectedVersion);
                if (statement.executeUpdate() != 1)
                {
                    throw new Stale();
                }
            }
            return null;
        });
    }

    /**
     * Inserts one append-only operational event.
     *
     * @param event the event to persist
     */
    void insertEvent(Event event)
    {
        String sql = "INSERT INTO " + schema() + ".appointment_events (id, appointment_id, version,"
            + " event_kind, actor_id, actor_role, occurred_at, previous_starts_at, previous_ends_at,"
            + " previous_status, new_starts_at, new_ends_at, new_status, changed_fields)"
            + " SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ? FROM " + schema()
            + ".appointments a JOIN " + schema() + ".patients p ON p.id = a.patient_id"
            + " WHERE a.id = ? AND p.cabinet_id = ?";
        inTransaction("HISTORY_INSERT", sql, connection ->
        {
            var changedFields = connection.createArrayOf("text", event.changedFields().toArray(String[]::new));
            try
            {
                try (var statement = connection.prepareStatement(sql))
                {
                    statement.setObject(1, event.id());
                    statement.setObject(2, event.appointmentId());
                    statement.setLong(3, event.version());
                    statement.setString(4, event.eventKind());
                    statement.setObject(5, event.actorId());
                    statement.setString(6, event.actorRole());
                    statement.setObject(7, timestamp(event.occurredAt()));
                    setTimestamp(statement, 8, event.previousStartsAt());
                    setTimestamp(statement, 9, event.previousEndsAt());
                    setNullableStatus(statement, 10, event.previousStatus());
                    statement.setObject(11, timestamp(event.newStartsAt()));
                    statement.setObject(12, timestamp(event.newEndsAt()));
                    statement.setString(13, event.newStatus().name());
                    statement.setArray(14, changedFields);
                    statement.setObject(15, event.appointmentId());
                    statement.setObject(16, TenantContext.requireCabinetId());
                    if (statement.executeUpdate() != 1)
                    {
                        throw new Unavailable();
                    }
                }
            } finally
            {
                changedFields.free();
            }
            return null;
        });
    }

    /**
     * Reads append-only history in deterministic newest-version-first order.
     *
     * @param id the appointment identifier
     * @param page the zero-based page
     * @param size the bounded page size, 1 through 100
     * @return history for an appointment in the trusted cabinet
     */
    List<Event> history(UUID id, int page, int size)
    {
        if (page < 0 || size < 1 || size > 100)
        {
            throw new IllegalArgumentException("History pagination must be valid");
        }
        return inTransaction(connection ->
        {
            String sql = eventSelect(schema()) + " WHERE p.cabinet_id = ? AND e.appointment_id = ?"
                + " ORDER BY e.version DESC LIMIT ? OFFSET ?";
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, id);
                statement.setInt(3, size);
                statement.setLong(4, (long) page * size);
                try (var rows = statement.executeQuery())
                {
                    List<Event> events = new ArrayList<>();
                    while (rows.next())
                    {
                        events.add(readEvent(rows));
                    }
                    return List.copyOf(events);
                }
            }
        });
    }

    /**
     * Counts history only through an appointment belonging to the trusted cabinet.
     *
     * @param id the appointment identifier
     * @return the history count, or zero for a missing or foreign appointment
     */
    long countHistory(UUID id)
    {
        return inTransaction(connection ->
        {
            String sql = "SELECT count(*) FROM " + schema() + ".appointment_events e JOIN " + schema()
                + ".appointments a ON a.id = e.appointment_id JOIN " + schema()
                + ".patients p ON p.id = a.patient_id WHERE p.cabinet_id = ? AND e.appointment_id = ?";
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, id);
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    return rows.getLong(1);
                }
            }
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
    private Row findRow(UUID id, UUID patientId, boolean lock)
    {
        return inTransaction(connection ->
        {
            String predicate = "p.cabinet_id = ? AND a.id = ?";
            if (lock)
            {
                predicate += " AND a.patient_id = ?";
            }
            String suffix = lock ? " FOR UPDATE OF a" : "";
            try (var statement = connection.prepareStatement(rowSelect(schema(), predicate, suffix)))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, id);
                if (lock)
                {
                    statement.setObject(3, patientId);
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
            SELECT a.id, a.patient_id, p.patient_number, p.legal_given_name, p.legal_family_name,
                (SELECT contact.value_normalized FROM %s.patient_contacts contact
                 WHERE contact.patient_id = p.id AND contact.contact_type IN ('PHONE', 'MOBILE')
                     AND contact.is_current = true
                 ORDER BY contact.is_primary_for_type DESC NULLS LAST,
                     CASE WHEN contact.contact_type = 'PHONE' THEN 0 ELSE 1 END,
                     contact.created_at DESC, contact.id DESC LIMIT 1),
                a.starts_at, a.ends_at, a.duration_minutes, a.status, a.reason, a.notes,
                a.cancellation_reason, a.version, a.created_at, a.updated_at, a.created_by, a.updated_by
            FROM %s.appointments a JOIN %s.patients p ON p.id = a.patient_id
            WHERE %s%s
            """.formatted(schema, schema, schema, predicate, suffix);
    }

    /**
     * Builds the fixed event projection through the trusted appointment and patient ownership chain.
     *
     * @param schema the trusted, quoted tenant schema
     * @return the fully qualified event query
     */
    private static String eventSelect(String schema)
    {
        return """
            SELECT e.id, e.appointment_id, e.version, e.event_kind, e.actor_id, e.actor_role, e.occurred_at,
                e.previous_starts_at, e.previous_ends_at, e.previous_status, e.new_starts_at, e.new_ends_at,
                e.new_status, e.changed_fields
            FROM %s.appointment_events e
            JOIN %s.appointments a ON a.id = e.appointment_id
            JOIN %s.patients p ON p.id = a.patient_id
            """.formatted(schema, schema, schema);
    }

    /**
     * Maps the fixed appointment projection without default-zone timestamp conversion.
     *
     * @param rows the current result-set row
     * @return the appointment projection
     * @throws SQLException if the row cannot be read
     */
    private static Row readRow(ResultSet rows) throws SQLException
    {
        return new Row(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class), rows.getString(3),
            rows.getString(4), rows.getString(5), rows.getString(6), instant(rows, 7), instant(rows, 8),
            rows.getInt(9), AppointmentStatus.valueOf(rows.getString(10)), rows.getString(11), rows.getString(12),
            rows.getString(13), rows.getLong(14), instant(rows, 15), instant(rows, 16),
            rows.getObject(17, UUID.class), rows.getObject(18, UUID.class));
    }

    /**
     * Maps event metadata and prior-state fields without reading appointment free text.
     *
     * @param rows the current result-set row
     * @return the operational event projection
     * @throws SQLException if the row cannot be read
     */
    private static Event readEvent(ResultSet rows) throws SQLException
    {
        return new Event(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class), rows.getLong(3),
            rows.getString(4), rows.getObject(5, UUID.class), rows.getString(6), instant(rows, 7),
            instant(rows, 8), instant(rows, 9), nullableStatus(rows.getString(10)), instant(rows, 11),
            instant(rows, 12), AppointmentStatus.valueOf(rows.getString(13)), readChangedFields(rows));
    }

    /**
     * Copies the text-array field names and releases the JDBC array resource.
     *
     * @param rows the current event result-set row
     * @return immutable changed-field names
     * @throws SQLException if the array cannot be read or freed
     */
    private static List<String> readChangedFields(ResultSet rows) throws SQLException
    {
        var array = rows.getArray(14);
        if (array == null)
        {
            return List.of();
        }
        try
        {
            Object[] values = (Object[]) array.getArray();
            List<String> changedFields = new ArrayList<>(values.length);
            for (Object value : values)
            {
                changedFields.add((String) value);
            }
            return List.copyOf(changedFields);
        } finally
        {
            array.free();
        }
    }

    /**
     * Converts a nullable PostgreSQL timestamptz column using the returned offset, never the JVM zone.
     *
     * @param rows the current result-set row
     * @param index the one-based timestamp column index
     * @return the timestamp instant, or null for SQL NULL
     * @throws SQLException if the value cannot be read
     */
    private static Instant instant(ResultSet rows, int index) throws SQLException
    {
        OffsetDateTime value = rows.getObject(index, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /**
     * Converts a nullable event status without inventing a creation predecessor.
     *
     * @param value the persisted status text, or null for a creation event
     * @return the status, or null when no previous status exists
     */
    private static AppointmentStatus nullableStatus(String value)
    {
        return value == null ? null : AppointmentStatus.valueOf(value);
    }

    /**
     * Binds only persisted appointment columns; current patient demographics are never stored.
     *
     * @param statement the appointment insert statement
     * @param row the appointment values to bind
     * @throws SQLException if a value cannot be bound
     */
    private static void bindInsert(PreparedStatement statement, Row row) throws SQLException
    {
        statement.setObject(1, row.id());
        statement.setObject(2, row.patientId());
        statement.setObject(3, timestamp(row.startsAt()));
        statement.setObject(4, timestamp(row.endsAt()));
        statement.setInt(5, row.durationMinutes());
        statement.setString(6, row.status().name());
        statement.setString(7, row.reason());
        statement.setString(8, row.notes());
        statement.setString(9, row.cancellationReason());
        statement.setLong(10, row.version());
        statement.setObject(11, timestamp(row.createdAt()));
        statement.setObject(12, timestamp(row.updatedAt()));
        statement.setObject(13, row.createdBy());
        statement.setObject(14, row.updatedBy());
    }

    /**
     * Binds an event predecessor timestamp with an explicit JDBC null type for creation events.
     *
     * @param statement the event insert statement
     * @param index the one-based timestamp parameter index
     * @param value the instant to bind, or null for a creation event
     * @throws SQLException if the value cannot be bound
     */
    private static void setTimestamp(PreparedStatement statement, int index, Instant value) throws SQLException
    {
        OffsetDateTime timestamp = timestamp(value);
        if (timestamp == null)
        {
            statement.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        } else
        {
            statement.setObject(index, timestamp);
        }
    }

    /**
     * Binds the nullable previous status used only by creation events.
     *
     * @param statement the event insert statement
     * @param index the one-based status parameter index
     * @param value the prior status, or null for a creation event
     * @throws SQLException if the value cannot be bound
     */
    private static void setNullableStatus(PreparedStatement statement, int index, AppointmentStatus value)
        throws SQLException
    {
        statement.setString(index, value == null ? null : value.name());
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

    private String readTimeZone(Connection connection, boolean lock) throws SQLException
    {
        String sql = "SELECT time_zone FROM " + schema() + ".agenda_settings WHERE id" + (lock ? " FOR UPDATE" : "");
        try (var statement = connection.prepareStatement(sql); var rows = statement.executeQuery())
        {
            if (!rows.next())
            {
                throw new Unavailable();
            }
            return rows.getString(1);
        }
    }

    private static void requireReadCommitted(Connection connection) throws SQLException
    {
        if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)
        {
            throw new IllegalStateException("Agenda writes require read-committed isolation");
        }
    }

    private static String schema()
    {
        return '"' + TenantContext.getSchemaName() + '"';
    }

    private <T> T inTransaction(ReturningWork<T> work)
    {
        return inTransaction("APPOINTMENT_QUERY", null, work);
    }

    private <T> T inTransaction(String stage, String sql, ReturningWork<T> work)
    {
        TenantContext.requireCabinetId();
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Appointment persistence requires a tenant transaction");
        }
        return manager.unwrap(Session.class).doReturningWork(connection ->
        {
            try
            {
                return work.execute(connection);
            } catch (SQLException failure)
            {
                // Keep the driver failure out of Hibernate's SQLException conversion and ordinary warning logger.
                boolean overlap = isOverlapConflict(failure);
                AppointmentWriteDiagnostics.jdbcFailed(stage, sql, failure, overlap);
                if (overlap)
                {
                    throw new Conflict(failure);
                }
                throw new Unavailable(failure);
            }
        });
    }

    /**
     * Classifies only the exact exclusion violation in a cycle-safe next-exception chain.
     *
     * @param failure the JDBC failure to inspect
     * @return whether the named appointment overlap constraint was violated
     */
    private static boolean isOverlapConflict(SQLException failure)
    {
        Set<SQLException> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        SQLException current = failure;
        while (current != null && visited.add(current))
        {
            if (isNamedOverlapViolation(current))
            {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }

    /**
     * Checks one exception's driver identity, SQLSTATE, and structured constraint metadata.
     *
     * @param failure the JDBC failure to inspect
     * @return whether this exception identifies the appointment overlap constraint
     */
    private static boolean isNamedOverlapViolation(SQLException failure)
    {
        if (!"org.postgresql.util.PSQLException".equals(failure.getClass().getName())
                || !"23P01".equals(failure.getSQLState()))
        {
            return false;
        }
        try
        {
            Object server = failure.getClass().getMethod("getServerErrorMessage").invoke(failure);
            if (server == null || !"appointments_no_overlap".equals(readServerField(server, "getConstraint")))
            {
                return false;
            }
            Object serverSchema = readServerField(server, "getSchema");
            Object serverTable = readServerField(server, "getTable");
            String schema = TenantContext.getSchemaName();
            return (serverSchema == null || schema.equals(serverSchema))
                    && (serverTable == null || "appointments".equals(serverTable));
        } catch (ReflectiveOperationException | SecurityException failureToReadMetadata)
        {
            return false;
        }
    }

    /**
     * Reads only named non-message PostgreSQL error metadata; callers fail closed on reflection errors.
     *
     * @param server structured PostgreSQL server-error metadata
     * @param method the metadata accessor name
     * @return the selected metadata value
     * @throws ReflectiveOperationException if the accessor cannot be invoked
     */
    private static Object readServerField(Object server, String method) throws ReflectiveOperationException
    {
        return server.getClass().getMethod(method).invoke(server);
    }

    /** A write violated the trusted appointment interval exclusion constraint. */
    static final class Conflict extends RuntimeException
    {
        Conflict()
        {
        }

        Conflict(SQLException failure)
        {
            super("Appointment interval conflict", failure);
        }
    }

    /** The appointment version no longer matches the caller's expected version. */
    static final class Stale extends RuntimeException
    {
    }

    /** The tenant has not been upgraded or appointment persistence is unavailable. */
    static final class Unavailable extends RuntimeException
    {
        Unavailable()
        {
        }

        Unavailable(SQLException failure)
        {
            super("Appointment persistence is unavailable", failure);
        }
    }

    /** A persisted appointment permanently locks the selected timezone, including cancelled appointments. */
    static final class TimeZoneLocked extends RuntimeException
    {
    }

    /** An owner must explicitly select a timezone before appointment times can be resolved. */
    static final class SetupRequired extends RuntimeException
    {
    }

    /** Unknown and foreign patient targets are intentionally indistinguishable. */
    static final class PatientNotFound extends RuntimeException
    {
    }

    /**
     * Complete appointment projection joined to current patient identity and contact data.
     *
     * @param id appointment identifier
     * @param patientId immutable patient identifier
     * @param patientNumber current patient number
     * @param firstName current legal given name
     * @param familyName current legal family name
     * @param phone current normalized phone or null
     * @param startsAt inclusive appointment start
     * @param endsAt exclusive appointment end
     * @param durationMinutes elapsed appointment duration
     * @param status persisted appointment status
     * @param reason optional appointment reason
     * @param notes optional appointment notes
     * @param cancellationReason optional cancellation reason
     * @param version optimistic-lock version
     * @param createdAt appointment creation timestamp
     * @param updatedAt latest appointment update timestamp
     * @param createdBy creating actor identifier
     * @param updatedBy latest updating actor identifier
     */
    record Row(UUID id, UUID patientId, String patientNumber, String firstName, String familyName, String phone,
            Instant startsAt, Instant endsAt, int durationMinutes, AppointmentStatus status, String reason,
            String notes, String cancellationReason, long version, Instant createdAt, Instant updatedAt,
            UUID createdBy, UUID updatedBy)
    {
    }

    /**
     * Append-only appointment lifecycle event projection.
     *
     * @param id event identifier
     * @param appointmentId appointment identifier
     * @param version appointment version represented by this event
     * @param eventKind allowlisted lifecycle event kind
     * @param actorId authenticated actor identifier
     * @param actorRole authenticated actor role
     * @param occurredAt event timestamp
     * @param previousStartsAt previous appointment start, or null for creation
     * @param previousEndsAt previous appointment end, or null for creation
     * @param previousStatus previous status, or null for creation
     * @param newStartsAt resulting appointment start
     * @param newEndsAt resulting appointment end
     * @param newStatus resulting appointment status
     * @param changedFields allowlisted changed appointment field names
     */
    record Event(UUID id, UUID appointmentId, long version, String eventKind, UUID actorId, String actorRole,
            Instant occurredAt, Instant previousStartsAt, Instant previousEndsAt, AppointmentStatus previousStatus,
            Instant newStartsAt, Instant newEndsAt, AppointmentStatus newStatus, List<String> changedFields)
    {
        Event
        {
            changedFields = List.copyOf(changedFields);
        }
    }
}
