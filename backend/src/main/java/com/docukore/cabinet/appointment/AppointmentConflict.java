package com.docukore.cabinet.appointment;

import java.sql.SQLException;

/** A write violated the trusted appointment interval exclusion constraint or pending patient erasure guard. */
final class AppointmentConflict extends RuntimeException
{
    AppointmentConflict()
    {
    }

    AppointmentConflict(SQLException failure)
    {
        super("Appointment interval conflict", failure);
    }
}
