package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.PatientDeletionRepository.ClinicalRecord;
import com.docukore.cabinet.patient.PatientDocumentDeletionStatus.Target;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/** Permanently removes authorized patient records, preserving the audit trail in the same transaction. */
@Service
public class PatientDeletionService
{
    /** Bounded discovery from the authenticated account's available cabinets. */
    private final CabinetAuthorizationService authorization;
    /** Trusted authenticated actor. */
    private final CurrentAccount currentAccount;
    /** Fresh deletion authorization and trusted tenant resolution. */
    private final AuthorizedCabinetAccessWithPermissions cabinetAccess;
    /** Parent gate shared with existing clinical writers. */
    private final PatientRecordLock lock;
    /** Fixed deletion queries. */
    private final PatientDeletionRepository records;
    /** Nonlocking patient existence check for the stored-alert read. */
    private final PatientMedicalInformationRepository medicalInformation;
    /** Confirmation precondition for chart deletion. */
    private final PatientDeletionConfirmation confirmations;
    /** Append-only clinical audit. */
    private final AuditService audit;
    /** Durable erasure acceptance and progress. */
    private final PatientDocumentDeletionRepository documentDeletions;
    /** Accepted actor role retained for asynchronous completion audit. */
    private final com.docukore.cabinet.access.CabinetMembershipRepository memberships;
    /** Preview and alert reads do not hold a patient lock. */
    private final TransactionTemplate reads;
    /** Fresh statement snapshot after waiting for the exclusive patient lock. */
    private final TransactionTemplate writes;

