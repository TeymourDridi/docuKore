package com.docukore.cabinet.patient.document;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.HashSet;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/** Exact-key S3 observations; a negative listing cannot prove an outstanding mutation has finished. */
final class S3DocumentArtifacts
{
    /** Nonclinical immutable identity copied by S3 from multipart initiation to the completed object. */
    static final String ATTEMPT_TAG = "attempt-id";
    /** Installation-owned transport. */
    private final S3Client client;
    /** Trusted private bucket. */
    private final String bucket;

    S3DocumentArtifacts(S3Client client, String bucket)
    {
        this.client = client;
        this.bucket = bucket;
    }

    boolean proves(OriginalDocumentStorage.Candidate candidate, OriginalDocumentStorage.ProviderCall call)
    {
        String key = candidate.key();
        // Pre-single-dispatch keys/calls without a verifiable physical attempt must stay pending.
        if (candidate.attemptId() == null || !key.endsWith("/" + candidate.attemptId()) || call.phase() == null)
        {
            return false;
        }
        String upload = call.uploadId();
        return switch (call.phase())
        {
            case "CREATE" -> call.partNumber() == null && hasCreatedUpload(key, upload);
            case "UPLOAD_PART" -> upload != null && !upload.isBlank() && call.partNumber() != null
                && call.partNumber() >= 1 && call.partNumber() <= 10_000 && hasPart(key, upload, call.partNumber());
            case "COMPLETE" -> upload != null && !upload.isBlank() && call.partNumber() == null
                && (hasAttempt(key, null, candidate)
                    || versions(key, (version, marker) -> !marker && hasAttempt(key, version, candidate)));
            default -> false;
        };
    }

    private boolean hasCreatedUpload(String key, String uploadId)
    {
        if (uploadId != null)
        {
            return !uploadId.isBlank() && uploads(key, uploadId::equals);
        }
        // The attempt key authorizes one CREATE. Multiple different sessions contradict single dispatch.
        var observed = new HashSet<String>();
        boolean ambiguous = uploads(key, id -> observed.add(id) && observed.size() > 1);
        return !ambiguous && observed.size() == 1;
    }

    private boolean hasPart(String key, String uploadId, int number)
    {
        Integer marker = null;
        try
        {
            do
            {
                var page = client.listParts(ListPartsRequest.builder().bucket(bucket).key(key).uploadId(uploadId)
                    .partNumberMarker(marker).build());
                if (!key.equals(page.key()) || !uploadId.equals(page.uploadId()))
                {
                    return false;
                }
                for (var part : page.parts())
                {
                    if (Integer.valueOf(number).equals(part.partNumber()) && part.eTag() != null
                        && !part.eTag().isBlank())
                    {
                        return true;
                    }
                }
                if (!Boolean.TRUE.equals(page.isTruncated()))
                {
                    return false;
                }
                Integer next = page.nextPartNumberMarker();
                if (next == null || next <= (marker == null ? 0 : marker))
                {
                    throw ProtectedDocumentFiles.unavailable();
                }
                marker = next;
            } while (true);
        } catch (S3Exception error)
        {
            if (missing(error, "NoSuchUpload"))
            {
                return false;
            }
            throw error;
        }
    }

    private boolean hasAttempt(String key, String version, OriginalDocumentStorage.Candidate candidate)
    {
        var object = headIfPresent(key, version);
        return object != null && belongsTo(candidate, object);
    }

    static boolean belongsTo(OriginalDocumentStorage.Candidate candidate, HeadObjectResponse object)
    {
        return candidate.attemptId().toString().equals(object.metadata().get(ATTEMPT_TAG));
    }

    static boolean sameVersion(String expected, HeadObjectResponse object)
    {
        return versionId(expected).equals(versionId(object.versionId()));
    }

