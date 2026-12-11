package com.docukore.cabinet.patient.document;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.MultipartUpload;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Exercises provider receipts, repeatable bounded upload, multipart recovery and exact-key erasure. */
class S3OriginalDocumentStorageTest
{
    /** Isolated fictional S3 scratch root. */
    @TempDir
    Path temporary;

    @Test
    void observerLeavesThrownCreateAndCompleteUncertain() throws Exception
    {
        S3Client client = mock(S3Client.class);
        var storage = storage(client);
        var events = new ArrayList<String>();
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void before(String phase, String handle)
            {
                events.add("before:" + phase + ":" + handle);
            }

            @Override
            public void beforePart(String handle, int number)
            {
                events.add("before:UPLOAD_PART:" + handle + ":" + number);
            }

            @Override
            public void succeeded(String phase, String handle)
            {
                events.add("succeeded:" + phase + ":" + handle);
            }
        };
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
            .thenThrow(new IllegalStateException("uncertain"));
        assertThrows(DocumentStorageException.class, () -> storage.stage(
            new ByteArrayInputStream(DocumentTestFiles.png()), storage.prepare(UUID.randomUUID(), UUID.randomUUID()),
            null, observer));
        assertEquals(List.of("before:STAGE:null", "before:CREATE:null"), events);
        events.clear();
        doReturn(CreateMultipartUploadResponse.builder().uploadId("fictional-session").build())
            .when(client).createMultipartUpload(any(CreateMultipartUploadRequest.class));
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
            UploadPartResponse.builder().eTag("fictional").build());
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
            .thenThrow(new IllegalStateException("uncertain"));
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null, observer))
        {
            assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, staged));
            Thread.currentThread().interrupt();
            try
            {
                assertThrows(DocumentStorageException.class, staged::close);
            } finally
            {
                Thread.interrupted();
            }
            assertTrue(Files.exists(staged.path()));
        }
        assertEquals(List.of("before:STAGE:null", "before:CREATE:null", "succeeded:CREATE:fictional-session",
            "before:UPLOAD_PART:fictional-session:1", "succeeded:UPLOAD_PART:fictional-session",
            "before:COMPLETE:fictional-session"), events);
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    }

    @Test
    void nominalCompletionWithoutAnEtagLeavesTheExactCallPending() throws Exception
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(
            CreateMultipartUploadResponse.builder().uploadId("session").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
            UploadPartResponse.builder().eTag("part-etag").build());
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenReturn(
            CompleteMultipartUploadResponse.builder().build());
        var pending = new AtomicReference<String>();
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void before(String phase, String handle)
            {
                pending.set(phase);
            }

            @Override
            public void succeeded(String phase, String handle)
            {
                pending.set(null);
            }
        };
        try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null, observer))
        {
            assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, staged));
        }
        assertEquals("COMPLETE", pending.get());
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        verify(client, never()).headObject(any(HeadObjectRequest.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNVERSIONED", "NULL_VERSION", "ZERO", "SHORT", "NO_LENGTH", "WRONG_ATTEMPT",
                            "NO_ATTEMPT", "WRONG_VERSION", "MISSING", "HEAD_TIMEOUT"})
    void verifiesStoredBytesAndAttemptOnlyAfterDurableCompletion(String result) throws Exception
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        byte[] bytes = DocumentTestFiles.png();
        String version = switch (result)
        {
            case "UNVERSIONED" -> null;
            case "NULL_VERSION" -> "null";
            default -> "completed-version";
        };
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(
            CreateMultipartUploadResponse.builder().uploadId("session").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
            UploadPartResponse.builder().eTag("part").build());
        var events = new ArrayList<String>();
        var journal = new DocumentTransferObserver()
        {
            @Override
            public void before(String phase, String upload)
            {
                if ("COMPLETE".equals(phase))
                {
                    events.add("before:" + upload);
                }
            }

            @Override
            public void succeeded(String phase, String upload)
            {
                if ("COMPLETE".equals(phase))
                {
                    events.add("succeeded:" + upload);
                }
            }
        };
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenAnswer(call ->
        {
            events.add("complete");
            return CompleteMultipartUploadResponse.builder().versionId(version).eTag("object").build();
        });
        when(client.headObject(any(HeadObjectRequest.class))).thenAnswer(call ->
        {
            var request = call.getArgument(0, HeadObjectRequest.class);
            assertEquals("fictional-private-bucket", request.bucket());
            assertEquals(candidate.key(), request.key());
            assertEquals(version, request.versionId());
            events.add("head");
            var head = HeadObjectResponse.builder().versionId(version).contentLength((long) bytes.length)
                .metadata(Map.of("attempt-id", candidate.attemptId().toString()));
            return switch (result)
            {
                case "ZERO" -> head.contentLength(0L).build();
                case "SHORT" -> head.contentLength(bytes.length - 1L).build();
                case "NO_LENGTH" -> head.contentLength(null).build();
                case "WRONG_ATTEMPT" -> head.metadata(Map.of("attempt-id", UUID.randomUUID().toString())).build();
                case "NO_ATTEMPT" -> head.metadata(Map.of()).build();
                case "WRONG_VERSION" -> head.versionId("different-version").build();
                case "MISSING" -> throw missingObject();
                case "HEAD_TIMEOUT" -> throw software.amazon.awssdk.core.exception.SdkClientException.builder()
                    .cause(new java.net.SocketTimeoutException()).build();
                default -> head.build();
            };
        });
        try (var staged = storage.stage(new ByteArrayInputStream(bytes), candidate, null, journal))
        {
            if ("UNVERSIONED".equals(result) || "NULL_VERSION".equals(result))
            {
                assertEquals(new OriginalDocumentStorage.Receipt(OriginalDocumentStorage.Provider.S3,
                    candidate.key(), version), storage.publish(candidate, staged));
            } else
            {
                var failure = assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, staged));
                assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
                assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, staged));
            }
        }
        assertEquals(List.of("before:session", "complete", "succeeded:session", "head"), events);
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void uploadsExactBytesWithRepeatableBodyAndReopensVersionedRange() throws Exception
    {
        S3Client client = mock(S3Client.class);
        // A recognizable short tail across the actual 5 MiB boundary exposes wrong offsets and part lengths.
        int boundary = 5 * 1024 * 1024;
        byte[] bytes = java.util.Arrays.copyOf(DocumentTestFiles.png(), boundary + 13);
        java.util.Arrays.fill(bytes, boundary - 4, bytes.length, (byte) 0x5a);
        List<byte[]> uploads = new ArrayList<>();
        var storage = storage(client);
        var cabinetId = UUID.randomUUID();
        var attemptId = UUID.randomUUID();
        var candidate = storage.prepare(cabinetId, attemptId);
        assertEquals("originals/" + cabinetId + "/" + attemptId, candidate.key());
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(
            CreateMultipartUploadResponse.builder().uploadId("fictional-upload").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenAnswer(invocation ->
        {
            RequestBody body = invocation.getArgument(1);
            try (InputStream first = body.contentStreamProvider().newStream();
                 InputStream retry = body.contentStreamProvider().newStream())
            {
                byte[] sent = first.readAllBytes();
                assertArrayEquals(sent, retry.readAllBytes());
                assertEquals(sent.length, body.optionalContentLength().orElseThrow());
                assertEquals((long) sent.length, invocation.getArgument(0, UploadPartRequest.class).contentLength());
                uploads.add(sent);
            }
            var request = invocation.getArgument(0, UploadPartRequest.class);
            assertEquals(uploads.size(), request.partNumber());
            assertEquals("fictional-upload", request.uploadId());
            assertEquals(candidate.key(), request.key());
            return UploadPartResponse.builder().eTag("fictional-etag-" + request.partNumber()).build();
        });
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenAnswer(call ->
        {
            var request = call.getArgument(0, CompleteMultipartUploadRequest.class);
            assertEquals("fictional-private-bucket", request.bucket());
            assertEquals(candidate.key(), request.key());
            assertEquals("fictional-upload", request.uploadId());
            assertNull(request.ifNoneMatch());
            assertNull(request.ifMatch());
            var parts = request.multipartUpload().parts();
            assertEquals(List.of(1, 2), parts.stream().map(part -> part.partNumber()).toList());
            assertEquals(List.of("fictional-etag-1", "fictional-etag-2"), parts.stream().map(part -> part.eTag())
                .toList());
            return CompleteMultipartUploadResponse.builder().versionId("fictional-version").eTag("object-etag").build();
        });
        when(client.headObject(any(HeadObjectRequest.class))).thenAnswer(call ->
        {
            var request = call.getArgument(0, HeadObjectRequest.class);
            assertEquals("fictional-version", request.versionId());
            assertEquals(candidate.key(), request.key());
            return HeadObjectResponse.builder().versionId("fictional-version").contentLength((long) bytes.length)
                .metadata(Map.of("attempt-id", attemptId.toString())).build();
        });
        OriginalDocumentStorage.Receipt receipt;
        Path payload;
        try (var staged = storage.stage(new ByteArrayInputStream(bytes), candidate, null))
        {
            payload = staged.path();
            org.mockito.Mockito.verify(client, org.mockito.Mockito.never())
                .completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
            assertEquals(2, uploads.size(), "Bulk transfer must finish outside parent transaction");
            receipt = storage.publish(candidate, staged);
            assertBusy(() -> storage.cleanScratch(candidate, () ->
            {
                throw new AssertionError("Publication fence entered before staged close");
            }));
        }
        var denied = new IllegalStateException("fictional publish fence");
        assertSame(denied, assertThrows(IllegalStateException.class, () -> storage.cleanScratch(candidate, () ->
        {
            throw denied;
        })));
        assertTrue(Files.exists(payload));
        storage.cleanScratch(candidate, () ->
        {
        });
        assertTrue(Files.notExists(payload));
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
        assertArrayEquals(java.util.Arrays.copyOf(bytes, boundary), uploads.getFirst());
        assertArrayEquals(java.util.Arrays.copyOfRange(bytes, boundary, bytes.length), uploads.getLast());
        assertEquals("fictional-version", receipt.version());
        when(client.getObject(any(GetObjectRequest.class))).thenAnswer(invocation ->
        {
            GetObjectRequest request = invocation.getArgument(0);
            assertEquals(receipt.key(), request.key());
            assertEquals(receipt.version(), request.versionId());
            assertEquals("bytes=2-5", request.range());
            return new ResponseInputStream<>(GetObjectResponse.builder().contentLength(4L)
                .contentRange("bytes 2-5/" + bytes.length).build(),
                new ByteArrayInputStream(java.util.Arrays.copyOfRange(bytes, 2, 6)));
        });
        try (var stream = storage(client).open(receipt, 2, 4))
        {
            assertArrayEquals(java.util.Arrays.copyOfRange(bytes, 2, 6), stream.readAllBytes());
        }
    }

    @Test
    void restartDeleteRemovesEveryExactVersionMarkerAndMultipartButNotPrefixSibling() throws Exception
    {
        S3Client client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        List<String> deleted = new ArrayList<>();
        List<String> aborted = new ArrayList<>();
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(
            CreateMultipartUploadResponse.builder().uploadId("staged-session").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
            UploadPartResponse.builder().eTag("fictional").build());
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenReturn(
            uploadPage().uploads(
                MultipartUpload.builder().key(candidate.key()).uploadId("unfinished").build(),
                MultipartUpload.builder().key(candidate.key()).uploadId("staged-session").build(),
                MultipartUpload.builder().key(candidate.key() + "-sibling").uploadId("unrelated").build()).build(),
            uploadPage().build(), uploadPage().build());
        when(client.abortMultipartUpload(any(AbortMultipartUploadRequest.class))).thenAnswer(invocation ->
        {
            AbortMultipartUploadRequest request = invocation.getArgument(0);
            aborted.add(request.uploadId());
            return software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse.builder().build();
        });
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(
            versionPage().versions(
                ObjectVersion.builder().key(candidate.key()).versionId("old").build(),
                ObjectVersion.builder().key(candidate.key()).versionId("new").build(),
                ObjectVersion.builder().key(candidate.key() + "-sibling").versionId("unrelated").build())
                .deleteMarkers(DeleteMarkerEntry.builder().key(candidate.key()).versionId("marker").build()).build(),
            versionPage().build(), versionPage().build());
        when(client.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(invocation ->
        {
            DeleteObjectRequest request = invocation.getArgument(0);
            assertEquals(candidate.key(), request.key());
            deleted.add(request.versionId());
            return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder().build();
        });
        when(client.headObject(any(HeadObjectRequest.class))).thenAnswer(call ->
        {
            var request = call.getArgument(0, HeadObjectRequest.class);
            assertEquals(candidate.key(), request.key());
            if (request.versionId() == null || deleted.contains(request.versionId()))
            {
                throw missingObject();
            }
            return HeadObjectResponse.builder().versionId(request.versionId())
                .metadata(Map.of("attempt-id", candidate.attemptId().toString())).build();
        });
        var restarted = storage(client);
        Path payload;
        try (var stage = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null))
        {
            payload = stage.path();
            var busy = assertThrows(DocumentStorageException.class, () -> restarted.cleanAttempt(candidate,
                () -> org.junit.jupiter.api.Assertions.fail("Fence entered under another writer"), () ->
                {
                }));
            assertEquals(DocumentStorageException.Code.WRITER_BUSY, busy.code());
            assertTrue(Files.exists(payload));
        }
        assertTrue(Files.exists(payload));
        restarted.cleanAttempt(candidate, () -> null, () ->
        {
        });
        assertTrue(Files.notExists(payload));
        assertEquals(List.of("unfinished", "staged-session"), aborted);
        assertEquals(List.of("old", "new", "marker"), deleted);
    }

    @Test
    void paginatesExactKeyVersionsAndMultipartAndPropagatesRetentionFailure()
    {
        S3Client client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var firstUploadAborted = new AtomicBoolean();
        var firstVersionDeleted = new AtomicBoolean();
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenAnswer(invocation ->
        {
            if (invocation.getArgument(0, ListMultipartUploadsRequest.class).keyMarker() != null)
            {
                assertFalse(firstUploadAborted.get(), "The continuation upload must exist when used as a cursor");
                return uploadPage().build();
            }
            return uploadPage().isTruncated(true).nextKeyMarker(candidate.key())
                .nextUploadIdMarker("next-session").uploads(MultipartUpload.builder().key(candidate.key())
                    .uploadId("next-session").build()).build();
        });
        when(client.abortMultipartUpload(any(AbortMultipartUploadRequest.class))).thenAnswer(invocation ->
        {
            firstUploadAborted.set(true);
            return software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse.builder().build();
        });
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenAnswer(invocation ->
        {
            if (invocation.getArgument(0, ListObjectVersionsRequest.class).keyMarker() != null)
            {
                assertFalse(firstVersionDeleted.get(), "The continuation version must exist when used as a cursor");
                return versionPage().versions(ObjectVersion.builder().key(candidate.key())
                    .versionId("locked").build()).build();
            }
            return versionPage().isTruncated(true).nextKeyMarker(candidate.key())
                .nextVersionIdMarker("next-version").versions(ObjectVersion.builder().key(candidate.key())
                    .versionId("next-version").build()).build();
        });
        when(client.headObject(any(HeadObjectRequest.class))).thenAnswer(call -> HeadObjectResponse.builder()
            .versionId(call.getArgument(0, HeadObjectRequest.class).versionId())
            .metadata(Map.of("attempt-id", candidate.attemptId().toString())).build());
        when(client.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(invocation ->
        {
            if ("locked".equals(invocation.getArgument(0, DeleteObjectRequest.class).versionId()))
            {
                throw S3Exception.builder().statusCode(403).message("private-retention-canary").build();
            }
            firstVersionDeleted.set(true);
            return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder().build();
        });
        var failure = assertThrows(DocumentStorageException.class,
            () -> storage.cleanAttempt(candidate, () -> null, () ->
            {
            }));
        assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
        org.mockito.Mockito.verify(client).listMultipartUploads(org.mockito.ArgumentMatchers.argThat(
            (ListMultipartUploadsRequest request) -> "next-session".equals(request.uploadIdMarker())));
        org.mockito.Mockito.verify(client).listObjectVersions(org.mockito.ArgumentMatchers.argThat(
            (ListObjectVersionsRequest request) -> "next-version".equals(request.versionIdMarker())));
    }

    @Test
    void createWithoutAHandleRequiresOneUnambiguousSessionAcrossAllPages()
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var ambiguous = new AtomicBoolean(true);
        var erased = new AtomicBoolean();
        var settled = new AtomicBoolean();
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, ListMultipartUploadsRequest.class);
            assertEquals(candidate.key(), request.prefix());
            var page = uploadPage();
            if (request.keyMarker() == null && !erased.get())
            {
                return page.isTruncated(true).nextKeyMarker(candidate.key()).nextUploadIdMarker("session")
                    .uploads(MultipartUpload.builder().key(candidate.key()).uploadId("session").build()).build();
            }
            String key = ambiguous.get() ? candidate.key() : candidate.key() + "-sibling";
            return page.uploads(MultipartUpload.builder().key(key).uploadId("other").build()).build();
        });
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(
            versionPage().build());
        when(client.headObject(any(HeadObjectRequest.class))).thenThrow(missingObject());
        when(client.abortMultipartUpload(any(AbortMultipartUploadRequest.class))).thenAnswer(invocation ->
        {
            assertTrue(settled.get(), "Erased the only CREATE evidence before settlement");
            var request = invocation.getArgument(0, AbortMultipartUploadRequest.class);
            assertEquals(candidate.key(), request.key());
            assertEquals("session", request.uploadId());
            erased.set(true);
            return software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse.builder().build();
        });
        var call = new OriginalDocumentStorage.ProviderCall("CREATE", null, null);
        assertUnproven(() -> storage.cleanAttempt(candidate, () -> call, () -> settled.set(true)));
        assertFalse(settled.get());
        assertFalse(erased.get());
        ambiguous.set(false);
        storage.cleanAttempt(candidate, () -> call, () -> settled.set(true));
        assertTrue(erased.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"uploads", "versions", "uploads-no-status", "versions-no-status"})
    void incompletePageBoundariesCannotConfirmAllArtifactsOfTheSameKey(String listing)
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var noUploads = uploadPage().build();
        var noVersions = versionPage().build();
        // With only a key marker, the next request can skip every remaining entry for that key.
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenReturn(
            "uploads".equals(listing) ? uploadPage().isTruncated(true)
                .nextKeyMarker(candidate.key()).uploads(MultipartUpload.builder().key(candidate.key())
                    .uploadId("first").build()).build()
                : "uploads-no-status".equals(listing) ? ListMultipartUploadsResponse.builder().build() : noUploads,
            noUploads);
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(
            "versions".equals(listing) ? versionPage().isTruncated(true)
                .nextKeyMarker(candidate.key()).versions(ObjectVersion.builder().key(candidate.key())
                    .versionId("first").build()).build()
                : "versions-no-status".equals(listing) ? ListObjectVersionsResponse.builder().build() : noVersions,
            noVersions);
        when(client.headObject(any(HeadObjectRequest.class))).thenThrow(missingObject());
        assertThrows(DocumentStorageException.class, () -> storage.cleanAttempt(candidate, () -> null, () ->
        {
        }));
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void unpublishedClosePreservesScratchAndMultipartForTheFencedCleaner() throws Exception
    {
        S3Client client = mock(S3Client.class);
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(
            CreateMultipartUploadResponse.builder().uploadId("private-replay").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
            UploadPartResponse.builder().eTag("fictional").build());
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        Path payload;
        try (var stage = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null))
        {
            payload = stage.path();
        }
        assertTrue(Files.exists(payload));
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never())
            .completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPLOAD_PART", "COMPLETE"})
    void lostWriterAndRecoveryAcknowledgementsKeepEvidenceUntilDurablySettled(String phase) throws Exception
    {
        S3Client client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var metadata = new AtomicReference<Map<String, String>>();
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, CreateMultipartUploadRequest.class);
            metadata.set(request.metadata());
            return CreateMultipartUploadResponse.builder().uploadId("session").build();
        });
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenReturn(
            UploadPartResponse.builder().eTag("part-etag").build());
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenReturn(
            CompleteMultipartUploadResponse.builder().versionId("version").eTag("object-etag").build());
        var pending = new AtomicReference<OriginalDocumentStorage.ProviderCall>();
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void before(String operation, String handle)
            {
                if (!"STAGE".equals(operation))
                {
                    pending.set(new OriginalDocumentStorage.ProviderCall(operation, handle, null));
                }
            }

            @Override
            public void beforePart(String handle, int number)
            {
                pending.set(new OriginalDocumentStorage.ProviderCall("UPLOAD_PART", handle, number));
            }

            @Override
            public void succeeded(String operation, String handle)
            {
                assertEquals(operation, pending.get().phase());
                if (operation.equals(phase))
                {
                    throw new IllegalStateException("fictional lost acknowledgement");
                }
                pending.set(null);
            }
        };
        assertThrows(RuntimeException.class, () ->
        {
            try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate,
                null, observer))
            {
                try
                {
                    storage.publish(candidate, staged);
                } finally
                {
                    assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, staged));
                }
            }
        });
        if (phase.equals("COMPLETE"))
        {
            verify(client).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        }
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        var visible = new AtomicBoolean();
        var erased = new AtomicBoolean();
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, ListMultipartUploadsRequest.class);
            assertEquals(candidate.key(), request.prefix());
            var page = uploadPage();
            if (!erased.get() && !phase.equals("COMPLETE") && (visible.get() || phase.equals("UPLOAD_PART")))
            {
                page.uploads(MultipartUpload.builder().key(candidate.key()).uploadId("session").build());
            } else
            {
                page.uploads(MultipartUpload.builder().key(candidate.key() + "0").uploadId("sibling").build());
            }
            return page.build();
        });
        when(client.listParts(any(ListPartsRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, ListPartsRequest.class);
            assertEquals(candidate.key(), request.key());
            assertEquals("session", request.uploadId());
            return ListPartsResponse.builder().key(candidate.key()).uploadId("session")
                .parts(Part.builder().partNumber(visible.get() ? 1 : 2).eTag("part-etag").build()).build();
        });
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenAnswer(invocation ->
        {
            var page = versionPage();
            if (phase.equals("COMPLETE") && !erased.get())
            {
                var request = invocation.getArgument(0, ListObjectVersionsRequest.class);
                if (request.keyMarker() == null)
                {
                    return page.isTruncated(true).nextKeyMarker(candidate.key()).nextVersionIdMarker("marker")
                        .deleteMarkers(DeleteMarkerEntry.builder().key(candidate.key()).versionId("marker").build())
                        .build();
                }
                assertEquals(candidate.key(), request.keyMarker());
                assertEquals("marker", request.versionIdMarker());
                page.versions(ObjectVersion.builder().key(candidate.key()).versionId("version").build());
            }
            return page.build();
        });
        when(client.headObject(any(HeadObjectRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, HeadObjectRequest.class);
            assertEquals(candidate.key(), request.key());
            if (!phase.equals("COMPLETE") || erased.get() || request.versionId() == null)
            {
                throw missingObject(); // A current delete marker hides the actual historical completion version.
            }
            assertEquals("version", request.versionId());
            return HeadObjectResponse.builder().versionId("version")
                .metadata(visible.get() ? metadata.get() : Map.of()).build();
        });
        when(client.abortMultipartUpload(any(AbortMultipartUploadRequest.class))).thenAnswer(invocation ->
        {
            assertEquals("session", invocation.getArgument(0, AbortMultipartUploadRequest.class).uploadId());
            assertNull(pending.get(), "Erased proof before the journal committed");
            erased.set(true);
            return software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse.builder().build();
        });
        var deletedVersions = new ArrayList<String>();
        when(client.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, DeleteObjectRequest.class);
            assertEquals(candidate.key(), request.key());
            assertNull(pending.get(), "Erased proof before the journal committed");
            deletedVersions.add(request.versionId());
            erased.set(deletedVersions.containsAll(List.of("marker", "version")));
            return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder().build();
        });
        var restarted = storage(client);
        var busy = assertThrows(DocumentStorageException.class, () -> restarted.cleanAttempt(candidate, pending::get,
            () -> org.junit.jupiter.api.Assertions.fail("Unrelated evidence acknowledged")));
        assertEquals(DocumentStorageException.Code.SETTLEMENT_UNKNOWN, busy.code());
        visible.set(true);
        var lost = new IllegalStateException("fictional journal write failure");
        assertSame(lost, assertThrows(IllegalStateException.class, () -> restarted.cleanAttempt(candidate, pending::get,
            () ->
            {
                throw lost;
            })));
        assertFalse(erased.get());
        restarted.cleanAttempt(candidate, pending::get, () -> pending.set(null));
        assertTrue(erased.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "unversioned"})
    void fencedErasureRefusesAVersionWithAnotherAttemptIdEvenAtTheExactKey(String mode)
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenReturn(uploadPage().build());
        var page = versionPage();
        if ("version".equals(mode))
        {
            page.versions(ObjectVersion.builder().key(candidate.key()).versionId("foreign").build());
        }
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(page.build());
        when(client.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
            .versionId("version".equals(mode) ? "foreign" : null)
            .metadata(Map.of("attempt-id", UUID.randomUUID().toString())).build());
        assertThrows(DocumentStorageException.class, () -> storage.cleanAttempt(candidate, () -> null, () ->
        {
            throw new AssertionError("No outstanding call to acknowledge");
        }));
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unversionedErasureTargetsOnlyTheObservedNullVersionAndNeverAddsDeleteMarkers(boolean listed)
    {
        S3Client client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenReturn(
            uploadPage().build());
        var exists = new AtomicBoolean(true);
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenAnswer(invocation ->
        {
            var page = versionPage();
            if (listed && exists.get())
            {
                page.versions(ObjectVersion.builder().key(candidate.key()).build());
            }
            return page.build();
        });
        when(client.headObject(any(HeadObjectRequest.class))).thenAnswer(invocation ->
        {
            if (!exists.get())
            {
                throw missingObject();
            }
            return HeadObjectResponse.builder().metadata(Map.of("attempt-id", candidate.attemptId().toString()))
                .build();
        });
        when(client.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(invocation ->
        {
            exists.set(false);
            return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder().build();
        });
        storage.cleanAttempt(candidate, () -> null, () ->
        {
        });
        storage.cleanAttempt(candidate, () -> null, () ->
        {
        });
        assertFalse(exists.get());
        verify(client).deleteObject(org.mockito.ArgumentMatchers.argThat((DeleteObjectRequest request) ->
            candidate.key().equals(request.key()) && "null".equals(request.versionId())));
        verify(client, never()).deleteObject(org.mockito.ArgumentMatchers.argThat((DeleteObjectRequest request) ->
            request.versionId() == null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPLOAD_PART", "COMPLETE"})
    void unavailableSettlementProbeKeepsOutstandingCallPendingWithoutErasure(String phase)
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class)))
            .thenThrow(S3Exception.builder().statusCode(403).build());
        when(client.listParts(any(ListPartsRequest.class)))
            .thenThrow(new java.io.UncheckedIOException(new java.net.SocketTimeoutException()));
        when(client.headObject(any(HeadObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(503).build());
        var call = new OriginalDocumentStorage.ProviderCall(phase, "CREATE".equals(phase) ? null : "session",
            "UPLOAD_PART".equals(phase) ? 1 : null);
        assertUnproven(() -> storage.cleanAttempt(candidate, () -> call, () ->
        {
            throw new AssertionError("Acknowledged an unobservable operation");
        }));
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        verify(client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void neitherAReceiptNorAnUnfencedAbortCanInitiateAnErasure()
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        assertThrows(DocumentStorageException.class, () -> storage.delete(candidate.receipt()));
        assertThrows(DocumentStorageException.class, () -> storage.abort(candidate));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void mismatchedAttemptCannotStageOrEraseEvenWithNoOutstandingProviderCall() throws Exception
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        UUID cabinet = UUID.randomUUID();
        UUID reserved = UUID.randomUUID();
        var candidate = storage.prepare(cabinet, reserved);
        assertEquals(reserved, candidate.attemptId());
        assertEquals("originals/" + cabinet + "/" + reserved, candidate.key());
        var other = candidate.withOwnership(UUID.randomUUID(), candidate.ownerId(), candidate.instanceId());
        assertThrows(DocumentStorageException.class, () -> storage.stage(
            new ByteArrayInputStream(DocumentTestFiles.png()), other, null));
        assertThrows(DocumentStorageException.class, () -> storage.eraseAfterSettlement(other, () -> null, call ->
        {
            throw new AssertionError("Recorded settlement under the wrong guard");
        }));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void wrongUploadIdWrongPartAndMissingIdentitiesDoNotSettleAPaginatedPartCall()
    {
        var client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var mode = new AtomicReference<>("wrong-upload");
        var acknowledged = new AtomicBoolean();
        when(client.listParts(any(ListPartsRequest.class))).thenAnswer(invocation ->
        {
            var request = invocation.getArgument(0, ListPartsRequest.class);
            assertEquals(candidate.key(), request.key());
            assertEquals("wanted", request.uploadId());
            var page = ListPartsResponse.builder().key(candidate.key()).uploadId("wanted");
            if (request.partNumberMarker() == null)
            {
                return page.parts(Part.builder().partNumber(1).eTag("part-one").build())
                    .isTruncated(true).nextPartNumberMarker(1).build();
            }
            assertEquals(1, request.partNumberMarker());
            return page.uploadId("wrong-upload".equals(mode.get()) ? "other" : "wanted")
                .parts(Part.builder().partNumber("wrong-part".equals(mode.get()) ? 3 : 2).eTag("etag").build())
                .build();
        });
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenReturn(
            uploadPage().build());
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(
            versionPage().build());
        when(client.headObject(any(HeadObjectRequest.class))).thenThrow(missingObject());
        var call = new OriginalDocumentStorage.ProviderCall("UPLOAD_PART", "wanted", 2);
        Runnable ack = () -> acknowledged.set(true);
        assertUnproven(() -> storage.cleanAttempt(candidate, () -> call, ack));
        mode.set("wrong-part");
        assertUnproven(() -> storage.cleanAttempt(candidate, () -> call, ack));
        assertUnproven(() -> storage.cleanAttempt(candidate,
            () -> new OriginalDocumentStorage.ProviderCall("UPLOAD_PART", "wanted", null), ack));
        assertUnproven(() -> storage.cleanAttempt(candidate,
            () -> new OriginalDocumentStorage.ProviderCall("UPLOAD_PART", null, 2), ack));
        assertFalse(acknowledged.get());
        mode.set("exact");
        storage.cleanAttempt(candidate, () -> call, ack);
        assertTrue(acknowledged.get());
    }

    private static ListMultipartUploadsResponse.Builder uploadPage()
    {
        return ListMultipartUploadsResponse.builder().isTruncated(false);
    }

    private static ListObjectVersionsResponse.Builder versionPage()
    {
        return ListObjectVersionsResponse.builder().isTruncated(false);
    }

    private static RuntimeException missingObject()
    {
        return S3Exception.builder().statusCode(404).build();
    }

    private static void assertUnproven(Runnable operation)
    {
        assertEquals(DocumentStorageException.Code.SETTLEMENT_UNKNOWN,
            assertThrows(DocumentStorageException.class, operation::run).code());
    }

    private static void assertBusy(Runnable operation)
    {
        assertEquals(DocumentStorageException.Code.WRITER_BUSY,
            assertThrows(DocumentStorageException.class, operation::run).code());
    }

    @Test
    void protocolPartSizingDoesNotIntroduceTenThousandPartArtificialCeiling()
    {
        long fiveMiB = 5L * 1024 * 1024;
        assertEquals(fiveMiB, S3OriginalDocumentStorage.partSize(1));
        long size = fiveMiB * 25_000;
        long part = S3OriginalDocumentStorage.partSize(size);
        assertTrue(part > fiveMiB);
        assertTrue((size - 1) / part + 1 <= 10_000);
        assertTrue(part <= 5L * 1024 * 1024 * 1024);
    }

    @Test
    void sanitizedProviderFailureKeepsDurableCandidateAndDoesNotAbortUncertainMultipart() throws Exception
    {
        S3Client client = mock(S3Client.class);
        var storage = storage(client);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenReturn(
            CreateMultipartUploadResponse.builder().uploadId("fictional").build());
        var refusal = S3Exception.builder().message("fictional-private-url-and-key").statusCode(503).build();
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenThrow(refusal);
        var failure = assertThrows(DocumentStorageException.class,
            () -> storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null));
        assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
        assertSame(refusal, failure.originalFailure());
        assertNull(failure.getCause());
        assertEquals("Document storage is unavailable", failure.getMessage());
        verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    }

    private S3OriginalDocumentStorage storage(S3Client client)
    {
        return new S3OriginalDocumentStorage(client, "fictional-private-bucket", "originals",
            temporary.resolve("scratch"), new DocumentUploadValidator());
    }
}
