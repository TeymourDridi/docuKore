package com.docukore.cabinet.patient;

import org.springframework.modulith.NamedInterface;

/** Missing or foreign clinical child record during permanent deletion without exposing identifiers. */
@NamedInterface(name = "chart", propagate = false)
public final class ClinicalRecordNotFound extends RuntimeException
{
}
