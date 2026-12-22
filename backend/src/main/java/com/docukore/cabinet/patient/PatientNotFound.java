package com.docukore.cabinet.patient;

import org.springframework.modulith.NamedInterface;

/** Indistinguishable missing/foreign patient failure without retaining the supplied identifier. */
@NamedInterface(name = "chart", propagate = false)
public final class PatientNotFound extends RuntimeException
{
}
