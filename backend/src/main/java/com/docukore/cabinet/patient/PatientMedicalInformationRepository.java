package com.docukore.cabinet.patient;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** Patient allergy and condition persistence in the authorized, transaction-bound tenant. */
@Repository
public class PatientMedicalInformationRepository
{
    /** Scope resource lookups to the patient and the trusted cabinet. */
    private static final String PATIENT_SCOPE = """
        WHERE r.patientId = :patient
            AND EXISTS (
                SELECT p.id FROM Patient p
                WHERE p.id = r.patientId AND p.cabinetId = :cabinet
            )
        """;
    /** Active first (including legacy null as inactive), then newest, then stable UUID ties. */
    private static final String RECORD_ORDER = """
        ORDER BY CASE WHEN r.active = true THEN 0 ELSE 1 END, r.createdAt DESC, r.id ASC
        """;
    /** Rank and deduplicate both sources before imposing the single result cap. */
    private static final String SUGGEST_NAMES = """
        WITH candidates(name, priority) AS (
            %s
            UNION ALL
            SELECT label, 1 FROM string_to_table(:built_ins, chr(10)) AS built_in(label)
        ), normalized AS (
            SELECT name, priority, lower(name COLLATE pg_catalog.pg_c_utf8) AS name_key
            FROM candidates WHERE btrim(name) <> ''
        ), unique_names AS (
            SELECT DISTINCT ON (name_key) name, priority, name_key, term FROM normalized
            CROSS JOIN (SELECT lower(CAST(:query AS text) COLLATE pg_catalog.pg_c_utf8) AS term) AS search
            WHERE strpos(name_key, term) > 0
            ORDER BY name_key, priority, name COLLATE pg_catalog."C"
        )
        SELECT name FROM unique_names
        ORDER BY CASE WHEN name_key = term THEN 0 WHEN starts_with(name_key, term) THEN 1 ELSE 2 END,
            priority, name_key
        """;
    /** Tenant-aware factory for the current service transaction. */
    private final EntityManagerFactory entityManagers;

    public PatientMedicalInformationRepository(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    void requirePatient(UUID patientId)
    {
        var matches = entityManager().createQuery("""
            SELECT p.id FROM Patient p
            WHERE p.id = :patient AND p.cabinetId = :cabinet
            """, UUID.class)
            .setParameter("patient", patientId)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .getResultList();
        if (matches.isEmpty())
        {
            throw new PatientDetailService.NotFound();
        }
    }

    void insertAllergy(PatientAllergy allergy)
    {
        EntityManager entityManager = entityManager();
        entityManager.persist(allergy);
        entityManager.flush();
    }

    void insertCondition(PatientCondition condition)
    {
        EntityManager entityManager = entityManager();
        entityManager.persist(condition);
        entityManager.flush();
    }

    void flush()
    {
        entityManager().flush();
    }

    List<PatientAllergyResponse> listAllergies(UUID patientId)
    {
        return entityManager().createQuery("SELECT r FROM PatientAllergy r " + PATIENT_SCOPE + RECORD_ORDER,
            PatientAllergy.class)
            .setParameter("patient", patientId)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .getResultList().stream().map(PatientAllergy::toResponse).toList();
    }

    List<PatientConditionResponse> listConditions(UUID patientId)
    {
        return entityManager().createQuery("SELECT r FROM PatientCondition r " + PATIENT_SCOPE + RECORD_ORDER,
            PatientCondition.class)
            .setParameter("patient", patientId)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .getResultList().stream().map(PatientCondition::toResponse).toList();
    }

    PatientAllergy allergyForUpdate(UUID patientId, UUID allergyId)
    {
        return entityManager().createQuery("SELECT r FROM PatientAllergy r " + PATIENT_SCOPE + "AND r.id = :id",
            PatientAllergy.class)
            .setParameter("patient", patientId)
            .setParameter("id", allergyId)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .getResultList().stream().findFirst().orElseThrow(AllergyNotFound::new);
    }

    PatientCondition conditionForUpdate(UUID patientId, UUID conditionId)
    {
        return entityManager().createQuery("SELECT r FROM PatientCondition r " + PATIENT_SCOPE + "AND r.id = :id",
            PatientCondition.class)
            .setParameter("patient", patientId)
            .setParameter("id", conditionId)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .getResultList().stream().findFirst().orElseThrow(ConditionNotFound::new);
    }

    List<String> suggestAllergens(AllergenType type, List<String> builtIns, String query)
    {
        String schema = quotedSchema();
        return suggestionQuery("""
            SELECT a.allergen_name, 0 FROM %s.patient_allergies a
            JOIN %s.patients p ON p.id = a.patient_id
            WHERE p.cabinet_id = :cabinet AND a.allergen_type = :type
            """.formatted(schema, schema), builtIns, query)
            .setParameter("type", type.name())
            .getResultList();
    }

    List<String> suggestConditions(List<String> builtIns, String query)
    {
        String schema = quotedSchema();
        return suggestionQuery("""
            SELECT c.condition_name, 0 FROM %s.patient_conditions c
            JOIN %s.patients p ON p.id = c.patient_id
            WHERE p.cabinet_id = :cabinet
            """.formatted(schema, schema), builtIns, query).getResultList();
    }

    private NativeQuery<String> suggestionQuery(String source, List<String> builtIns, String query)
    {
        return entityManager().unwrap(Session.class)
            .createNativeQuery(SUGGEST_NAMES.formatted(source), String.class)
            .setParameter("cabinet", TenantContext.requireCabinetId())
            .setParameter("built_ins", String.join("\n", builtIns))
            .setParameter("query", query)
            .setMaxResults(8);
    }

    private static String quotedSchema()
    {
        return '"' + TenantContext.getSchemaName() + '"';
    }

    private EntityManager entityManager()
    {
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (entityManager == null || !entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Patient medical information requires a tenant transaction");
        }
        return entityManager;
    }

    /** Missing, mismatched and foreign allergy IDs are indistinguishable. */
    static final class AllergyNotFound extends RuntimeException
    {
    }

    /** Missing, mismatched and foreign condition IDs are indistinguishable. */
    static final class ConditionNotFound extends RuntimeException
    {
    }
}
