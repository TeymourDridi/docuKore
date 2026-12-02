package com.docukore.cabinet.appointment;

import java.time.LocalDate;

/**
 * Cabinet agenda setup and permission context for the current authenticated account.
 *
 * @param timeZone the configured region identifier, or null until initialized
 * @param today the current date in the cabinet zone, or null until initialized
 * @param canWrite whether the account currently has appointment write permission
 * @param canInitializeTimeZone whether the account may initialize or correct the zone
 */
public record AgendaContextResponse(
    String timeZone,
    LocalDate today,
    boolean canWrite,
    boolean canInitializeTimeZone)
{
}
