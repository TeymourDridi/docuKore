package com.docukore.cabinet.patient;

import com.docukore.cabinet.patient.document.DocumentFailureProjection;
import com.docukore.cabinet.patient.document.PatientDocumentPersistenceFailure;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.UUID;

/** Fixed queries join the existing authorized tenant transaction, with safe persistence diagnostics. */
@Component
final class PatientDocumentPersistence
{
    /** Never log a rendered driver exception, prepared statement or rejected row. */
    private static final Logger LOG = PrivateDiagnostics.logger("document");
    /** Existing transaction-bound tenant persistence factory. */
    private final EntityManagerFactory entityManagers;

    PatientDocumentPersistence(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    String schema()
    {
        return '"' + TenantContext.getSchemaName() + '"';
    }

    <T> T execute(Work<T> work)
    {
        return execute(false, work);
    }

    <T> T executeDeletion(Work<T> work)
    {
        return execute(true, work);
    }

    private <T> T execute(boolean deletion, Work<T> work)
    {
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException(deletion ? "Deletion persistence requires a tenant transaction"
                : "Document persistence requires a tenant transaction");
        }
        return manager.unwrap(Session.class).doReturningWork(connection ->
        {
            var statements = new Statements(connection);
            try
            {
                return work.execute(statements);
            } catch (SQLException failure)
            {
                var rejected = new PatientDocumentPersistenceFailure(deletion, failure);
                boolean bound = TenantContext.isPresent();
                LOG.error("event=DOCUMENT_PERSISTENCE_FAILED stage=JDBC cabinetId={} schema={} sql={} "
                    + "businessIds={} database={}", bound ? TenantContext.requireCabinetId() : null,
                    bound ? TenantContext.getSchemaName() : null, statements.template, Arrays.toString(statements.ids),
                    DocumentFailureProjection.render(failure));
                // A runtime envelope bypasses Hibernate's raw SQLException logging/translation, as before.
                throw rejected;
            }
        });
    }

    /** Source-built prepared statements under the already enlisted tenant connection.
     * @param <T> result of the database work
     */
    @FunctionalInterface
    interface Work<T>
    {
        T execute(Statements statements) throws SQLException;
    }

    /** One per callback, including nested callbacks; never inspects a driver's expanded SQL or bound objects. */
    static final class Statements
    {
        private final Connection connection;
        private String template;
        private UUID[] ids;

        private Statements(Connection connection)
        {
            this.connection = connection;
        }

        // Call sites supply only source-constructed SQL and explicitly identified business UUIDs, never claim tokens.
        PreparedStatement prepareStatement(String sql, UUID... businessIds) throws SQLException
        {
            template = sql;
            ids = businessIds;
            return connection.prepareStatement(sql);
        }
    }
}
