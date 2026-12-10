package com.docukore.cabinet.patient;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Thin authenticated routes; streams are authorized/audited before response headers or first byte. */
@RestController
@RequestMapping("/api/patients/{patientId}")
class PatientDocumentController
{
    /** Authorized metadata and protected stream access. */
    private final PatientDocumentService documents;
    /** Journaled publication orchestration. */
    private final PatientDocumentUploadService uploads;
    /** Accepted erasure status and retry requests. */
    private final PatientDocumentDeletionService deletions;

    PatientDocumentController(PatientDocumentService documents, PatientDocumentUploadService uploads,
                              PatientDocumentDeletionService deletions)
    {
        this.documents = documents;
        this.uploads = uploads;
        this.deletions = deletions;
    }

    @GetMapping("/documents")
    ResponseEntity<PatientDocumentPageResponse> list(@PathVariable UUID patientId,
        @RequestParam(defaultValue = "all") String scope, @RequestParam(required = false) UUID consultationId,
        @RequestParam(defaultValue = "false") boolean inactive, @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "20") int size)
    {
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
            .body(documents.list(patientId, consultationId, scope, inactive, page, size));
    }

    @PostMapping(value = "/documents/uploads", consumes = "application/json")
    ResponseEntity<PatientDocumentUploadService.Reservation> reserve(@PathVariable UUID patientId,
        @RequestBody PatientDocumentUploadService.ReservationRequest request)
    {
        return ResponseEntity.status(201).header("Cache-Control", "private, no-store")
            .body(uploads.reserve(patientId, request));
    }

    @PutMapping(value = "/documents/uploads/{uploadId}/content", consumes = "application/octet-stream")
    ResponseEntity<PatientDocumentResponse> upload(@PathVariable UUID patientId, @PathVariable UUID uploadId,
        @RequestHeader(value = "Content-Length", required = false) Long contentLength,
        @RequestHeader(value = "Content-Type", required = false) String contentType,
        jakarta.servlet.http.HttpServletRequest request) throws IOException
    {
        var result = uploads.upload(patientId, uploadId, contentType, contentLength, request.getInputStream());
        return ResponseEntity.status(result.replay() ? 200 : 201).header("Cache-Control", "private, no-store")
            .body(result.document());
    }

    @GetMapping("/documents/{documentId}")
    ResponseEntity<PatientDocumentResponse> get(@PathVariable UUID patientId, @PathVariable UUID documentId)
    {
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
            .body(documents.get(patientId, documentId));
    }

    @PatchMapping("/documents/{documentId}")
    ResponseEntity<PatientDocumentResponse> patch(@PathVariable UUID patientId, @PathVariable UUID documentId,
                                                 @RequestBody PatientDocumentService.Patch patch)
    {
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
            .body(documents.patch(patientId, documentId, patch));
    }

    @GetMapping("/documents/{documentId}/content")
    void content(@PathVariable UUID patientId, @PathVariable UUID documentId,
                 @RequestHeader(value = "Range", required = false) String range, HttpServletResponse response)
    {
        stream(patientId, documentId, range, false, response);
    }

    @GetMapping("/documents/{documentId}/download")
    void download(@PathVariable UUID patientId, @PathVariable UUID documentId,
                  @RequestHeader(value = "Range", required = false) String range, HttpServletResponse response)
    {
        stream(patientId, documentId, range, true, response);
    }

    private void stream(UUID patient, UUID document, String requestedRange, boolean download,
                        HttpServletResponse response)
    {
        var opened = documents.open(patient, document, requestedRange, download);
        try (var input = opened.stream())
        {
            response.setStatus(opened.range().partial() ? 206 : 200);
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Accept-Ranges", "bytes");
            response.setContentType(opened.document().mediaType());
            response.setContentLengthLong(opened.range().length());
            response.setHeader("Content-Disposition", (download ? ContentDisposition.attachment()
                : ContentDisposition.inline()).filename(opened.document().originalFilename(), StandardCharsets.UTF_8)
                .build().toString());
            if (opened.range().partial())
            {
                long end = opened.range().offset() + opened.range().length() - 1;
                response.setHeader("Content-Range", "bytes " + opened.range().offset() + "-"
                    + end + "/" + opened.document().fileSizeBytes());
            }
            var output = response.getOutputStream();
            byte[] buffer = new byte[64 * 1024];
            long remaining = opened.range().length();
            while (remaining > 0)
            {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0)
                {
                    throw new IOException("Original stream ended unexpectedly");
                }
                output.write(buffer, 0, read);
                remaining -= read;
            }
        } catch (IOException failure)
        {
            if (!response.isCommitted())
            {
                throw new PatientDocumentFailure("DOCUMENT_STORAGE_UNAVAILABLE", 503);
            }
            // A committed transport failure cannot be reported as a successful complete original.
            throw new PatientDocumentFailure("DOCUMENT_TRANSFER_INTERRUPTED", 503);
        }
    }

    @GetMapping("/deletion-operations/{operationId}")
    ResponseEntity<PatientDocumentDeletionStatus> status(@PathVariable UUID patientId, @PathVariable UUID operationId)
    {
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
            .body(deletions.status(patientId, operationId));
    }

    @PostMapping("/deletion-operations/{operationId}/retry")
    ResponseEntity<PatientDocumentDeletionStatus> retry(@PathVariable UUID patientId, @PathVariable UUID operationId)
    {
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
            .body(deletions.retry(patientId, operationId));
    }
}
