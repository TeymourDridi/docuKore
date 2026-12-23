package com.docukore.cabinet.appointment;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.access.Permission;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.TenantContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;

import java.sql.SQLException;
import java.util.UUID;

/**
 * Agenda readiness and singleton timezone configuration persistence on the joined tenant session.
 */
@Repository
class AgendaSettingsRepository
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

    AgendaSettingsRepository(AppointmentPersistence persistence, CurrentAccount currentAccount,
            CabinetAuthorizationService authorization)
    {
        this.persistence = persistence;
        this.currentAccount = currentAccount;
        this.authorization = authorization;
    }

    /**
     * Verifies required agenda tables, runtime privileges and validated constraints fail-closed.
     */
    void requireReady()
    {
        persistence.execute("READINESS", statements ->
        {
            try (var statement = statements.prepareStatement(READY))
            {
                String schemaName = TenantContext.getSchemaName();
                statement.setString(1, schemaName);
                statement.setString(2, schemaName);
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

    /**
     * Reads the current cabinet timezone without acquiring a row lock.
     *
     * @return the configured timezone, or null before owner setup
     */
    String timeZone()
    {
        return persistence.execute("TIME_ZONE_READ", statements -> readTimeZone(statements, false));
    }

    /**
     * Serializes first setup and corrections with all future appointment insertions using one singleton lock.
     * Initial actor/time remain the provenance of the original selection, even after a pre-booking correction.
     * Authorization is checked before waiting on the lock and revalidated immediately after acquiring the lock.
     * This method must be called inside the trusted gateway and a READ_COMMITTED tenant transaction.
     *
     * @param timeZone the explicit supported region or UTC
     * @return the previous and selected cabinet timezone values
     */
    TimeZoneChange setTimeZone(String timeZone)
    {
        UUID cabinet = TenantContext.requireCabinetId();
        UUID actor = requireAuthorizedOwner(cabinet);
        String selected = AgendaTime.requireTimeZone(timeZone).getId();
        return persistence.executeReadCommitted("TIME_ZONE_LOCK", statements ->
        {
            String previous = readTimeZone(statements, true);
            UUID verifiedActor = requireAuthorizedOwner(cabinet);
            if (selected.equals(previous))
            {
                return new TimeZoneChange(previous, previous);
            }
            String schema = persistence.schema();
            String checkSql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM %s.appointments
                )
                """.formatted(schema);
            try (var statement = statements.prepareStatement("TIME_ZONE_LOCK_CHECK", checkSql);
                 var rows = statement.executeQuery())
            {
                rows.next();
                if (rows.getBoolean(1))
                {
                    throw new AppointmentTimeZoneLocked();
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
                statement.setObject(2, verifiedActor);
                if (statement.executeUpdate() != 1)
                {
                    throw new AppointmentUnavailable();
                }
            }
            return new TimeZoneChange(previous, selected);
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

    private UUID requireAuthorizedOwner(UUID cabinet)
    {
        UUID actor = currentAccount.requireId();
        if (!authorization.requireSoleAvailableCabinet(actor).equals(cabinet)
                || !authorization.isOwner(cabinet, actor)
                || !authorization.hasPermission(cabinet, actor, Permission.READ_WRITE))
        {
            throw new AccessDeniedException("Agenda timezone setup is denied");
        }
        return actor;
    }

    private String readTimeZone(AppointmentPersistence.Statements statements, boolean lock) throws SQLException
    {
        String sql = """
            SELECT time_zone
            FROM %s.agenda_settings
            WHERE id%s
            """.formatted(persistence.schema(), lock ? "\nFOR UPDATE" : "");
        try (var statement = statements.prepareStatement(sql); var rows = statement.executeQuery())
        {
            if (!rows.next())
            {
                throw new AppointmentUnavailable();
            }
            return rows.getString("time_zone");
        }
    }

    /**
     * Outcome of a serialized cabinet timezone selection under the singleton row lock.
     *
     * @param previous the timezone configured before the mutation, or null before initial setup
     * @param selected the timezone persisted after the operation
     */
    record TimeZoneChange(String previous, String selected)
    {
        boolean changed()
        {
            return !selected.equals(previous);
        }
    }
}
