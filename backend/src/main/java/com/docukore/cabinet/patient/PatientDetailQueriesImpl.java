package com.docukore.cabinet.patient;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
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
    /** Detail and formatting edits must choose the same current contact, even when several numbers exist. */
    private static final String SELECTED_PHONE = """
        WITH selected_phone AS (
            SELECT contact.id, contact.value FROM %1$s.patient_contacts contact
            JOIN %1$s.patients p ON p.id = contact.patient_id AND p.cabinet_id = :cabinet
            WHERE contact.patient_id = :patient_id
                AND contact.contact_type IN ('PHONE', 'MOBILE') AND contact.is_current = true
            ORDER BY contact.is_primary_for_type DESC NULLS LAST,
                CASE WHEN contact.contact_type = 'PHONE' THEN 0 ELSE 1 END,
                contact.created_at DESC, contact.id DESC
            LIMIT 1
        )
        """;

    /** Only the eight public fields; the phone is the selected contact's literal, not its lookup key. */
    private static final String DETAIL_SELECT = SELECTED_PHONE + """
        SELECT p.id AS patient_id,
            p.patient_number AS patient_number,
            p.legal_given_name AS first_name,
            p.legal_family_name AS family_name,
            (SELECT value FROM selected_phone) AS phone,
            CASE WHEN p.birth_precision = 'COMPLETE_DATE'
                THEN make_date(p.birth_year, p.birth_month, p.birth_day)
                ELSE NULL
            END AS date_of_birth,
            p.initial_note AS initial_note,
            p.created_at AS created_at
        FROM %1$s.patients p
        WHERE p.cabinet_id = :cabinet AND p.id = :patient_id
        """;

    /** Retire only the selected contact; its original literal and every sibling remain in history. */
    private static final String REFORMAT_SELECTED_PHONE = SELECTED_PHONE + """
        , retired AS (
            UPDATE %1$s.patient_contacts contact SET is_current = false
            WHERE contact.id = (SELECT id FROM selected_phone) AND contact.value_normalized = :normalized
            RETURNING patient_id, contact_type, value_normalized, is_primary_for_type,
                preferred_for_communications, validation_status, verified_at, created_at
        )
        INSERT INTO %1$s.patient_contacts (id, patient_id, contact_type, value, value_normalized,
            is_primary_for_type, preferred_for_communications, validation_status, verified_at, is_current, created_at)
        SELECT :new_id, patient_id, contact_type, :literal, value_normalized, is_primary_for_type,
            preferred_for_communications, validation_status, verified_at, true,
            greatest(statement_timestamp(), created_at + interval '1 microsecond')
        FROM retired
        """;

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
        NativeQuery<Object[]> query = joinedSession().createNativeQuery(
            DETAIL_SELECT.formatted(schema), Object[].class)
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
        return joinedSession().createNativeQuery(REFORMAT_SELECTED_PHONE.formatted(schema))
            .setParameter("cabinet", cabinet).setParameter("patient_id", patientId)
            .setParameter("new_id", UUID.randomUUID()).setParameter("literal", literal)
            .setParameter("normalized", normalized).executeUpdate() == 1;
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

    private static PatientDetailResponse toDetail(Object[] row)
    {
        return new PatientDetailResponse((UUID) row[0], (String) row[1], (String) row[2], (String) row[3],
            (String) row[4], (LocalDate) row[5], (String) row[6], (Instant) row[7]);
    }
}
