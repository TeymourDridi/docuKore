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
        requireNoPendingDeletion(patientId, null);
    }

    void beforeDeletion(UUID patientId)
    {
        lock(patientId, "FOR UPDATE");
    }

    void requireNoPendingDeletion(UUID patientId, UUID consultationId)
    {
        var manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null)
        {
            throw new IllegalStateException("Patient fence requires a tenant transaction");
        }
        String schema = '"' + TenantContext.getSchemaName() + '"';
        // Older deliberately version-pinned fixtures may not have document support yet.
        boolean exists = (Boolean) manager.createNativeQuery("SELECT pg_catalog.to_regclass(:table) IS NOT NULL")
            .setParameter("table", schema + ".patient_document_deletions").getSingleResult();
        if (!exists)
        {
            return;
        }
        boolean pending = (Boolean) manager.createNativeQuery("SELECT EXISTS (SELECT 1 FROM " + schema
            + ".patient_document_deletions WHERE patient_id=:patient AND state<>'COMPLETED'"
            + " AND (target_kind='PATIENT' OR (target_kind='CONSULTATION' AND consultation_id=:consultation)))")
            .setParameter("patient", patientId).setParameter("consultation", consultationId).getSingleResult();
        if (pending)
        {
            throw new PatientDocumentFailure("DOCUMENT_DELETION_PENDING", 409);
        }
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
