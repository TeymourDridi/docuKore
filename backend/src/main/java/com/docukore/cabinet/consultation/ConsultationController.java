package com.docukore.cabinet.consultation;

import com.docukore.cabinet.patient.ClinicalRecordNotFound;
import com.docukore.cabinet.patient.PatientDeletionService;
import com.docukore.cabinet.prescription.PrescriptionDesignContext;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** Patient-scoped consultation collection; authorization and persistence belong to the service. */
@RestController
@RequestMapping("/api/patients/{patientId}/consultations")
public class ConsultationController
{
    /** Application service for authorized consultation operations. */
    private final ConsultationService consultations;

    /** Permanent removal, independent of ordinary consultation editing. */
    private final PatientDeletionService deletion;

    public ConsultationController(ConsultationService consultations, PatientDeletionService deletion)
    {
        this.consultations = consultations;
        this.deletion = deletion;
    }

    @DeleteMapping("/{consultationId}")
    ResponseEntity<?> delete(@PathVariable UUID patientId, @PathVariable UUID consultationId)
    {
        try
        {
            var pending = deletion.deleteConsultation(patientId, consultationId);
            return pending == null ? ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
                : ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending);
        } catch (ClinicalRecordNotFound missing)
        {
            throw new ConsultationNotFound();
        }
    }

    @PostMapping
    ResponseEntity<ConsultationResponse> create(@PathVariable UUID patientId,
                                               @RequestBody CreateConsultationRequest request)
    {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(consultations.create(patientId, request));
    }

    @PatchMapping("/{consultationId}")
    ResponseEntity<ConsultationResponse> update(@PathVariable UUID patientId, @PathVariable UUID consultationId,
                                               @RequestBody UpdateConsultationRequest request)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(consultations.update(patientId, consultationId, request));
    }

    @GetMapping("/{consultationId}/prescription-context")
    ResponseEntity<PrescriptionDesignContext> prescriptionContext(@PathVariable UUID patientId,
        @PathVariable UUID consultationId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(consultations.prescriptionContext(patientId, consultationId));
    }

    @GetMapping
    ResponseEntity<ConsultationPageResponse> list(@PathVariable UUID patientId,
                                                 @RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "20") int size)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(consultations.list(patientId, page, size));
    }
}
