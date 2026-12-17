package com.docukore.cabinet.patient;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Tuple;
import org.hibernate.Session;
import org.hibernate.query.NativeQuery;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/** Patient dossier queries using the trusted schema and existing tenant transaction. */
@Repository
public class PatientDetailQueriesImpl implements PatientDetailQueries
{
    /** Factory used to obtain the joined, transaction-bound tenant entity manager. */
    private final EntityManagerFactory entityManagers;

    public PatientDetailQueriesImpl(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    @Override
    public Optional<PatientDetailResponse> findDetail(UUID patientId)
    {
        UUID cabinet = TenantContext.requireCabinetId();
        String schema = '"' + TenantContext.getSchemaName() + '"';
        NativeQuery<Tuple> query = joinedSession()
            .createNativeQuery(detailSelect(schema), Tuple.class)
            .addScalar("patient_id", UUID.class)
            .addScalar("patient_number", String.class)
            .addScalar("first_name", String.class)
            .addScalar("family_name", String.class)
            .addScalar("phone", String.class)
            .addScalar("date_of_birth", LocalDate.class)
            .addScalar("initial_note", String.class)
            .addScalar("created_at", Instant.class);
        query.setParameter("cabinet", cabinet);
        query.setParameter("patient_id", patientId);
        return query.getResultList().stream().findFirst().map(PatientDetailQueriesImpl::toDetail);
    }

    @Override
    public boolean reformatSelectedPhone(UUID patientId, String literal, String normalized)
    {
        UUID cabinet = TenantContext.requireCabinetId();
        String schema = '"' + TenantContext.getSchemaName() + '"';
        var query = joinedSession().createNativeQuery(reformatSelectedPhoneSql(schema));
        query.setParameter("cabinet", cabinet);
        query.setParameter("patient_id", patientId);
        query.setParameter("new_id", UUID.randomUUID());
        query.setParameter("literal", literal);
        query.setParameter("normalized", normalized);
        return query.executeUpdate() == 1;
    }

    private Session joinedSession()
    {
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (entityManager == null || !entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Patient detail requires a tenant transaction");
        }
        return entityManager.unwrap(Session.class);
    }

    /**
     * Builds the CTE choosing the preferred current phone for detail reads and guarded edits.
     * The literal contact value is selected, not its normalized lookup key.
     *
     * @param schema the trusted, quoted tenant schema
     * @return the WITH-prefixed CTE ending without a trailing newline
     */
    private static String selectedPhoneCte(String schema)
    {
        String contactCondition = PatientQueryFragments.currentPhoneContact("contact");
        String contactOrder = PatientQueryFragments.preferredContactOrder("contact");
        return """
            WITH selected_phone AS (
                SELECT contact.id, contact.value
                FROM %s.patient_contacts contact
                JOIN %s.patients p
                    ON p.id = contact.patient_id
                    AND p.cabinet_id = :cabinet
                WHERE contact.patient_id = :patient_id
                    AND %s
                ORDER BY %s
                LIMIT 1
            )
            """.formatted(schema, schema, contactCondition, contactOrder).stripTrailing();
    }

    /**
     * Builds the eight-field public detail query.
     *
     * @param schema the trusted, quoted tenant schema
     * @return the complete PostgreSQL detail query
     */
    private static String detailSelect(String schema)
    {
        String birthDate = PatientQueryFragments.completeBirthDate("p");
        return selectedPhoneCte(schema) + """
            SELECT p.id AS patient_id,
                p.patient_number AS patient_number,
                p.legal_given_name AS first_name,
                p.legal_family_name AS family_name,
                (SELECT value FROM selected_phone) AS phone,
                %s AS date_of_birth,
                p.initial_note AS initial_note,
                p.created_at AS created_at
            FROM %s.patients p
            WHERE p.cabinet_id = :cabinet AND p.id = :patient_id
            """.formatted(birthDate, schema);
    }

    /**
     * Builds the guarded update that retires the selected contact and appends its literal replacement.
     *
     * @param schema the trusted, quoted tenant schema
     * @return the complete PostgreSQL update statement
     */
    private static String reformatSelectedPhoneSql(String schema)
    {
        return """
            %s,
            retired AS (
                UPDATE %s.patient_contacts contact
                SET is_current = false
                WHERE contact.id = (SELECT id FROM selected_phone)
                    AND contact.value_normalized = :normalized
                RETURNING patient_id, contact_type, value_normalized, is_primary_for_type,
                    preferred_for_communications, validation_status, verified_at, created_at
            )
            INSERT INTO %s.patient_contacts (id, patient_id, contact_type, value, value_normalized,
                is_primary_for_type, preferred_for_communications, validation_status, verified_at,
                is_current, created_at)
            SELECT :new_id, patient_id, contact_type, :literal, value_normalized, is_primary_for_type,
                preferred_for_communications, validation_status, verified_at, true,
                greatest(statement_timestamp(), created_at + interval '1 microsecond')
            FROM retired
            """.formatted(selectedPhoneCte(schema), schema, schema);
    }

    private static PatientDetailResponse toDetail(Tuple row)
    {
        return new PatientDetailResponse(
            row.get("patient_id", UUID.class),
            row.get("patient_number", String.class),
            row.get("first_name", String.class),
            row.get("family_name", String.class),
            row.get("phone", String.class),
            row.get("date_of_birth", LocalDate.class),
            row.get("initial_note", String.class),
            row.get("created_at", Instant.class));
    }
}
