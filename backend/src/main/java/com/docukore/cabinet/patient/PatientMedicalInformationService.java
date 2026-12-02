package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetMembershipRepository;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import com.docukore.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Authorizes patient allergies, chronic conditions and cabinet-scoped name suggestions. */
@Service
public class PatientMedicalInformationService
{
    /** Allowed allergy creation properties. */
    private static final Set<String> ALLERGY_CREATE = Set.of("allergenType", "allergenName", "reactionSeverity",
        "reactionDescription", "onsetDate", "notes");
    /** The allergy PATCH adds activity but not verification or provenance fields. */
    private static final Set<String> ALLERGY_UPDATE = Set.of("allergenType", "allergenName", "reactionSeverity",
        "reactionDescription", "onsetDate", "notes", "isActive");
    /** Conditions always start active. */
    private static final Set<String> CONDITION_CREATE = Set.of("conditionName", "note");
    /** Editable condition properties. */
    private static final Set<String> CONDITION_UPDATE = Set.of("conditionName", "note", "isActive");

    /** Platform memberships used for cabinet discovery. */
    private final CabinetMembershipRepository memberships;
    /** Existing entitlement checks and trusted tenant resolution. */
    private final AuthorizedCabinetAccessWithPermissions cabinetAccess;
    /** Trusted authenticated actor. */
    private final CurrentAccount currentAccount;
    /** Tenant persistence for both types of patient records. */
    private final PatientMedicalInformationRepository records;
    /** Parent gate coordinating clinical writes with chart deletion. */
    private final PatientRecordLock patientLock;
    /** Mandatory, value-free auditing. */
    private final AuditService audit;
    /** Server clock for record timestamps. */
    private final Clock clock;
    /** Write transactions opened inside the trusted tenant context. */
    private final TransactionTemplate writes;
    /** Consistent read snapshot for the patient check and list. */
    private final TransactionTemplate reads;

