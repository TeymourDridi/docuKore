package com.docukore.cabinet.patient.document;

import com.docukore.infrastructure.diagnostics.SafeFailureProjection;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Document diagnostics may show original code locations and bounded protocol fields, never upstream free text. */
public final class DocumentFailureProjection
{
    private DocumentFailureProjection()
    {
    }

    /**
     * Projects original frames and safe protocol metadata; never renders the raw throwable tree or source filenames.
     *
     * @param failure original or safely translated document failure
     * @return evidence for an authorized diagnostic output, never a replacement throwable
     */
    public static String render(Throwable failure)
    {
        return SafeFailureProjection.render(failure,
            node -> node instanceof S3Exception service ? S3DocumentDiagnostics.serviceFields(service) : null,
            node -> node instanceof DocumentStorageException storage ? storage.originalFailure() : null);
    }
}
