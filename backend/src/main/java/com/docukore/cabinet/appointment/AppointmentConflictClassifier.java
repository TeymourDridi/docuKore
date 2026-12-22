package com.docukore.cabinet.appointment;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Classifies PostgreSQL appointment interval exclusion violations without reflection or message parsing. */
final class AppointmentConflictClassifier
{
    /** PostgreSQL exclusion_violation SQLSTATE. */
    private static final String EXCLUSION_VIOLATION_STATE = "23P01";
    /** Tenant appointment GiST non-overlap constraint defined in Flyway V8. */
    private static final String OVERLAP_CONSTRAINT = "appointments_no_overlap";
    /** Tenant table owning the appointment interval exclusion constraint. */
    private static final String APPOINTMENTS_TABLE = "appointments";

    private AppointmentConflictClassifier()
    {
        // Stateless PostgreSQL error classifier only.
    }

    /**
     * Classifies only the exact appointment exclusion violation in a cycle-safe next-exception chain.
     *
     * @param failure the JDBC failure to inspect
     * @param expectedSchema the trusted tenant schema name
     * @return whether the named appointment overlap constraint was violated
     */
    static boolean isOverlapConflict(SQLException failure, String expectedSchema)
    {
        Set<SQLException> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        SQLException current = failure;
        while (current != null && visited.add(current))
        {
            if (isNamedOverlapViolation(current, expectedSchema))
            {
                return true;
            }
            current = current.getNextException();
        }
        return false;
    }

    /**
     * Checks one exception's PostgreSQL driver identity, SQLSTATE, and structured constraint metadata.
     *
     * @param failure the JDBC failure node to inspect
     * @param expectedSchema the trusted tenant schema name
     * @return whether this exception identifies the appointment overlap constraint
     */
    private static boolean isNamedOverlapViolation(SQLException failure, String expectedSchema)
    {
        if (!(failure instanceof PSQLException postgres)
            || !EXCLUSION_VIOLATION_STATE.equals(postgres.getSQLState()))
        {
            return false;
        }
        ServerErrorMessage server = postgres.getServerErrorMessage();
        if (server == null || !OVERLAP_CONSTRAINT.equals(server.getConstraint()))
        {
            return false;
        }
        String serverSchema = server.getSchema();
        String serverTable = server.getTable();
        return (serverSchema == null || serverSchema.equals(expectedSchema))
            && (serverTable == null || APPOINTMENTS_TABLE.equals(serverTable));
    }
}
