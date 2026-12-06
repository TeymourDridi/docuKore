package com.docukore.cabinet.patient;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** Consultation persistence using the existing transaction-bound tenant entity manager. */
@Repository
public class ConsultationRepository
{
    /** Scope both page and count to the requested patient in the trusted cabinet. */
    private static final String PATIENT_SCOPE = """
        FROM Consultation c, Patient p
        WHERE c.patientId = p.id AND p.id = :patient AND p.cabinetId = :cabinet
        """;

    /** Consultation values only; patient demographics and initial note are never fetched. */
    private static final String PROJECTION = """
        SELECT new com.docukore.cabinet.patient.ConsultationResponse(
            c.id, c.patientId, c.consultationDate, c.note, c.createdAt, c.updatedAt, c.clinicalFields)
        """;

    /** Factory for the tenant entity manager participating in the service transaction. */
    private final EntityManagerFactory entityManagers;

    public ConsultationRepository(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    void requirePatient(UUID patientId)
    {
        var matches = entityManager().createQuery("""
            SELECT p.id FROM Patient p WHERE p.id = :patient AND p.cabinetId = :cabinet
            """, UUID.class)
            .setParameter("patient", patientId).setParameter("cabinet", TenantContext.requireCabinetId())
            .getResultList();
        if (matches.isEmpty())
        {
            throw new PatientDetailService.NotFound();
        }
    }

    void requireConsultation(UUID patientId, UUID consultationId)
    {
        var matches = entityManager().createQuery("SELECT c.id " + PATIENT_SCOPE + " AND c.id = :id", UUID.class)
            .setParameter("patient", patientId).setParameter("cabinet", TenantContext.requireCabinetId())
            .setParameter("id", consultationId).getResultList();
        if (matches.isEmpty())
        {
            throw new NotFound();
        }
    }

    ConsultationResponse insert(Consultation consultation)
    {
        EntityManager entityManager = entityManager();
        entityManager.persist(consultation);
        return flushAndRead(consultation);
    }

    Consultation findForUpdate(UUID patientId, UUID consultationId)
    {
        return entityManager().createQuery("""
            SELECT c FROM Consultation c
            WHERE c.id = :id AND c.patientId = :patient AND EXISTS (
                SELECT p.id FROM Patient p WHERE p.id = c.patientId AND p.cabinetId = :cabinet
            )
            """, Consultation.class)
            .setParameter("id", consultationId).setParameter("patient", patientId)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .getResultList().stream().findFirst().orElseThrow(NotFound::new);
    }

    ConsultationResponse flushAndRead(Consultation consultation)
    {
        EntityManager entityManager = entityManager();
        entityManager.flush();
        return entityManager.createQuery(PROJECTION + "FROM Consultation c WHERE c.id = :id",
            ConsultationResponse.class).setParameter("id", consultation.id()).getSingleResult();
    }

    ConsultationPageResponse findPage(UUID patientId, int page, int size)
    {
        EntityManager entityManager = entityManager();
        UUID cabinet = TenantContext.requireCabinetId();
        long total = entityManager.createQuery("SELECT count(c.id) " + PATIENT_SCOPE, Long.class)
            .setParameter("patient", patientId).setParameter("cabinet", cabinet).getSingleResult();
        List<ConsultationResponse> content = entityManager.createQuery(
            PROJECTION + PATIENT_SCOPE + "ORDER BY c.consultationDate DESC, c.id DESC", ConsultationResponse.class)
            .setParameter("patient", patientId).setParameter("cabinet", cabinet)
            .setFirstResult(Math.toIntExact((long) page * size)).setMaxResults(size).getResultList();
        int totalPages = Math.toIntExact(total / size + (total % size == 0 ? 0 : 1));
        return new ConsultationPageResponse(content, page, size, total, totalPages);
    }

    private EntityManager entityManager()
    {
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (entityManager == null || !entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Consultation persistence requires a tenant transaction");
        }
        return entityManager;
    }

    /** Missing, mismatched and foreign consultation IDs are intentionally indistinguishable. */
    static final class NotFound extends RuntimeException
    {
    }
}
