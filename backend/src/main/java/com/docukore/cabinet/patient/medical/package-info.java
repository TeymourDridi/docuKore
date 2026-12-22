/**
 * Patient clinical entries managed outside consultations: allergies, chronic conditions and medical alerts.
 *
 * <p>Owns their persistence mappings, request validation, name suggestions, application services, DTOs and the
 * medical-information HTTP controller. Foreign keys refer to the core patient identity in
 * {@code com.docukore.cabinet.patient}; the package uses the patient lock, detail lookup and deletion services
 * instead of defining its own patient entity or repository. HTTP failures are mapped by the patient error advice.
 */
package com.docukore.cabinet.patient.medical;
