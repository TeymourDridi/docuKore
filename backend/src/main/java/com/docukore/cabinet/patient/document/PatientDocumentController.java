package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.PatientDocumentService.Category;
import com.docukore.cabinet.patient.PatientDeletionService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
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
public class PatientDocumentController
{
    /** Authorized metadata and protected stream access. */
    private final PatientDocumentService documents;
    /** Journaled publication orchestration. */
    private final PatientDocumentUploadService uploads;
    /** Accepted erasure status and retry requests. */
    private final PatientDocumentDeletionService deletions;
    /** Patient-level document deletion admission. */
    private final PatientDeletionService deletion;

    public PatientDocumentController(PatientDocumentService documents, PatientDocumentUploadService uploads,
                                     PatientDocumentDeletionService deletions, PatientDeletionService deletion)
    {
        this.documents = documents;
        this.uploads = uploads;
        this.deletions = deletions;
        this.deletion = deletion;
    }

    @DeleteMapping("/documents/{documentId}")
    ResponseEntity<PatientDocumentDeletionStatus> deleteDocument(@PathVariable UUID patientId,
        @PathVariable UUID documentId)
    {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
            .body(deletion.deleteDocument(patientId, documentId));
    }

    @GetMapping("/documents")
    ResponseEntity<PatientDocumentPageResponse> list(@PathVariable UUID patientId,
        @RequestParam(defaultValue = "all") String scope, @RequestParam(required = false) UUID consultationId,
        @RequestParam(defaultValue = "false") boolean inactive, @RequestParam(required = false) Category category,
        @RequestParam(required = false) Category excludedCategory, @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "20") int size)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
            .body(documents.list(patientId, consultationId, scope, inactive, category, excludedCategory, page, size));
    }

    @PostMapping(value = "/documents/uploads", consumes = "application/json")
    ResponseEntity<PatientDocumentUploadService.Reservation> reserve(@PathVariable UUID patientId,
        @RequestBody PatientDocumentUploadService.ReservationRequest request)
    {
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore().cachePrivate())
            .body(uploads.reserve(patientId, request));
    }

    @PutMapping(value = "/documents/uploads/{uploadId}/content", consumes = "application/octet-stream")
    ResponseEntity<PatientDocumentResponse> upload(@PathVariable UUID patientId, @PathVariable UUID uploadId,
        @RequestHeader(value = "Content-Length", required = false) Long contentLength,
        @RequestHeader(value = "Content-Type", required = false) String contentType,
        HttpServletRequest request) throws IOException
    {
        var result = uploads.upload(patientId, uploadId, contentType, contentLength, request.getInputStream());
        return ResponseEntity.status(result.replay() ? 200 : 201).cacheControl(CacheControl.noStore().cachePrivate())
            .body(result.document());
    }

    @GetMapping("/documents/{documentId}")
    ResponseEntity<PatientDocumentResponse> get(@PathVariable UUID patientId, @PathVariable UUID documentId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
            .body(documents.get(patientId, documentId));
    }

    @PatchMapping("/documents/{documentId}")
    ResponseEntity<PatientDocumentResponse> patch(@PathVariable UUID patientId, @PathVariable UUID documentId,
                                                 @RequestBody PatientDocumentService.Patch patch)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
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
        String stage = "PREPARE_RESPONSE";
        try (var input = opened.stream())
        {
            response.setStatus(opened.range().partial() ? 206 : 200);
            response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().cachePrivate().getHeaderValue());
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
                stage = "READ_STREAM";
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0)
                {
                    throw new IOException("Original stream ended unexpectedly");
                }
                stage = "WRITE_RESPONSE";
                output.write(buffer, 0, read);
                remaining -= read;
            }
            stage = "CLOSE_READER";
        } catch (IOException | DocumentStorageException failure)
        {
            boolean committed = response.isCommitted();
            opened.trace().at(stage);
            opened.trace().failed("DOCUMENT_TRANSFER_INTERRUPTED", committed ? "RESPONSE_COMMITTED"
                : "BEFORE_RESPONSE_COMMIT", failure);
            RuntimeException translated = failure instanceof IOException io
                ? PatientDocumentFailure.storageUnavailable(io) : (DocumentStorageException) failure;
            if (committed)
            {
                throw PatientDocumentFailure.interrupted(translated);
            }
            // Discard buffered bytes and document headers only. Keep cookies, security headers and request correlation.
            response.resetBuffer();
            response.setContentLengthLong(-1);
            response.setContentType(null);
            response.setHeader("Content-Disposition", null);
            response.setHeader("Content-Range", null);
            response.setHeader("Accept-Ranges", null);
            throw translated;
        }
    }

    @GetMapping("/deletion-operations/{operationId}")
    ResponseEntity<PatientDocumentDeletionStatus> status(@PathVariable UUID patientId, @PathVariable UUID operationId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
            .body(deletions.status(patientId, operationId));
    }

    @PostMapping("/deletion-operations/{operationId}/retry")
    ResponseEntity<PatientDocumentDeletionStatus> retry(@PathVariable UUID patientId, @PathVariable UUID operationId)
    {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
            .body(deletions.retry(patientId, operationId));
    }
}
