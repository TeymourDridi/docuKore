package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.PatientDeletionRepository.ClinicalRecord;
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
    /** Preview and alert reads do not hold a patient lock. */
    private final TransactionTemplate reads;
    /** Fresh statement snapshot after waiting for the exclusive patient lock. */
    private final TransactionTemplate writes;

    public PatientDeletionService(CabinetAuthorizationService authorization, CurrentAccount currentAccount,
            AuthorizedCabinetAccessWithPermissions cabinetAccess, PatientRecordLock lock,
            PatientDeletionRepository records, PatientMedicalInformationRepository medicalInformation,
            PatientDeletionConfirmation confirmations, AuditService audit,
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
                snapshot.medicalAlerts(), confirmations.issue(cabinetId, patientId, snapshot.fingerprint()));
        }));
    }

    void deletePatient(UUID patientId, String confirmationToken)
    {
        UUID cabinetId = soleCabinet();
        executeLocked(cabinetId, patientId, () ->
        {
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
    }

    void deleteClinicalRecord(UUID patientId, ClinicalRecord record, UUID childId)
    {
        UUID cabinetId = soleCabinet();
        executeLocked(cabinetId, patientId, () ->
        {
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
