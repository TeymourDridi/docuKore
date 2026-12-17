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
import java.util.List;
import java.util.UUID;

/** Scalar-only patient listing using the trusted schema and existing tenant transaction. */
@Repository
public class PatientListingQueriesImpl implements PatientListingQueries
{
    /** Cabinet predicate shared by both count and page queries. */
    private static final String CABINET_PREDICATE = " WHERE p.cabinet_id = :cabinet";

    /** Additional contact match used only for a phone-shaped search term containing a digit. */
    private static final String PHONE_SEARCH_CLAUSE = """
         OR search_contact.value ILIKE :phone_search ESCAPE '!'
         OR search_contact.value_normalized ILIKE :phone_search ESCAPE '!'
        """;

    /** Literal search over identity fields and current phone contacts. */
    private static final String SEARCH_PREDICATE = """
         AND (
             p.legal_given_name ILIKE :search ESCAPE '!'
             OR p.legal_family_name ILIKE :search ESCAPE '!'
             OR (p.legal_given_name || ' ' || p.legal_family_name) ILIKE :search ESCAPE '!'
             OR p.patient_number ILIKE :search ESCAPE '!'
             OR EXISTS (
                 SELECT 1
                 FROM %1$s.patient_contacts search_contact
                 WHERE search_contact.patient_id = p.id
                     AND %2$s
                     AND (
                         search_contact.value ILIKE :search ESCAPE '!'
                         OR search_contact.value_normalized ILIKE :search ESCAPE '!'
                         %3$s
                     )
             )
         )
        """;

    /** Exact number of matching cabinet patients, independent of the requested page. */
    private static final String COUNT_SELECT = "SELECT COUNT(*) FROM %1$s.patients p";

    /** Only the seven public listing fields; the current phone choice is deterministic. */
    private static final String PAGE_SELECT = """
        SELECT p.id AS patient_id,
            p.patient_number AS patient_number,
            p.legal_given_name AS first_name,
            p.legal_family_name AS family_name,
            (
                SELECT contact.value_normalized
                FROM %1$s.patient_contacts contact
                WHERE contact.patient_id = p.id
                    AND %2$s
                ORDER BY %3$s
                LIMIT 1
            ) AS phone,
            %4$s AS date_of_birth,
            p.created_at AS created_at
        FROM %1$s.patients p
        """;

    /** Deterministic newest-first order with a unique tie-breaker for stable pages. */
    private static final String PAGE_ORDER = " ORDER BY p.created_at DESC, p.id DESC";

    /** Factory used to obtain the joined, transaction-bound tenant entity manager. */
    private final EntityManagerFactory entityManagers;

    public PatientListingQueriesImpl(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    @Override
    public PatientPageResponse findPage(int page, int size, String search)
    {
        UUID cabinet = TenantContext.requireCabinetId();
        String schema = '"' + TenantContext.getSchemaName() + '"';
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (entityManager == null || !entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Patient listing requires a tenant transaction");
        }
        Session session = entityManager.unwrap(Session.class);
        String searchPattern = search == null || search.isEmpty() ? null : literalPattern(search);
        String phonePattern = searchPattern == null ? null : normalizedPhonePattern(search);
        String predicates = predicates(schema, searchPattern, phonePattern);

        NativeQuery<Long> countQuery = session.createNativeQuery(
            COUNT_SELECT.formatted(schema) + predicates, Long.class);
        bindPredicates(countQuery, cabinet, searchPattern, phonePattern);
        long total = countQuery.getSingleResult();

        NativeQuery<Tuple> pageQuery = session.createNativeQuery(
            PAGE_SELECT.formatted(schema,
                PatientQueryFragments.currentPhoneContact("contact"),
                PatientQueryFragments.preferredContactOrder("contact"),
                PatientQueryFragments.completeBirthDate("p"))
                + predicates + PAGE_ORDER,
            Tuple.class)
            .addScalar("patient_id", UUID.class)
            .addScalar("patient_number", String.class)
            .addScalar("first_name", String.class)
            .addScalar("family_name", String.class)
            .addScalar("phone", String.class)
            .addScalar("date_of_birth", LocalDate.class)
            .addScalar("created_at", Instant.class);
        bindPredicates(pageQuery, cabinet, searchPattern, phonePattern);
        pageQuery.setFirstResult(Math.toIntExact((long) page * size));
        pageQuery.setMaxResults(size);
        List<PatientListItem> content = pageQuery.getResultList().stream()
            .map(PatientListingQueriesImpl::toListItem).toList();
        int totalPages = Math.toIntExact(total / size + (total % size == 0 ? 0 : 1));
        return new PatientPageResponse(content, page, size, total, totalPages);
    }

    /**
     * Builds the shared cabinet and optional literal-search predicates for count and page queries.
     *
     * @param schema the trusted, quoted tenant schema
     * @param searchPattern the escaped literal search pattern, or null for no search
     * @param phonePattern the escaped normalized phone pattern, or null when no phone search applies
     * @return the WHERE clause shared by the count and page queries
     */
    private static String predicates(String schema, String searchPattern, String phonePattern)
    {
        if (searchPattern == null)
        {
            return CABINET_PREDICATE;
        }
        String phoneClause = phonePattern == null ? "" : PHONE_SEARCH_CLAUSE;
        String contactCondition = PatientQueryFragments.currentPhoneContact("search_contact");
        return CABINET_PREDICATE + SEARCH_PREDICATE.formatted(schema, contactCondition, phoneClause);
    }

    private static void bindPredicates(NativeQuery<?> query, UUID cabinet, String searchPattern, String phonePattern)
    {
        query.setParameter("cabinet", cabinet);
        if (searchPattern != null)
        {
            query.setParameter("search", searchPattern);
        }
        if (phonePattern != null)
        {
            query.setParameter("phone_search", phonePattern);
        }
    }

    private static String literalPattern(String term)
    {
        return "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static String normalizedPhonePattern(String term)
    {
        if (!term.matches("[+0-9 ().-]+") || term.chars().noneMatch(Character::isDigit))
        {
            return null;
        }
        String normalized = term.replaceAll("[ ().-]", "");
        if (normalized.startsWith("00"))
        {
            normalized = "+" + normalized.substring(2);
        }
        return normalized.chars().noneMatch(Character::isDigit) ? null : literalPattern(normalized);
    }

    private static PatientListItem toListItem(Tuple row)
    {
        return new PatientListItem(
            row.get("patient_id", UUID.class),
            row.get("patient_number", String.class),
            row.get("first_name", String.class),
            row.get("family_name", String.class),
            row.get("phone", String.class),
            row.get("date_of_birth", LocalDate.class),
            row.get("created_at", Instant.class));
    }
}
