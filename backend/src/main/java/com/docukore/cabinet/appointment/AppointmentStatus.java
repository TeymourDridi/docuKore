package com.docukore.cabinet.appointment;

/**
 * The six persisted appointment statuses in the approved first-slice contract.
 */
enum AppointmentStatus
{
    /** Appointment is scheduled. */
    SCHEDULED,

    /** Patient has arrived. */
    ARRIVED,

    /** Appointment is in progress. */
    IN_PROGRESS,

    /** Appointment is completed. */
    COMPLETED,

    /** Patient did not attend the scheduled appointment. */
    NO_SHOW,

    /** Appointment was cancelled and no longer reserves its interval. */
    CANCELLED
}
