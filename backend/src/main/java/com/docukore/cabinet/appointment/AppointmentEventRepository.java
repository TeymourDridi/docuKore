package com.docukore.cabinet.appointment;

import com.docukore.tenant.TenantContext;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Append-only appointment lifecycle event persistence and history queries on the joined tenant session.
 */
@Repository
class AppointmentEventRepository
{
    /** Shared JDBC execution boundary on the already-enlisted tenant Hibernate session. */
    private final AppointmentPersistence persistence;

    AppointmentEventRepository(AppointmentPersistence persistence)
    {
        this.persistence = persistence;
    }

    /**
     * Inserts one append-only operational event when the appointment belongs to the trusted cabinet.
     *
     * @param event the event to persist
     */
    void insertEvent(AppointmentEvent event)
    {
        persistence.execute("HISTORY_INSERT", statements ->
        {
            String schema = schema();
            String sql = """
                INSERT INTO %s.appointment_events (
                    id, appointment_id, version, event_kind, actor_id, actor_role, occurred_at,
                    previous_starts_at, previous_ends_at, previous_status,
                    new_starts_at, new_ends_at, new_status, changed_fields
                )
                SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                FROM %s.appointments a
                JOIN %s.patients p ON p.id = a.patient_id
                WHERE a.id = ?
                    AND p.cabinet_id = ?
                """.formatted(schema, schema, schema);
            try (var statement = statements.prepareStatement(sql))
            {
                Array changedFields = statements.createArrayOf(
                    "text", event.changedFields().toArray(String[]::new));
                try
                {
                    int index = 0;
                    statement.setObject(++index, event.id());
                    statement.setObject(++index, event.appointmentId());
                    statement.setLong(++index, event.version());
                    statement.setString(++index, event.eventKind());
                    statement.setObject(++index, event.actorId());
                    statement.setString(++index, event.actorRole());
                    statement.setObject(++index, timestamp(event.occurredAt()));
                    setTimestamp(statement, ++index, event.previousStartsAt());
                    setTimestamp(statement, ++index, event.previousEndsAt());
                    setNullableStatus(statement, ++index, event.previousStatus());
                    statement.setObject(++index, timestamp(event.newStartsAt()));
                    statement.setObject(++index, timestamp(event.newEndsAt()));
                    statement.setString(++index, event.newStatus().name());
                    statement.setArray(++index, changedFields);
                    statement.setObject(++index, event.appointmentId());
                    statement.setObject(++index, TenantContext.requireCabinetId());
                    if (statement.executeUpdate() != 1)
                    {
                        throw new AppointmentUnavailable();
                    }
                } finally
                {
                    changedFields.free();
                }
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
    List<AppointmentEvent> history(UUID id, int page, int size)
    {
        if (page < 0 || size < 1 || size > 100)
        {
            throw new IllegalArgumentException("History pagination must be valid");
        }
        return persistence.execute("HISTORY_READ", statements ->
        {
            String sql = """
                %s
                WHERE p.cabinet_id = ?
                    AND e.appointment_id = ?
                ORDER BY e.version DESC
                LIMIT ? OFFSET ?
                """.formatted(eventSelect(schema()));
            try (var statement = statements.prepareStatement(sql))
            {
                int index = 0;
                statement.setObject(++index, TenantContext.requireCabinetId());
                statement.setObject(++index, id);
                statement.setInt(++index, size);
                statement.setLong(++index, (long) page * size);
                try (var rows = statement.executeQuery())
                {
                    List<AppointmentEvent> events = new ArrayList<>();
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
        return persistence.execute("HISTORY_COUNT", statements ->
        {
            String schema = schema();
            String sql = """
                SELECT count(*) AS total
                FROM %s.appointment_events e
                JOIN %s.appointments a ON a.id = e.appointment_id
                JOIN %s.patients p ON p.id = a.patient_id
                WHERE p.cabinet_id = ?
                    AND e.appointment_id = ?
                """.formatted(schema, schema, schema);
            try (var statement = statements.prepareStatement(sql))
            {
                int index = 0;
                statement.setObject(++index, TenantContext.requireCabinetId());
                statement.setObject(++index, id);
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    return rows.getLong("total");
                }
            }
        });
    }

    /**
     * Builds the fixed event projection through the trusted appointment and patient ownership chain.
     *
     * @param schema the trusted, quoted tenant schema
     * @return the fully qualified event query without a trailing newline
     */
    private static String eventSelect(String schema)
    {
        return """
            SELECT e.id AS event_id,
                e.appointment_id AS appointment_id,
                e.version AS version,
                e.event_kind AS event_kind,
                e.actor_id AS actor_id,
                e.actor_role AS actor_role,
                e.occurred_at AS occurred_at,
                e.previous_starts_at AS previous_starts_at,
                e.previous_ends_at AS previous_ends_at,
                e.previous_status AS previous_status,
                e.new_starts_at AS new_starts_at,
                e.new_ends_at AS new_ends_at,
                e.new_status AS new_status,
                e.changed_fields AS changed_fields
            FROM %s.appointment_events e
            JOIN %s.appointments a ON a.id = e.appointment_id
            JOIN %s.patients p ON p.id = a.patient_id
            """.formatted(schema, schema, schema).stripTrailing();
    }

    /**
     * Maps event metadata and prior-state fields without reading appointment free text.
     *
     * @param rows the current result-set row
     * @return the operational event projection
     * @throws SQLException if the row cannot be read
     */
    private static AppointmentEvent readEvent(ResultSet rows) throws SQLException
    {
        return new AppointmentEvent(
            rows.getObject("event_id", UUID.class),
            rows.getObject("appointment_id", UUID.class),
            rows.getLong("version"),
            rows.getString("event_kind"),
            rows.getObject("actor_id", UUID.class),
            rows.getString("actor_role"),
            instant(rows, "occurred_at"),
            instant(rows, "previous_starts_at"),
            instant(rows, "previous_ends_at"),
            nullableStatus(rows.getString("previous_status")),
            instant(rows, "new_starts_at"),
            instant(rows, "new_ends_at"),
            AppointmentStatus.valueOf(rows.getString("new_status")),
            readChangedFields(rows));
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
        Array array = rows.getArray("changed_fields");
        if (array == null)
        {
            return List.of();
        }
        try
        {
            Object[] values = (Object[]) array.getArray();
            if (values == null || values.length == 0)
            {
                return List.of();
            }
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

    private String schema()
    {
        return persistence.schema();
    }
}
