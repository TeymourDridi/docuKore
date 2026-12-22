package com.docukore.cabinet.patient.document;

import com.docukore.infrastructure.diagnostics.RedactedPersistenceFailure;

import java.sql.SQLException;

/** JDBC failure whose original (including rejected tuples) cannot reach a general-purpose throwable renderer. */
public final class PatientDocumentPersistenceFailure extends RedactedPersistenceFailure
{
    /**
     * Create a document or clinical-deletion persistence failure with a privately retained driver exception.
     *
     * @param clinicalDeletion selects the existing clinical-record deletion message
     * @param original driver rejection retained for the private document projection, not for printStackTrace
     */
    public PatientDocumentPersistenceFailure(boolean clinicalDeletion, SQLException original)
    {
        super(clinicalDeletion, original);
    }

    SQLException originalFailure()
    {
        return retainedSqlFailure();
    }
}
