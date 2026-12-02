package com.docukore.cabinet.patient;

/**
 * Complete clinical counts and an opaque confirmation for the current patient chart.
 *
 * @param consultations consultations in the chart
 * @param allergies active and inactive allergies
 * @param conditions active and inactive chronic conditions
 * @param medicalAlerts all stored medical alerts
 * @param confirmationToken a precondition for chart deletion, not an authorization credential
 */
record PatientDeletionImpact(long consultations, long allergies, long conditions, long medicalAlerts,
                             String confirmationToken)
{
}
