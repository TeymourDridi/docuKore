package com.docukore.cabinet.appointment;

import java.sql.SQLException;

/** The tenant has not been upgraded or appointment persistence is unavailable. */
final class AppointmentUnavailable extends RuntimeException
{
    AppointmentUnavailable()
    {
    }

    AppointmentUnavailable(SQLException failure)
    {
        super("Appointment persistence is unavailable", failure);
    }
}