    /**
     * Reads a specific object without treating a provider error as an integrity mismatch.
     * @param key trusted attempt key
     * @param version exact completed version, or null for the current unversioned object
     * @return provider headers and attempt metadata, never object bytes
     */
    HeadObjectResponse head(String key, String version)
    {
        return Objects.requireNonNull(client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key)
            .versionId(version).build()));
    }

    private HeadObjectResponse headIfPresent(String key, String version)
    {
        try
        {
            return head(key, version);
        } catch (S3Exception error)
        {
            if (missing(error, "NoSuchVersion") || missing(error, "NoSuchKey") || missing(error, "NotFound"))
            {
                return null;
            }
            throw error;
        }
    }

    void erase(OriginalDocumentStorage.Candidate candidate)
    {
        String key = candidate.key();
        uploads(key, id ->
        {
            try
            {
                client.abortMultipartUpload(AbortMultipartUploadRequest.builder().bucket(bucket).key(key)
                    .uploadId(id).build());
            } catch (S3Exception error)
            {
                if (!missing(error, "NoSuchUpload"))
                {
                    throw error;
                }
            }
            return false;
        });
        versions(key, (version, marker) ->
        {
            if (!marker)
            {
                var object = headIfPresent(key, version);
                if (object == null)
                {
                    return false; // The final listing must still prove absence.
                }
                requireOwnedVersion(candidate, version, object);
            }
            removeVersion(key, version);
            return false;
        });
        // Also handle a current unversioned object not reported as a version. Never issue a blind key-only DELETE.
        var current = headIfPresent(key, null);
        if (current != null)
        {
            String version = versionId(current.versionId());
            requireOwnedVersion(candidate, version, current);
            removeVersion(key, version);
        }
        if (uploads(key, id -> true) || versions(key, (version, marker) -> true) || headIfPresent(key, null) != null)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }

    private static void requireOwnedVersion(OriginalDocumentStorage.Candidate candidate, String version,
        HeadObjectResponse object)
    {
        // A wrong or missing attempt tag is not evidence that this journal owns these bytes.
        if (!belongsTo(candidate, object) || !sameVersion(version, object))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }

    private void removeVersion(String key, String version)
    {
        // The literal null version is an identity; an absent version parameter would create another delete marker.
        client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).versionId(version).build());
    }

    private boolean uploads(String key, Predicate<String> visit)
    {
        String keyMarker = null;
        String idMarker = null;
        var request = ListMultipartUploadsRequest.builder().bucket(bucket).prefix(key);
        var page = client.listMultipartUploads(request.build());
        while (true)
        {
            var current = page;
            boolean more = Objects.requireNonNull(current.isTruncated());
            if (more)
            {
                checkNext(keyMarker, idMarker, current.nextKeyMarker(), current.nextUploadIdMarker());
                keyMarker = current.nextKeyMarker();
                idMarker = current.nextUploadIdMarker();
                // Resolve the cursor before the consumer aborts the upload serving as that cursor.
                page = client.listMultipartUploads(request.keyMarker(keyMarker).uploadIdMarker(idMarker).build());
            }
            for (var upload : current.uploads())
            {
                if (key.equals(upload.key()))
                {
                    if (upload.uploadId() == null || upload.uploadId().isBlank())
                    {
                        throw ProtectedDocumentFiles.unavailable();
                    }
                    if (visit.test(upload.uploadId()))
                    {
                        return true;
                    }
                }
            }
            if (!more)
            {
                return false;
            }
        }
    }

    private boolean versions(String key, BiPredicate<String, Boolean> visit)
    {
        String keyMarker = null;
        String idMarker = null;
        var request = ListObjectVersionsRequest.builder().bucket(bucket).prefix(key);
        var page = client.listObjectVersions(request.build());
        while (true)
        {
            var current = page;
            boolean more = Objects.requireNonNull(current.isTruncated());
            if (more)
            {
                checkNext(keyMarker, idMarker, current.nextKeyMarker(), current.nextVersionIdMarker());
                keyMarker = current.nextKeyMarker();
                idMarker = current.nextVersionIdMarker();
                // Do not invalidate the service's continuation version when permanently deleting the current page.
                page = client.listObjectVersions(request.keyMarker(keyMarker).versionIdMarker(idMarker).build());
            }
            for (var object : current.versions())
            {
                if (key.equals(object.key()) && visit.test(versionId(object.versionId()), false))
                {
                    return true;
                }
            }
            for (var marker : current.deleteMarkers())
            {
                if (key.equals(marker.key()) && visit.test(versionId(marker.versionId()), true))
                {
                    return true;
                }
            }
            if (!more)
            {
                return false;
            }
        }
    }

    private static String versionId(String version)
    {
        return version == null ? "null" : version;
    }

    private static boolean missing(S3Exception error, String expectedCode)
    {
        String code = error.awsErrorDetails() == null ? null : error.awsErrorDetails().errorCode();
        return expectedCode.equals(code) || (error.statusCode() == 404 && code == null);
    }

    private static void checkNext(String key, String id, String nextKey, String nextId)
    {
        // Without a delimiter these listings advance by individual artifacts, not rolled-up key prefixes.
        if (nextKey == null || nextKey.isBlank() || nextId == null || nextId.isBlank()
            || (nextKey.equals(key) && nextId.equals(id)))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }
}
