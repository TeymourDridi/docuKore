package com.docukore.cabinet.consultation;

import com.docukore.cabinet.access.CabinetSelectionRequired;
import com.docukore.cabinet.patient.ClinicalRecordNotFound;
import com.docukore.cabinet.patient.PatientDeletionService;
import com.docukore.cabinet.patient.PatientNotFound;
import com.docukore.tenant.TenantDeletionErrors;
import com.docukore.tenant.TenantDeletionReadiness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Verifies consultation and tenant-deletion MVC error contracts preserved across module decoupling. */
class ConsultationAndTenantErrorsMvcTest
{
    private ConsultationService consultations;
    private PatientDeletionService deletion;
    private MockMvc mvc;

    @BeforeEach
    void setUp()
    {
        consultations = mock(ConsultationService.class);
        deletion = mock(PatientDeletionService.class);
        mvc = MockMvcBuilders.standaloneSetup(new ConsultationController(consultations, deletion))
            .setControllerAdvice(new ConsultationErrors(), new TenantDeletionErrors())
            .build();
    }

    @Test
    void consultationDeleteMapsMissingClinicalRecordToConsultationNotFound() throws Exception
    {
        UUID patientId = UUID.randomUUID();
        UUID consultationId = UUID.randomUUID();
        when(deletion.deleteConsultation(patientId, consultationId)).thenThrow(new ClinicalRecordNotFound());

        mvc.perform(delete("/api/patients/{patientId}/consultations/{consultationId}", patientId, consultationId))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("CONSULTATION_NOT_FOUND"))
            .andExpect(jsonPath("$.message").value("Consultation not found."));
    }

    @Test
    void consultationRoutesPreservePatientNotFoundAndCabinetSelectionRequiredContracts() throws Exception
    {
        UUID patientId = UUID.randomUUID();
        when(consultations.list(patientId, 0, 20))
            .thenThrow(new PatientNotFound())
            .thenThrow(new CabinetSelectionRequired());

        mvc.perform(get("/api/patients/{patientId}/consultations", patientId))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("PATIENT_NOT_FOUND"))
            .andExpect(jsonPath("$.message").value("Patient not found."));

        mvc.perform(get("/api/patients/{patientId}/consultations", patientId))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CABINET_SELECTION_REQUIRED"))
            .andExpect(jsonPath("$.message").value("Select a cabinet before accessing patients."));
    }

    @Test
    void tenantDeletionErrorsProvidesFallbackForUnavailableReadiness() throws Exception
    {
        UUID patientId = UUID.randomUUID();
        UUID consultationId = UUID.randomUUID();
        when(deletion.deleteConsultation(patientId, consultationId))
            .thenThrow(new TenantDeletionReadiness.Unavailable());

        mvc.perform(delete("/api/patients/{patientId}/consultations/{consultationId}", patientId, consultationId))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.code").value("DELETION_UNAVAILABLE"))
            .andExpect(jsonPath("$.message").value("Record deletion is unavailable."));
    }
}