    public PatientDeletionService(CabinetAuthorizationService authorization, CurrentAccount currentAccount,
            AuthorizedCabinetAccessWithPermissions cabinetAccess, PatientRecordLock lock,
            PatientDeletionRepository records, PatientMedicalInformationRepository medicalInformation,
            PatientDeletionConfirmation confirmations, AuditService audit,
            PatientDocumentDeletionRepository documentDeletions,
            com.docukore.cabinet.access.CabinetMembershipRepository memberships,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.authorization = authorization;
        this.currentAccount = currentAccount;
        this.cabinetAccess = cabinetAccess;
        this.lock = lock;
        this.records = records;
        this.medicalInformation = medicalInformation;
        this.confirmations = confirmations;
        this.audit = audit;
        this.documentDeletions = documentDeletions;
        this.memberships = memberships;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.writes = new TransactionTemplate(transactionManager);
        this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    PatientDeletionImpact impact(UUID patientId)
    {
        UUID cabinetId = soleCabinet();
        return cabinetAccess.executeDelete(cabinetId, () -> reads.execute(status ->
        {
            var snapshot = records.snapshot(patientId);
            return new PatientDeletionImpact(snapshot.consultations(), snapshot.allergies(), snapshot.conditions(),
                snapshot.medicalAlerts(), snapshot.documents(), snapshot.documentBytes(), snapshot.incompleteUploads(),
                confirmations.issue(cabinetId, patientId, snapshot.fingerprint()));
        }));
    }

    PatientDocumentDeletionStatus deletePatient(UUID patientId, String confirmationToken)
    {
        UUID cabinetId = soleCabinet();
        PatientDocumentDeletionStatus[] accepted = {null};
        executeLocked(cabinetId, patientId, () ->
        {
            var pending = documentDeletions.pending(patientId, Target.PATIENT, null, null);
            if (pending != null)
            {
                accepted[0] = pending;
                return;
            }
            if (confirmationToken == null || confirmationToken.isBlank())
            {
                throw new ConfirmationRequired();
            }
            var snapshot = records.snapshot(patientId);
            if (!confirmations.matches(confirmationToken, cabinetId, patientId, snapshot.fingerprint()))
            {
                throw new ConfirmationStale();
            }
            // Appointment creation holds FOR KEY SHARE on this same parent until commit.
            // Under READ COMMITTED this statement sees a creation that won the lock first.
            if (records.hasAppointmentHistory(patientId))
            {
                throw new HasAppointments();
            }
            if (documentDeletions.count(patientId, null) > 0)
            {
                accepted[0] = accept(cabinetId, patientId, Target.PATIENT, null, snapshot.fingerprint());
                return;
            }
            for (ClinicalRecord record : ClinicalRecord.values())
            {
                for (UUID removed : records.deleteClinicalRecords(patientId, record, null))
                {
                    audit.recordEvent(cabinetId, record.auditType(), removed, "DELETE", null);
                }
            }
            records.deletePatient(patientId);
            audit.recordEvent(cabinetId, "patient", patientId, "DELETE", null);
        });
        return accepted[0];
    }

    PatientDocumentDeletionStatus deleteClinicalRecord(UUID patientId, ClinicalRecord record, UUID childId)
    {
        UUID cabinetId = soleCabinet();
        PatientDocumentDeletionStatus[] accepted = {null};
        executeLocked(cabinetId, patientId, () ->
        {
            if (record == ClinicalRecord.CONSULTATION)
            {
                var pending = documentDeletions.pending(patientId, Target.CONSULTATION, childId, null);
                if (pending != null)
                {
                    accepted[0] = pending;
                    return;
                }
                if (documentDeletions.count(patientId, childId) > 0)
                {
                    accepted[0] = accept(cabinetId, patientId, Target.CONSULTATION, childId,
                        records.snapshot(patientId).fingerprint());
                    return;
                }
            } else
            {
                lock.requireNoPendingDeletion(patientId, null);
            }
            if (records.deleteClinicalRecords(patientId, record, childId).isEmpty())
            {
                throw switch (record)
                {
                    case CONSULTATION -> new ConsultationRepository.NotFound();
                    case ALLERGY -> new PatientMedicalInformationRepository.AllergyNotFound();
                    case CONDITION -> new PatientMedicalInformationRepository.ConditionNotFound();
                    case MEDICAL_ALERT -> new MedicalAlertNotFound();
                };
            }
            audit.recordEvent(cabinetId, record.auditType(), childId, "DELETE", null);
        });
        return accepted[0];
    }

    PatientDocumentDeletionStatus deleteDocument(UUID patientId, UUID documentId)
    {
        UUID cabinetId = soleCabinet();
        return cabinetAccess.executeDelete(cabinetId, () -> writes.execute(tx ->
        {
            lock.beforeDeletion(patientId);
            cabinetAccess.requireDelete(cabinetId);
            var file = documentDeletions.selectedFile(patientId, documentId);
            var pending = documentDeletions.pending(patientId, Target.DOCUMENT, file.consultationId(), documentId);
            return pending == null ? accept(cabinetId, patientId, Target.DOCUMENT, documentId, file.fingerprint())
                : pending;
        }));
    }

    private PatientDocumentDeletionStatus accept(UUID cabinetId, UUID patientId, Target target, UUID targetId,
        byte[] fingerprint)
    {
        UUID actor = currentAccount.requireId();
        String role = memberships.findActiveRole(cabinetId, actor).orElseThrow();
        var accepted = documentDeletions.accept(patientId, target, targetId, actor, role, fingerprint);
        audit.recordEvent(cabinetId, "document", accepted.id(), "UPDATE", null);
        return accepted;
    }

    List<StoredMedicalAlert> alerts(UUID patientId)
    {
        UUID cabinetId = soleCabinet();
        return cabinetAccess.executeDelete(cabinetId, () -> reads.execute(status ->
        {
            medicalInformation.requirePatient(patientId);
            var alerts = records.alerts(patientId);
            audit.recordEvent(cabinetId, "medical_record", patientId, "VIEW", null);
            return alerts;
        }));
    }

    private void executeLocked(UUID cabinetId, UUID patientId, Runnable operation)
    {
        cabinetAccess.executeDelete(cabinetId, () ->
        {
            writes.executeWithoutResult(status ->
            {
                lock.beforeDeletion(patientId);
                cabinetAccess.requireDelete(cabinetId);
                operation.run();
            });
            return null;
        });
    }

    private UUID soleCabinet()
    {
        return authorization.requireSoleAvailableCabinet(currentAccount.requireId());
    }

    /** Appointment history must remain attached to its patient. */
    static final class HasAppointments extends RuntimeException
    {
    }

    /** No confirmation precondition was supplied. */
    static final class ConfirmationRequired extends RuntimeException
    {
    }

    /** The confirmation is invalid or no longer matches the chart. */
    static final class ConfirmationStale extends RuntimeException
    {
    }

    /** The stored alert is absent from the authorized patient. */
    static final class MedicalAlertNotFound extends RuntimeException
    {
    }
}
