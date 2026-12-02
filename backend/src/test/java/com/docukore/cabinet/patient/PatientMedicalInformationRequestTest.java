package com.docukore.cabinet.patient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Shared allergy and condition name validation. */
class PatientMedicalInformationRequestTest
{
    @ParameterizedTest
    @ValueSource(strings = {"   ", "\t\n", "  ", "  ", " \t  \n", "\u0085"})
    void rejectsNamesThatContainOnlyWhitespace(String value)
    {
        for (String field : List.of("allergenName", "conditionName"))
        {
            var request = new PatientMedicalInformationRequest(Map.of(field, value));
            var error = assertThrows(PatientMedicalInformationRequest.InvalidInput.class, () -> request.name(field));
            assertEquals(field, error.field());
        }
    }

    @Test
    void keepsInternalSpacesAndExistingStrippingForValidNames()
    {
        var request = new PatientMedicalInformationRequest(Map.of(
            "allergenName", "  Fictional food allergy  ",
            "conditionName", "\tFictional chronic condition\n"));
        assertEquals("Fictional food allergy", request.name("allergenName"));
        assertEquals("Fictional chronic condition", request.name("conditionName"));
    }

    @Test
    void preservesNonbreakingSpacesInNamesWithVisibleText()
    {
        var request = new PatientMedicalInformationRequest(Map.of("conditionName", "  Fictional condition "));
        assertEquals(" Fictional condition", request.name("conditionName"));
    }
}
