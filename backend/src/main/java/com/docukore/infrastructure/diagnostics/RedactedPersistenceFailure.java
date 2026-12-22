package com.docukore.infrastructure.diagnostics;

import jakarta.persistence.PersistenceException;
import org.postgresql.util.PSQLException;

import java.sql.SQLException;
import java.util.Set;

/**
 * JDBC failure wrapper whose underlying driver error (including rejected tuples) is withheld from
 * standard throwable renderers and projected only through {@link SafeFailureProjection}.
 */
public class RedactedPersistenceFailure extends PersistenceException
{
    /** Allowlisted tenant schema table identifiers, never arbitrary server strings. */
    private static final Set<String> TABLES = Set.of("patient_documents", "patient_document_upload_attempts",
        "patient_document_deletions", "patients", "consultations", "appointments", "patient_allergies",
        "patient_conditions", "patient_medical_alerts", "audit_logs");
    /** Column names are safe; the contents of these columns need not be. */
    private static final Set<String> COLUMNS = Set.of("id", "patient_id", "consultation_id", "document_id",
        "upload_request_id", "original_filename", "declared_media_type", "media_type", "declared_size_bytes",
        "file_size_bytes", "sha256", "category", "uploaded_at", "uploaded_by", "deactivated_at", "deactivated_by",
        "updated_at", "updated_by", "created_at", "storage_provider", "storage_key", "storage_version",
        "storage_state", "multipart_upload_id", "failure_category", "retry_at", "writer_state", "owner_id",
        "instance_id", "writer_instance_id", "provider_phase", "part_number", "scratch_clean", "single_dispatch",
        "cancelled", "erased", "reserved_by", "reserve_until", "recover_after", "target_kind", "accepted_by",
        "accepted_role", "accepted_at", "impact_fingerprint", "state", "claim_id", "claimed_until", "completed_at",
        "cabinet_id", "entity_type", "entity_id", "operation", "user_id", "user_role", "timestamp");
    /** Allowlisted V19-V21 constraint and index names; unrecognized identifiers are masked. */
    private static final Set<String> CONSTRAINTS = Set.of("patient_documents_pkey", "patient_documents_patient_fk",
        "patient_documents_consultation_patient_fk", "patient_documents_request_key", "patient_documents_storage_key",
        "patient_documents_category_check", "patient_documents_state_check", "patient_documents_provider_check",
        "patient_documents_media_check", "patient_documents_declared_size_check", "patient_documents_size_check",
        "patient_documents_digest_check", "patient_documents_available_check", "patient_documents_deactivated_check",
        "patient_document_upload_attempts_pkey", "patient_document_upload_attempts_document_fk",
        "patient_document_upload_attempts_storage_key", "patient_document_upload_attempts_writer_state_check",
        "patient_document_upload_attempts_provider_phase_check", "patient_document_upload_attempts_provider_check",
        "patient_document_upload_attempts_key_check", "patient_document_attempt_part_check",
        "patient_document_attempt_dispatch_check", "patient_document_attempt_erased_check",
        "patient_document_deletions_pkey", "patient_document_deletions_target_check",
        "patient_document_deletions_state_check", "patient_document_deletions_completion_check",
        "patient_document_deletions_patient_pending_key", "patient_document_deletions_consultation_pending_key",
        "consultations_id_patient_key");
    /** Exact value-free driver/server texts, also useful when no PostgreSQL ErrorResponse was supplied. */
    private static final Set<String> MESSAGES = Set.of("deadlock detected", "canceling statement due to lock timeout",
        "canceling statement due to statement timeout", "canceling statement due to user request",
        "could not serialize access due to concurrent update", "could not serialize access due to concurrent delete",
        "could not serialize access due to read/write dependencies among transactions", "out of shared memory",
        "current transaction is aborted, commands ignored until end of transaction block", "connection is closed",
        "This connection has been closed.", "An I/O error occurred while sending to the backend.",
        "terminating connection due to administrator command", "the database system is starting up",
        "the database system is shutting down", "sorry, too many clients already", "integer out of range",
        "bigint out of range", "division by zero");
    /** The driver's real message, cause, stack, suppressed and next exceptions are retained only in memory. */
    private final transient SQLException original;

    /**
     * Create a redacted persistence failure retaining the driver exception only for safe projection.
     *
     * @param clinicalDeletion selects the existing clinical-record deletion message
     * @param original driver rejection retained for private diagnostic projection, not for printStackTrace
     */
    public RedactedPersistenceFailure(boolean clinicalDeletion, SQLException original)
    {
        super(clinicalDeletion ? "Record deletion persistence is unavailable"
            : "Document persistence is unavailable");
        this.original = original;
    }

    /**
     * Return the retained driver exception for bounded diagnostic projection within this package or subclasses.
     *
     * @return retained SQL exception, or {@code null}
     */
    protected final SQLException retainedSqlFailure()
    {
        return original;
    }

    /**
     * Project allowlisted SQL metadata for one node without consulting DETAIL, WHERE, SQL or HINT.
     *
     * @param driver SQL exception node
     * @return bounded SQL diagnostic fields
     */
    static String sqlEvidence(SQLException driver)
    {
        var server = driver instanceof PSQLException pg ? pg.getServerErrorMessage() : null;
        String table = server == null ? null : known(TABLES, server.getTable());
        String column = server == null ? null : known(COLUMNS, server.getColumn());
        String constraint = server == null ? null : known(CONSTRAINTS, server.getConstraint());
        String message = server == null ? driver.getMessage() : server.getMessage();
        String state = driver.getSQLState();
        return "sqlState=" + (state != null && state.matches("(?:[0-9][0-9A-Z]|HV|P0|F0|XX)[0-9A-Z]{3}")
            ? state : "UNKNOWN") + " vendorCode=" + driver.getErrorCode() + " constraint=" + constraint
            + " table=" + table + " column=" + column + " position=" + (server == null ? null : server.getPosition())
            + " message=" + primary(message, table, column, constraint);
    }

    private static String known(Set<String> names, String identifier)
    {
        return identifier == null ? null : names.contains(identifier) ? identifier : "UNRECOGNIZED";
    }

    private static String primary(String message, String table, String column, String constraint)
    {
        if (message == null || MESSAGES.contains(message))
        {
            return message;
        }
        // Emit the original primary, not getMessage() with a driver-appended DETAIL/rejected row. Equality with a
        // known complete template is important: substring filtering fails for quoted identifiers and unlabeled tokens.
        if ((constraint != null && message.equals("duplicate key value violates unique constraint \"" + constraint
            + "\"")) || (table != null && (message.equals("permission denied for table " + table)
            || message.equals("relation \"" + table + "\" does not exist")
            || message.equals("could not obtain lock on row in relation \"" + table + "\"")))
            || (table != null && constraint != null && (message.equals("new row for relation \"" + table
                + "\" violates check constraint \"" + constraint + "\"")
                || message.equals("insert or update on table \"" + table
                    + "\" violates foreign key constraint \"" + constraint + "\"")))
            || (table != null && column != null && message.equals("null value in column \"" + column
                + "\" of relation \"" + table + "\" violates not-null constraint")))
        {
            return message;
        }
        return "[unverified text omitted]";
    }
}
