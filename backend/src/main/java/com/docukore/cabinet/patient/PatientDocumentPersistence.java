package com.docukore.cabinet.patient;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceException;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Component;

import java.sql.SQLException;

/** Fixed queries join the existing authorized tenant transaction, with safe persistence diagnostics. */
@Component
final class PatientDocumentPersistence
{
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

    <T> T execute(ReturningWork<T> work)
    {
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Document persistence requires a tenant transaction");
        }
        return manager.unwrap(Session.class).doReturningWork(connection ->
        {
            try
            {
                return work.execute(connection);
            } catch (SQLException failure)
            {
                throw new PersistenceException("Document persistence is unavailable");
            }
        });
    }
}
