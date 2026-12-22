package com.docukore.cabinet.patient.medical;

import java.time.Instant;
import java.util.UUID;

/**
 * Minimal projection used to identify stored alerts for removal; not a clinical alerting API.
 *
 * @param id the stored alert identifier
 * @param description the stored alert description
 * @param isActive whether the legacy active flag is true
 * @param createdAt when the alert was recorded
 */
public record StoredMedicalAlert(UUID id, String description, boolean isActive, Instant createdAt)
{
}
