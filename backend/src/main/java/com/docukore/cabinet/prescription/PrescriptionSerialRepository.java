package com.docukore.cabinet.prescription;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Allocates immutable temporary batches in the trusted tenant transaction, without prescription content. */
@Repository
public class PrescriptionSerialRepository
{
    /** Transaction-bound tenant connections. */
    private final EntityManagerFactory entityManagers;

    public PrescriptionSerialRepository(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    List<String> allocate(UUID doctor, UUID job, int count, Instant expiresAt)
    {
        return inTransaction(connection ->
        {
            String schema = '"' + TenantContext.getSchemaName() + '"';
            String jobs = schema + ".prescription_print_jobs";
            String serials = schema + ".prescription_print_job_serials";
            // A tenant-wide lock serializes complete batches, retries and expiry cleanup across all application nodes.
            try (var lock = connection.prepareStatement(
                "SELECT pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(?, 0))"))
            {
                lock.setString(1, "prescription-serials:" + TenantContext.requireCabinetId());
                lock.execute();
            }
            try (var clock = connection.prepareStatement("SELECT ? <= clock_timestamp()"))
            {
                clock.setTimestamp(1, Timestamp.from(expiresAt));
                try (var rows = clock.executeQuery())
                {
                    rows.next();
                    if (rows.getBoolean(1))
                    {
                        throw new PrescriptionSerialService.JobExpired();
                    }
                }
            }
            boolean exists = false;
            try (var find = connection.prepareStatement("SELECT serial_count, expires_at <= clock_timestamp() FROM "
                + jobs + " WHERE doctor_account_id = ? AND job_id = ?"))
            {
                find.setObject(1, doctor);
                find.setObject(2, job);
                try (var rows = find.executeQuery())
                {
                    if (rows.next())
                    {
                        if (rows.getBoolean(2))
                        {
                            throw new PrescriptionSerialService.JobExpired();
                        }
                        if (rows.getInt(1) != count)
                        {
                            throw new PrescriptionSerialService.CountChanged();
                        }
                        exists = true;
                    }
                }
            }
            // UUIDv7 timestamps reject expired IDs even after these purely temporary records have been removed.
            try (var cleanup = connection.prepareStatement("DELETE FROM " + jobs
                + " WHERE expires_at <= clock_timestamp()"))
            {
                cleanup.executeUpdate();
            }
            if (!exists)
            {
                try (var insert = connection.prepareStatement("INSERT INTO " + jobs
                    + " (doctor_account_id, job_id, serial_count, expires_at) VALUES (?, ?, ?, ?)"))
                {
                    insert.setObject(1, doctor);
                    insert.setObject(2, job);
                    insert.setInt(3, count);
                    insert.setTimestamp(4, Timestamp.from(expiresAt));
                    insert.executeUpdate();
                }
                try (var insert = connection.prepareStatement("INSERT INTO " + serials
                    + " (doctor_account_id, job_id, ordinal, number)"
                    + " VALUES (?, ?, ?, pg_catalog.nextval(CAST(? AS pg_catalog.regclass)))"))
                {
                    for (int ordinal = 0; ordinal < count; ordinal++)
                    {
                        insert.setObject(1, doctor);
                        insert.setObject(2, job);
                        insert.setInt(3, ordinal);
                        insert.setString(4, schema + ".prescription_serial_seq");
                        insert.executeUpdate();
                    }
                }
            }
            List<String> result = new ArrayList<>(count);
            try (var find = connection.prepareStatement("SELECT number FROM " + serials
                + " WHERE doctor_account_id = ? AND job_id = ? ORDER BY ordinal"))
            {
                find.setObject(1, doctor);
                find.setObject(2, job);
                try (var rows = find.executeQuery())
                {
                    while (rows.next())
                    {
                        String digits = Long.toString(rows.getLong(1));
                        int middle = digits.length() - 5;
                        result.add(digits.substring(0, middle) + "-" + digits.substring(middle, digits.length() - 1)
                            + "-" + digits.substring(digits.length() - 1));
                    }
                }
            }
            if (result.size() != count)
            {
                throw unavailable();
            }
            return List.copyOf(result);
        });
    }

    private <T> T inTransaction(ReturningWork<T> operation)
    {
        TenantContext.requireCabinetId();
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Prescription allocation requires a tenant transaction");
        }
        return manager.unwrap(Session.class).doReturningWork(connection ->
        {
            try
            {
                return operation.execute(connection);
            } catch (SQLException ignored)
            {
                throw unavailable();
            }
        });
    }

    private static DataAccessResourceFailureException unavailable()
    {
        return new DataAccessResourceFailureException("Prescription allocation is unavailable");
    }
}
