package com.docukore.cabinet.patient.medical;

import com.docukore.cabinet.patient.PatientDeletionRepository.ClinicalRecord;
import com.docukore.cabinet.patient.PatientDeletionService;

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

import java.util.List;
import java.util.UUID;

/** Patient-scoped medical information and cabinet-scoped name suggestions. */
@RestController
@RequestMapping("/api/patients")
public class PatientMedicalInformationController
{
    /** Authorized application operations. */
    private final PatientMedicalInformationService medicalInformation;

    /** Permanent removal, independent of reversible activity changes. */
    private final PatientDeletionService deletion;

    public PatientMedicalInformationController(PatientMedicalInformationService medicalInformation,
                                               PatientDeletionService deletion)
    {
        this.medicalInformation = medicalInformation;
        this.deletion = deletion;
    }

    @DeleteMapping("/{patientId}/allergies/{allergyId}")
    ResponseEntity<Void> deleteAllergy(@PathVariable UUID patientId, @PathVariable UUID allergyId)
    {
        deletion.deleteClinicalRecord(patientId, ClinicalRecord.ALLERGY, allergyId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @DeleteMapping("/{patientId}/conditions/{conditionId}")
    ResponseEntity<Void> deleteCondition(@PathVariable UUID patientId, @PathVariable UUID conditionId)
    {
        deletion.deleteClinicalRecord(patientId, ClinicalRecord.CONDITION, conditionId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/{patientId}/medical-alerts")
    ResponseEntity<List<StoredMedicalAlert>> listStoredAlerts(@PathVariable UUID patientId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(deletion.alerts(patientId));
    }

    @DeleteMapping("/{patientId}/medical-alerts/{alertId}")
    ResponseEntity<Void> deleteStoredAlert(@PathVariable UUID patientId, @PathVariable UUID alertId)
    {
        deletion.deleteClinicalRecord(patientId, ClinicalRecord.MEDICAL_ALERT, alertId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/{patientId}/allergies")
    ResponseEntity<List<PatientAllergyResponse>> listAllergies(@PathVariable UUID patientId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(medicalInformation.listAllergies(patientId));
    }

    @PostMapping("/{patientId}/allergies")
    ResponseEntity<PatientAllergyResponse> createAllergy(@PathVariable UUID patientId,
                                                       @RequestBody PatientMedicalInformationRequest request)
    {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(medicalInformation.createAllergy(patientId, request));
    }

    @PatchMapping("/{patientId}/allergies/{allergyId}")
    ResponseEntity<PatientAllergyResponse> updateAllergy(@PathVariable UUID patientId, @PathVariable UUID allergyId,
                                                       @RequestBody PatientMedicalInformationRequest request)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(medicalInformation.updateAllergy(patientId, allergyId, request));
    }

    @GetMapping("/{patientId}/conditions")
    ResponseEntity<List<PatientConditionResponse>> listConditions(@PathVariable UUID patientId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(medicalInformation.listConditions(patientId));
    }

    @PostMapping("/{patientId}/conditions")
    ResponseEntity<PatientConditionResponse> createCondition(@PathVariable UUID patientId,
                                                           @RequestBody PatientMedicalInformationRequest request)
    {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(medicalInformation.createCondition(patientId, request));
    }

    @PatchMapping("/{patientId}/conditions/{conditionId}")
    ResponseEntity<PatientConditionResponse> updateCondition(@PathVariable UUID patientId,
                                                           @PathVariable UUID conditionId,
                                                           @RequestBody PatientMedicalInformationRequest request)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(medicalInformation.updateCondition(patientId, conditionId, request));
    }

    @GetMapping("/allergy-name-suggestions")
    ResponseEntity<List<String>> suggestAllergens(@RequestParam(required = false) AllergenType type,
                                                 @RequestParam(required = false) String lang,
                                                 @RequestParam(required = false) String q)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(medicalInformation.suggestAllergens(type, lang, q));
    }

    @GetMapping("/condition-name-suggestions")
    ResponseEntity<List<String>> suggestConditions(@RequestParam(required = false) String lang,
                                                  @RequestParam(required = false) String q)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(medicalInformation.suggestConditions(lang, q));
    }
}
