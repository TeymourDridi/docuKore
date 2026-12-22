package com.docukore.cabinet.appointment;

import com.docukore.tenant.TenantContext;
import com.docukore.tenant.TenantPersistenceGuard;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Shared JDBC execution boundary for appointment persistence on the already-enlisted tenant Hibernate session.
 */
@Component
class AppointmentPersistence
{
    /** Factory for the existing joined tenant entity manager, never a second connection. */
    private final EntityManagerFactory entityManagers;

    AppointmentPersistence(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    /**
     * Returns the trusted tenant schema quoted for a SQL identifier.
     *
     * @return the double-quoted tenant schema
     */
    String schema()
    {
        return TenantPersistenceGuard.quotedSchema();
    }

    /**
     * Executes JDBC work on the joined tenant session, keeping driver failures out of Hibernate's SQL logger.
     *
     * @param stage fixed diagnostic stage code
     * @param work JDBC work to execute on the enlisted connection
     * @param <T> result type of the JDBC work
     * @return result produced by the callback
     */
    <T> T execute(String stage, Work<T> work)
    {
        return execute(stage, false, work);
    }

    /**
     * Executes JDBC work requiring {@link Connection#TRANSACTION_READ_COMMITTED} on the joined tenant session.
     *
     * @param stage fixed diagnostic stage code
     * @param work JDBC work to execute on the enlisted read-committed connection
     * @param <T> result type of the JDBC work
     * @return result produced by the callback
     */
    <T> T executeReadCommitted(String stage, Work<T> work)
    {
        return execute(stage, true, work);
    }

    private <T> T execute(String stage, boolean requireReadCommitted, Work<T> work)
    {
        TenantContext.requireCabinetId();
        return TenantPersistenceGuard.requireSession(entityManagers).doReturningWork(connection ->
        {
            var statements = new Statements(connection, stage);
            try
            {
                if (requireReadCommitted)
                {
                    requireReadCommitted(connection);
                }
                return work.execute(statements);
            } catch (SQLException failure)
            {
                // Keep the driver failure out of Hibernate's SQLException conversion and ordinary warning logger.
                boolean overlap = AppointmentConflictClassifier.isOverlapConflict(
                    failure, TenantContext.getSchemaName());
                AppointmentWriteDiagnostics.jdbcFailed(statements.stage, statements.sql, failure, overlap);
                if (overlap)
                {
                    throw new AppointmentRepository.Conflict(failure);
                }
                throw new AppointmentRepository.Unavailable(failure);
            }
        });
    }

    private static void requireReadCommitted(Connection connection) throws SQLException
    {
        if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)
        {
            throw new IllegalStateException("Agenda writes require read-committed isolation");
        }
    }

    /**
     * JDBC work executed against the connection already enlisted in the authorized tenant transaction.
     *
     * @param <T> result of the database work
     */
    @FunctionalInterface
    interface Work<T>
    {
        T execute(Statements statements) throws SQLException;
    }

    /**
     * Tracks the active diagnostic stage and latest source-constructed SQL template for one JDBC callback.
     */
    static final class Statements
    {
        /** Enlisted JDBC connection owned by the active Hibernate session. */
        private final Connection connection;
        /** Current fixed diagnostic stage. */
        private String stage;
        /** Latest source-constructed SQL template prepared by the callback. */
        private String sql;

        private Statements(Connection connection, String initialStage)
        {
            this.connection = connection;
            this.stage = initialStage;
        }

        /**
         * Prepares a source-constructed SQL template while retaining the current diagnostic stage.
         *
         * @param sqlTemplate source-constructed SQL template, never containing literal parameter values
         * @return prepared JDBC statement
         * @throws SQLException if statement preparation fails
         */
        PreparedStatement prepareStatement(String sqlTemplate) throws SQLException
        {
            this.sql = sqlTemplate;
            return connection.prepareStatement(sqlTemplate);
        }

        /**
         * Prepares a source-constructed SQL template under an updated fixed diagnostic stage.
         *
         * @param nextStage fixed diagnostic stage for this statement
         * @param sqlTemplate source-constructed SQL template, never containing literal parameter values
         * @return prepared JDBC statement
         * @throws SQLException if statement preparation fails
         */
        PreparedStatement prepareStatement(String nextStage, String sqlTemplate) throws SQLException
        {
            this.stage = nextStage;
            this.sql = sqlTemplate;
            return connection.prepareStatement(sqlTemplate);
        }

        /**
         * Creates a JDBC SQL array on the enlisted connection without exposing raw connection lifecycle operations.
         *
         * @param typeName SQL base type name
         * @param elements array elements
         * @return JDBC array that the caller must free
         * @throws SQLException if array allocation fails
         */
        java.sql.Array createArrayOf(String typeName, Object[] elements) throws SQLException
        {
            return connection.createArrayOf(typeName, elements);
        }
    }
}
