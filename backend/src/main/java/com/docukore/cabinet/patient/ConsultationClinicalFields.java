package com.docukore.cabinet.patient;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.math.BigDecimal;
import java.util.Set;

/**
 * Optional clinical observations on an encounter, independent of date and note.
 *
 * @param motif reason for the encounter
 * @param symptoms reported symptoms
 * @param medicalObservations general observations and recent history
 * @param clinicalExamination exam findings
 * @param bloodPressure pressure in the notation entered
 * @param heartRate pulse in beats per minute
 * @param temperatureC temperature in degrees Celsius
 * @param weightKg body weight in kilograms
 * @param diagnosis diagnosis or hypothesis
 * @param treatment treatment or management plan
 * @param recommendations advice given
 * @param followUp follow-up plan, as text
 */
@Embeddable
record ConsultationClinicalFields(
    @Column(name = "motif", columnDefinition = "text") String motif,
    @Column(name = "symptoms", columnDefinition = "text") String symptoms,
    @Column(name = "medical_observations", columnDefinition = "text") String medicalObservations,
    @Column(name = "clinical_examination", columnDefinition = "text") String clinicalExamination,
    @Column(name = "blood_pressure", length = 32) String bloodPressure,
    @Column(name = "heart_rate") Integer heartRate,
    @Column(name = "temperature_c", precision = 4, scale = 1) BigDecimal temperatureC,
    @Column(name = "weight_kg", precision = 6, scale = 2) BigDecimal weightKg,
    @Column(name = "diagnosis", columnDefinition = "text") String diagnosis,
    @Column(name = "treatment", columnDefinition = "text") String treatment,
    @Column(name = "recommendations", columnDefinition = "text") String recommendations,
    @Column(name = "follow_up", columnDefinition = "text") String followUp)
{
    /** Names accepted in the flat JSON object. */
    static final Set<String> NAMES = Set.of("motif", "symptoms", "medicalObservations", "clinicalExamination",
        "bloodPressure", "heartRate", "temperatureC", "weightKg", "diagnosis", "treatment", "recommendations",
        "followUp");
    /** A legacy or date-only row has no structured data. */
    static final ConsultationClinicalFields EMPTY = new ConsultationClinicalFields(
        null, null, null, null, null, null, null, null, null, null, null, null);
    /** Maximum temperature magnitude that fits the chosen storage precision. */
    private static final BigDecimal MAX_TEMPERATURE = new BigDecimal("999.9");
    /** Smallest positive weight representable at two decimal places. */
    private static final BigDecimal MIN_WEIGHT = new BigDecimal("0.01");
    /** Maximum weight that fits the chosen storage precision. */
    private static final BigDecimal MAX_WEIGHT = new BigDecimal("9999.99");

    ConsultationClinicalFields merge(ConsultationRequestFields fields)
    {
        return new ConsultationClinicalFields(
            text(fields, "motif", motif),
            text(fields, "symptoms", symptoms),
            text(fields, "medicalObservations", medicalObservations),
            text(fields, "clinicalExamination", clinicalExamination),
            fields.has("bloodPressure") ? fields.text("bloodPressure", 32) : bloodPressure,
            fields.has("heartRate") ? parseHeartRate(fields) : heartRate,
            fields.has("temperatureC")
                ? decimal(fields, "temperatureC", MAX_TEMPERATURE.negate(), MAX_TEMPERATURE, 1) : temperatureC,
            fields.has("weightKg") ? decimal(fields, "weightKg", MIN_WEIGHT, MAX_WEIGHT, 2) : weightKg,
            text(fields, "diagnosis", diagnosis),
            text(fields, "treatment", treatment),
            text(fields, "recommendations", recommendations),
            text(fields, "followUp", followUp));
    }

    private static String text(ConsultationRequestFields fields, String field, String before)
    {
        return fields.has(field) ? fields.text(field, ConsultationRequestFields.NARRATIVE_LIMIT) : before;
    }

    private static Integer parseHeartRate(ConsultationRequestFields fields)
    {
        BigDecimal value = decimal(fields, "heartRate", BigDecimal.ONE, BigDecimal.valueOf(Integer.MAX_VALUE), 0);
        return value == null ? null : value.intValueExact();
    }

    private static BigDecimal decimal(ConsultationRequestFields fields, String field, BigDecimal min, BigDecimal max,
                                      int scale)
    {
        Object value = fields.values().get(field);
        if (value == null)
        {
            return null;
        }
        if (!(value instanceof BigDecimal number) || number.compareTo(min) < 0 || number.compareTo(max) > 0
            || number.stripTrailingZeros().scale() > scale)
        {
            throw new PatientCreationService.InvalidInput(field);
        }
        return number.stripTrailingZeros().setScale(scale);
    }

    @Override
    public String toString()
    {
        return "ConsultationClinicalFields[redacted]";
    }
}
