package com.docukore.cabinet.appointment;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for strict PostgreSQL appointment overlap exclusion classification. */
class AppointmentConflictClassifierTest
{
    /** Fictional tenant schema used across classification assertions. */
    private static final String TENANT_SCHEMA = "tenant_fictional_cabinet";

    @Test
    void classifiesValidOverlapExclusionWithMatchingSchemaAndTable()
    {
        PSQLException overlap = postgresError("23P01", TENANT_SCHEMA, "appointments", "appointments_no_overlap");

        assertTrue(AppointmentConflictClassifier.isOverlapConflict(overlap, TENANT_SCHEMA));
    }

    @Test
    void classifiesValidOverlapExclusionWhenServerOmitsSchemaOrTable()
    {
        PSQLException withoutSchemaOrTable = postgresError("23P01", null, null, "appointments_no_overlap");

        assertTrue(AppointmentConflictClassifier.isOverlapConflict(withoutSchemaOrTable, TENANT_SCHEMA));
    }

    @Test
    void rejectsWrongConstraintNameEvenWithExclusionSqlState()
    {
        PSQLException wrongConstraint = postgresError("23P01", TENANT_SCHEMA, "appointments",
            "other_exclusion_constraint");

        assertFalse(AppointmentConflictClassifier.isOverlapConflict(wrongConstraint, TENANT_SCHEMA));
    }

    @Test
    void rejectsWrongSchemaEvenWithMatchingConstraintAndTable()
    {
        PSQLException wrongSchema = postgresError("23P01", "tenant_other_cabinet", "appointments",
            "appointments_no_overlap");

        assertFalse(AppointmentConflictClassifier.isOverlapConflict(wrongSchema, TENANT_SCHEMA));
    }

    @Test
    void rejectsWrongTableEvenWithMatchingConstraintAndSchema()
    {
        PSQLException wrongTable = postgresError("23P01", TENANT_SCHEMA, "appointment_events",
            "appointments_no_overlap");

        assertFalse(AppointmentConflictClassifier.isOverlapConflict(wrongTable, TENANT_SCHEMA));
    }

    @Test
    void rejectsNonPostgreSqlExceptionWithExclusionSqlState()
    {
        SQLException generic = new SQLException("conflicting key value violates exclusion constraint "
            + "\"appointments_no_overlap\"", "23P01");

        assertFalse(AppointmentConflictClassifier.isOverlapConflict(generic, TENANT_SCHEMA));
    }

    @Test
    void detectsOverlapNestedInsideNextExceptionChain()
    {
        SQLException batchWrapper = new SQLException("Batch entry 0 failed", "23000");
        SQLException intermediate = new SQLException("Statement failed", "23000");
        PSQLException overlap = postgresError("23P01", TENANT_SCHEMA, "appointments", "appointments_no_overlap");
        batchWrapper.setNextException(intermediate);
        intermediate.setNextException(overlap);

        assertTrue(AppointmentConflictClassifier.isOverlapConflict(batchWrapper, TENANT_SCHEMA));
    }

    @Test
    void terminatesSafelyOnCyclicNextExceptionChain()
    {
        SQLException first = new SQLException("First failure", "23514");
        SQLException second = new SQLException("Second failure", "23514");
        first.setNextException(second);
        second.setNextException(first);

        assertFalse(AppointmentConflictClassifier.isOverlapConflict(first, TENANT_SCHEMA));
    }

    @Test
    void rejectsNonOverlapPostgreSqlFailuresAndMissingServerMetadata()
    {
        PSQLException checkViolation = postgresError("23514", TENANT_SCHEMA, "appointments",
            "appointments_duration_valid");
        PSQLException checkMisnamedAsOverlap = postgresError("23514", TENANT_SCHEMA, "appointments",
            "appointments_no_overlap");
        PSQLException withoutServerMessage = new PSQLException("Driver failure without server metadata",
            PSQLState.COMMUNICATION_ERROR);

        assertFalse(AppointmentConflictClassifier.isOverlapConflict(checkViolation, TENANT_SCHEMA));
        assertFalse(AppointmentConflictClassifier.isOverlapConflict(checkMisnamedAsOverlap, TENANT_SCHEMA));
        assertFalse(AppointmentConflictClassifier.isOverlapConflict(withoutServerMessage, TENANT_SCHEMA));
        assertFalse(AppointmentConflictClassifier.isOverlapConflict(null, TENANT_SCHEMA));
    }

    private static PSQLException postgresError(String sqlState, String schema, String table, String constraint)
    {
        List<String> fields = new ArrayList<>();
        fields.add("SERROR");
        fields.add("C" + sqlState);
        fields.add("Mfictional PostgreSQL failure");
        if (schema != null)
        {
            fields.add("s" + schema);
        }
        if (table != null)
        {
            fields.add("t" + table);
        }
        if (constraint != null)
        {
            fields.add("n" + constraint);
        }
        fields.add("");
        return new PSQLException(new ServerErrorMessage(String.join("\0", fields)));
    }
}
