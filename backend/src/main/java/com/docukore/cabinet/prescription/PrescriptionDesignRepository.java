package com.docukore.cabinet.prescription;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.sql.SQLException;
import java.util.UUID;

/** Persists one reusable layout per doctor in the transaction's trusted cabinet schema. */
@Repository
public class PrescriptionDesignRepository
{
    /** Transaction-bound tenant persistence, not the platform data source. */
    private final EntityManagerFactory entityManagers;

    public PrescriptionDesignRepository(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    PrescriptionLayout find(UUID doctor)
    {
        String json = inTransaction(connection ->
        {
            String sql = "SELECT layout::text FROM " + table() + " WHERE doctor_account_id = ?";
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, doctor);
                try (var rows = statement.executeQuery())
                {
                    return rows.next() ? rows.getString(1) : null;
                }
            }
        });
        if (json == null)
        {
            return null;
        }
        try
        {
            return PrescriptionLayout.fromStorage(json);
        } catch (RuntimeException ignored)
        {
            throw unavailable();
        }
    }

    void save(UUID doctor, PrescriptionLayout layout)
    {
        String json = layout.toStorage();
        inTransaction(connection ->
        {
            String sql = "INSERT INTO " + table() + " (doctor_account_id, layout, updated_at)"
                + " VALUES (?, CAST(? AS JSONB), CURRENT_TIMESTAMP) ON CONFLICT (doctor_account_id)"
                + " DO UPDATE SET layout = EXCLUDED.layout, updated_at = EXCLUDED.updated_at";
            try (var statement = connection.prepareStatement(sql))
            {
                statement.setObject(1, doctor);
                statement.setString(2, json);
                statement.executeUpdate();
            }
            return null;
        });
    }

    private static String table()
    {
        return '"' + TenantContext.getSchemaName() + "\".prescription_designs";
    }

    private <T> T inTransaction(ReturningWork<T> operation)
    {
        TenantContext.requireCabinetId();
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Prescription persistence requires a tenant transaction");
        }
        return manager.unwrap(Session.class).doReturningWork(connection ->
        {
            try
            {
                return operation.execute(connection);
            } catch (SQLException ignored)
            {
                // Drop database details before they reach Hibernate's logger or the HTTP response.
                throw unavailable();
            }
        });
    }

    private static DataAccessResourceFailureException unavailable()
    {
        return new DataAccessResourceFailureException("Prescription design is unavailable");
    }
}
