package com.docukore.cabinet.patient;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.util.UUID;

/** Parent-first coordination between patient deletion and supported clinical writers. */
@Repository
public class PatientRecordLock
{
    /** Retrieves the tenant transaction's entity manager without opening an independent transaction. */
    private final EntityManagerFactory entityManagers;

    public PatientRecordLock(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    void beforeClinicalWrite(UUID patientId)
    {
        lock(patientId, "FOR KEY SHARE");
    }

    void beforeDeletion(UUID patientId)
    {
        lock(patientId, "FOR UPDATE");
    }

    private void lock(UUID patientId, String lockMode)
    {
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Patient lock requires a tenant transaction");
        }
        String schema = '"' + TenantContext.getSchemaName() + '"';
        var rows = manager.createNativeQuery("""
            SELECT id FROM %s.patients WHERE cabinet_id = :cabinet AND id = :patient %s
            """.formatted(schema, lockMode))
            .setParameter("cabinet", TenantContext.requireCabinetId()).setParameter("patient", patientId)
            .getResultList();
        if (rows.isEmpty())
        {
            throw new PatientDetailService.NotFound();
        }
    }
}