    public PatientMedicalInformationService(CabinetMembershipRepository memberships,
            AuthorizedCabinetAccessWithPermissions cabinetAccess, CurrentAccount currentAccount,
            PatientMedicalInformationRepository records, PatientRecordLock patientLock, AuditService audit, Clock clock,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.memberships = memberships;
        this.cabinetAccess = cabinetAccess;
        this.currentAccount = currentAccount;
        this.records = records;
        this.patientLock = patientLock;
        this.audit = audit;
        this.clock = clock;
        this.writes = new TransactionTemplate(transactionManager);
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    List<PatientAllergyResponse> listAllergies(UUID patientId)
    {
        return cabinetAccess.executeRead(soleCabinet(), () -> reads.execute(status ->
        {
            records.requirePatient(patientId);
            var result = records.listAllergies(patientId);
            recordEvent("medical_record", patientId, "VIEW");
            return result;
        }));
    }

    PatientAllergyResponse createAllergy(UUID patientId, PatientMedicalInformationRequest request)
    {
        return cabinetAccess.executeWrite(soleCabinet(), () -> writes.execute(status ->
        {
            request.requireAllowedFields(ALLERGY_CREATE);
            patientLock.beforeClinicalWrite(patientId);
            var details = new PatientAllergy.Details(request.requiredEnum("allergenType", AllergenType.class),
                request.name("allergenName"), request.requiredEnum("reactionSeverity", ReactionSeverity.class),
                request.text("reactionDescription"), request.onsetDate(), true, request.text("notes"));
            var allergy = new PatientAllergy(patientId, details, currentAccount.requireId(), now());
            records.insert(allergy);
            var saved = allergy.toResponse();
            recordEvent("patient_allergy", saved.id(), "CREATE");
            return saved;
        }));
    }

    PatientAllergyResponse updateAllergy(UUID patientId, UUID allergyId, PatientMedicalInformationRequest request)
    {
        return cabinetAccess.executeWrite(soleCabinet(), () -> writes.execute(status ->
        {
            request.requireAllowedFields(ALLERGY_UPDATE);
            patientLock.beforeClinicalWrite(patientId);
            var allergy = records.allergyForUpdate(patientId, allergyId);
            var before = allergy.toResponse();
            var existing = allergy.details();
            var changed = new PatientAllergy.Details(
                request.has("allergenType") ? request.requiredEnum("allergenType", AllergenType.class)
                    : existing.type(),
                request.has("allergenName") ? request.name("allergenName") : existing.name(),
                request.has("reactionSeverity") ? request.requiredEnum("reactionSeverity", ReactionSeverity.class)
                    : existing.severity(),
                request.has("reactionDescription") ? request.text("reactionDescription") : existing.description(),
                request.has("onsetDate") ? request.onsetDate() : existing.onsetDate(),
                request.active(existing.active()), request.has("notes") ? request.text("notes") : existing.notes());
            if (changed.equals(existing))
            {
                return before;
            }
            allergy.update(changed, nextUpdate(before.updatedAt()));
            records.flush();
            recordEvent("patient_allergy", allergyId, "UPDATE");
            return allergy.toResponse();
        }));
    }

    List<PatientConditionResponse> listConditions(UUID patientId)
    {
        return cabinetAccess.executeRead(soleCabinet(), () -> reads.execute(status ->
        {
            records.requirePatient(patientId);
            var result = records.listConditions(patientId);
            recordEvent("medical_record", patientId, "VIEW");
            return result;
        }));
    }

    PatientConditionResponse createCondition(UUID patientId, PatientMedicalInformationRequest request)
    {
        return cabinetAccess.executeWrite(soleCabinet(), () -> writes.execute(status ->
        {
            request.requireAllowedFields(CONDITION_CREATE);
            patientLock.beforeClinicalWrite(patientId);
            var condition = new PatientCondition(patientId, request.name("conditionName"), request.shortNote(),
                currentAccount.requireId(), now());
            records.insert(condition);
            var saved = condition.toResponse();
            recordEvent("patient_condition", saved.id(), "CREATE");
            return saved;
        }));
    }

    PatientConditionResponse updateCondition(UUID patientId, UUID conditionId, PatientMedicalInformationRequest request)
    {
        return cabinetAccess.executeWrite(soleCabinet(), () -> writes.execute(status ->
        {
            request.requireAllowedFields(CONDITION_UPDATE);
            patientLock.beforeClinicalWrite(patientId);
            var condition = records.conditionForUpdate(patientId, conditionId);
            var before = condition.toResponse();
            String name = request.has("conditionName") ? request.name("conditionName") : before.conditionName();
            String note = request.has("note") ? request.shortNote() : before.note();
            boolean active = request.active(before.isActive());
            if (name.equals(before.conditionName()) && Objects.equals(note, before.note())
                && active == before.isActive())
            {
                return before;
            }
            condition.update(name, note, active, nextUpdate(before.updatedAt()));
            records.flush();
            recordEvent("patient_condition", conditionId, "UPDATE");
            return condition.toResponse();
        }));
    }

    List<String> suggestAllergens(AllergenType type, String language, String query)
    {
        return cabinetAccess.executeRead(soleCabinet(), () ->
        {
            if (type == null)
            {
                throw new PatientListingService.InvalidQuery();
            }
            var builtIns = PatientMedicalNameSuggestions.forLanguage(language).allergens(type);
            String term = searchTerm(query);
            return reads.execute(status -> records.suggestAllergens(type, builtIns, term));
        });
    }

    List<String> suggestConditions(String language, String query)
    {
        return cabinetAccess.executeRead(soleCabinet(), () ->
        {
            var builtIns = PatientMedicalNameSuggestions.forLanguage(language).conditions();
            String term = searchTerm(query);
            return reads.execute(status -> records.suggestConditions(builtIns, term));
        });
    }

    private static String searchTerm(String query)
    {
        return query == null ? "" : PatientMedicalInformationRequest.requireText(query.strip(), "q",
            PatientMedicalInformationRequest.NAME_LIMIT);
    }

    private UUID soleCabinet()
    {
        var cabinets = memberships.findAvailableCabinets(currentAccount.requireId());
        if (cabinets.isEmpty())
        {
            throw new AccessDeniedException("Cabinet access is denied");
        }
        if (cabinets.size() != 1)
        {
            throw new PatientCreationService.CabinetSelectionRequired();
        }
        return cabinets.getFirst();
    }

    private Instant now()
    {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private Instant nextUpdate(Instant previous)
    {
        Instant current = now();
        return current.isAfter(previous) ? current : previous.plus(1, ChronoUnit.MICROS);
    }

    private void recordEvent(String entityType, UUID id, String operation)
    {
        audit.recordEvent(TenantContext.requireCabinetId(), entityType, id, operation, null);
    }
}
