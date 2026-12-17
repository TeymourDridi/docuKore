package com.docukore.cabinet.patient;

import org.springframework.data.repository.Repository;

import java.util.Optional;
import java.util.UUID;

/**
 * Repository for Patient entities.
 *
 * <p>Provides basic persistence operations for patients within a cabinet.
 * All operations are scoped to the current tenant context.</p>
 */
public interface PatientRepository extends Repository<Patient, UUID>, PatientListingQueries, PatientDetailQueries
{

    /**
     * Saves a patient.
     *
     * @param patient patient to save
     * @param <S>     patient subtype
     * @return saved patient
     */
    <S extends Patient> S save(S patient);

    /**
     * Finds a patient by ID.
     *
     * @param id patient ID
     * @return patient if found
     */
    Optional<Patient> findById(UUID id);
}