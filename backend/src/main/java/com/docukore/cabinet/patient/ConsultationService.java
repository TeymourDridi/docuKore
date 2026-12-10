package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetMembershipRepository;
import com.docukore.cabinet.prescription.PrescriptionDesignContext;
import com.docukore.cabinet.prescription.PrescriptionDesignService;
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
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Authorizes and audits consultation operations in the authenticated account's sole available cabinet. */
@Service
public class ConsultationService
{
    /** Four-digit calendar date, time and a mandatory UTC designator or numeric offset. */
    private static final Pattern OFFSET_DATE_TIME = Pattern.compile(
        "(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2}(\\.[0-9]{1,9})?)?(Z|[+-][0-9]{2}:[0-9]{2})");

    /** Platform memberships used for bounded cabinet discovery. */
    private final CabinetMembershipRepository memberships;
    /** Existing permission and trusted tenant gateway. */
    private final AuthorizedCabinetAccessWithPermissions cabinetAccess;
    /** Authenticated account, never supplied by the request. */
    private final CurrentAccount currentAccount;
    /** Persistence and bounded history queries. */
    private final ConsultationRepository consultations;
    /** Parent gate coordinating clinical writes with chart deletion. */
    private final PatientRecordLock patientLock;
    /** Existing mandatory append-only audit service. */
    private final AuditService audit;
    /** Owner-only design context, separate from ordinary consultation permissions. */
    private final PrescriptionDesignService prescriptions;
    /** Application clock for consultation date validation and record timestamps. */
    private final Clock clock;
    /** Writable transaction opened after tenant authorization. */
    private final TransactionTemplate writes;
    /** A read-only snapshot keeps the existence, page and count queries consistent. */
    private final TransactionTemplate reads;

    public ConsultationService(CabinetMembershipRepository memberships,
                               AuthorizedCabinetAccessWithPermissions cabinetAccess,
                               CurrentAccount currentAccount, ConsultationRepository consultations,
                               PatientRecordLock patientLock, AuditService audit,
                               PrescriptionDesignService prescriptions, Clock clock,
                               @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.memberships = memberships;
        this.cabinetAccess = cabinetAccess;
        this.currentAccount = currentAccount;
        this.consultations = consultations;
        this.patientLock = patientLock;
        this.audit = audit;
        this.prescriptions = prescriptions;
        this.clock = clock;
        this.writes = new TransactionTemplate(transactionManager);
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    ConsultationResponse create(UUID patientId, CreateConsultationRequest request)
    {
        return cabinetAccess.executeWrite(soleCabinet(), () -> writes.execute(status ->
        {
            patientLock.beforeClinicalWrite(patientId);
            Instant now = clock.instant();
            ConsultationRequestFields fields = request.fields();
            fields.requireEditableFields();
            Instant date = parseConsultationDate(fields.text("consultationDate", 35), now);
            String note = fields.text("note", ConsultationRequestFields.NARRATIVE_LIMIT);
            ConsultationClinicalFields clinical = ConsultationClinicalFields.EMPTY.merge(fields);
            ConsultationResponse saved = consultations.insert(new Consultation(patientId, date, note,
                now.truncatedTo(ChronoUnit.MICROS), clinical));
            audit.recordEvent(TenantContext.requireCabinetId(), "consultation", saved.id(), "CREATE", null);
            return saved;
        }));
    }

    ConsultationResponse update(UUID patientId, UUID consultationId, UpdateConsultationRequest request)
    {
        return cabinetAccess.executeWrite(soleCabinet(), () -> writes.execute(status ->
        {
            ConsultationRequestFields fields = request.fields();
            fields.requireEditableFields();
            patientLock.beforeClinicalWrite(patientId);
            patientLock.requireNoPendingDeletion(patientId, consultationId);
            Consultation consultation = consultations.findForUpdate(patientId, consultationId);
            ConsultationResponse before = consultation.toResponse();
            Instant now = clock.instant();
            Instant date = fields.has("consultationDate")
                ? parseConsultationDate(fields.text("consultationDate", 35), now) : before.consultationDate();
            String note = fields.has("note") ? fields.text("note", ConsultationRequestFields.NARRATIVE_LIMIT)
                : before.note();
            ConsultationClinicalFields clinical = before.clinicalFields().merge(fields);
            if (date.equals(before.consultationDate()) && Objects.equals(note, before.note())
                && clinical.equals(before.clinicalFields()))
            {
                return before;
            }
            Instant updatedAt = now.truncatedTo(ChronoUnit.MICROS);
            // Keep effective edits distinguishable even within the same stored microsecond.
            if (!updatedAt.isAfter(before.updatedAt()))
            {
                updatedAt = before.updatedAt().plus(1, ChronoUnit.MICROS);
            }
            consultation.update(date, note, updatedAt, clinical);
            ConsultationResponse saved = consultations.flushAndRead(consultation);
            audit.recordEvent(TenantContext.requireCabinetId(), "consultation", saved.id(), "UPDATE", null);
            return saved;
        }));
    }

    ConsultationPageResponse list(UUID patientId, int page, int size)
    {
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE)
        {
            throw new PatientListingService.InvalidQuery();
        }
        return cabinetAccess.executeRead(soleCabinet(), () -> reads.execute(status ->
        {
            consultations.requirePatient(patientId);
            ConsultationPageResponse result = consultations.findPage(patientId, page, size);
            audit.recordEvent(TenantContext.requireCabinetId(), "medical_record", patientId, "VIEW", null);
            return result;
        }));
    }

    PrescriptionDesignContext prescriptionContext(UUID patientId, UUID consultationId)
    {
        return prescriptions.consultationContext(() ->
        {
            consultations.requirePatient(patientId);
            consultations.requireConsultation(patientId, consultationId);
            audit.recordEvent(TenantContext.requireCabinetId(), "medical_record", patientId, "VIEW", null);
        });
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

    private static Instant parseConsultationDate(String raw, Instant now)
    {
        if (raw == null || !OFFSET_DATE_TIME.matcher(raw).matches())
        {
            throw new PatientCreationService.InvalidInput("consultationDate");
        }
        try
        {
            Instant date = OffsetDateTime.parse(raw).toInstant();
            if (date.isAfter(now))
            {
                throw new PatientCreationService.InvalidInput("consultationDate");
            }
            return date.truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException ignored)
        {
            throw new PatientCreationService.InvalidInput("consultationDate");
        }
    }
}
