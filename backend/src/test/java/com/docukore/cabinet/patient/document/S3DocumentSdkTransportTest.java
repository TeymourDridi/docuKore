package com.docukore.cabinet.patient.document;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.docukore.cabinet.patient.document.S3DelayedMutationFixture.send;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Uses the real pinned SDK/HTTP transport against a loopback-only fictional S3 protocol fixture. */
class S3DocumentSdkTransportTest
{
    /** Isolated fictional transport scratch root. */
    @TempDir
    Path temporary;

    @Test
    void sdkTransportsExactMultipartBytesVersionedRangesAndPermanentCleanup() throws Exception
    {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] original = DocumentTestFiles.png();
        var uploaded = new AtomicReference<byte[]>();
        var attempt = new AtomicReference<String>();
        var verified = new AtomicReference<String>();
        var failure = new AtomicReference<Throwable>();
        List<String> deletes = new ArrayList<>();
        server.createContext("/", exchange ->
        {
            try
            {
                String query = exchange.getRequestURI().getRawQuery();
                String method = exchange.getRequestMethod();
                assertNotNull(exchange.getRequestHeaders().getFirst("Authorization"));
                if ("POST".equals(method) && query != null && query.contains("uploads"))
                {
                    attempt.set(exchange.getRequestHeaders().getFirst("x-amz-meta-attempt-id"));
                    send(exchange, "<InitiateMultipartUploadResult><UploadId>fictional</UploadId>"
                        + "</InitiateMultipartUploadResult>");
                } else if ("PUT".equals(method))
                {
                    assertNull(exchange.getRequestHeaders().getFirst("x-amz-sdk-checksum-algorithm"));
                    assertNull(exchange.getRequestHeaders().getFirst("x-amz-trailer"));
                    uploaded.set(S3DelayedMutationFixture.readPart(exchange));
                    exchange.getResponseHeaders().set("ETag", "\"fictional-etag\"");
                    send(exchange, "");
                } else if ("POST".equals(method))
                {
                    assertNull(exchange.getRequestHeaders().getFirst("If-None-Match"));
                    assertNull(exchange.getRequestHeaders().getFirst("If-Match"));
                    assertTrue(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                        .contains("fictional-etag"));
                    exchange.getResponseHeaders().set("x-amz-version-id", "fictional-version");
                    send(exchange, "<CompleteMultipartUploadResult><ETag>fictional-etag</ETag>"
                        + "</CompleteMultipartUploadResult>");
                } else if ("GET".equals(method) && query != null && query.contains("uploads"))
                {
                    send(exchange, "<ListMultipartUploadsResult><IsTruncated>false</IsTruncated>"
                        + "</ListMultipartUploadsResult>");
                } else if ("GET".equals(method) && query != null && query.contains("versions"))
                {
                    if (deletes.isEmpty())
                    {
                        String key = URLDecoder.decode(query.substring(query.indexOf("prefix=") + 7)
                            .split("&")[0], StandardCharsets.UTF_8);
                        send(exchange, "<ListVersionsResult><IsTruncated>false</IsTruncated><Version><Key>" + key
                            + "</Key><VersionId>fictional-version</VersionId></Version></ListVersionsResult>");
                    } else
                    {
                        send(exchange, "<ListVersionsResult><IsTruncated>false</IsTruncated></ListVersionsResult>");
                    }
                } else if ("HEAD".equals(method))
                {
                    if (deletes.isEmpty())
                    {
                        assertEquals("versionId=fictional-version", query);
                        assertNotNull(attempt.get());
                        exchange.getResponseHeaders().set("x-amz-meta-attempt-id", attempt.get());
                        exchange.getResponseHeaders().set("x-amz-version-id", "fictional-version");
                        exchange.getResponseHeaders().set("Content-Length", Integer.toString(uploaded.get().length));
                        verified.set(exchange.getRequestURI().getPath());
                        exchange.sendResponseHeaders(200, -1);
                    } else
                    {
                        exchange.sendResponseHeaders(404, -1);
                    }
                    exchange.close();
                } else if ("DELETE".equals(method))
                {
                    deletes.add(query);
                    send(exchange, "");
                } else
                {
                    assertEquals("bytes=2-5", exchange.getRequestHeaders().getFirst("Range"));
                    assertTrue(query.contains("versionId=fictional-version"));
                    exchange.getResponseHeaders().set("Content-Range", "bytes 2-5/" + original.length);
                    exchange.sendResponseHeaders(206, 4);
                    exchange.getResponseBody().write(original, 2, 4);
                    exchange.close();
                }
            } catch (Throwable exception)
            {
                failure.set(exception);
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            }
        });
        server.start();
        try (S3Client client = S3DelayedMutationFixture.client(server))
        {
            var storage = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals",
                temporary.resolve("scratch"), new DocumentUploadValidator());
            var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
            try (var staged = storage.stage(new ByteArrayInputStream(original), candidate, null))
            {
                var receipt = storage.publish(candidate, staged);
                assertEquals("fictional-version", receipt.version());
                assertEquals("/fictional-bucket/" + candidate.key(), verified.get());
                assertArrayEquals(original, uploaded.get());
                try (var body = storage.open(receipt, 2, 4))
                {
                    assertArrayEquals(java.util.Arrays.copyOfRange(original, 2, 6), body.readAllBytes());
                }
            }
            storage.cleanAttempt(candidate, () -> null, () ->
            {
                throw new AssertionError("No provider acknowledgement due");
            });
            assertEquals(List.of("versionId=fictional-version"), deletes);
            if (failure.get() != null)
            {
                throw new AssertionError("Loopback fixture failed", failure.get());
            }
        } finally
        {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {307, 501})
    void refusedOrRedirectedCompletionIsDispatchedExactlyOnce(int status) throws Exception
    {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var completions = new java.util.concurrent.atomic.AtomicInteger();
        var redirects = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/redirected", exchange ->
        {
            redirects.incrementAndGet();
            send(exchange, "<CompleteMultipartUploadResult><ETag>unexpected</ETag></CompleteMultipartUploadResult>");
        });
        server.createContext("/", exchange ->
        {
            completions.incrementAndGet();
            if (status == 307)
            {
                exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/redirected");
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        try (var client = S3DelayedMutationFixture.client(server))
        {
            var failure = assertThrows(S3Exception.class,
                () -> client.completeMultipartUpload(r -> r.bucket("fictional-bucket").key("probe").uploadId("session")
                    .multipartUpload(upload -> upload.parts(CompletedPart.builder().partNumber(1)
                        .eTag("etag").build()))));
            assertEquals(status, failure.statusCode());
            assertEquals(1, completions.get());
            assertEquals(0, redirects.get());
        } finally
        {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPLOAD_PART", "COMPLETE"})
    void lateWireMutationStaysPendingWithoutRedispatchUntilItsExactEffectIsVisible(String phase) throws Exception
    {
        try (var fixture = new S3DelayedMutationFixture(phase); var client = fixture.client();
             var executor = Executors.newVirtualThreadPerTaskExecutor())
        {
            var storage = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals",
                temporary.resolve("scratch"), new DocumentUploadValidator());
            var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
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
                    pending.set(null);
                }
            };
            byte[] original = DocumentTestFiles.png();
            var writer = executor.submit(() ->
            {
                try (var staged = storage.stage(new ByteArrayInputStream(original), candidate, null, observer))
                {
                    storage.publish(candidate, staged);
                }
                return null;
            });
            try
            {
                fixture.awaitReceived();
                var busy = assertThrows(DocumentStorageException.class, () -> storage.cleanAttempt(candidate, () ->
                {
                    throw new AssertionError("Entered the journal fence while the writer held the guard");
                }, () -> pending.set(null)));
                assertEquals(DocumentStorageException.Code.WRITER_BUSY, busy.code());
            } finally
            {
                fixture.releaseResponse();
            }
            var failure = assertThrows(ExecutionException.class, () -> writer.get(10, TimeUnit.SECONDS));
            fixture.assertHealthy();
            assertTrue(failure.getCause() instanceof DocumentStorageException);
            var call = new OriginalDocumentStorage.ProviderCall(phase, "CREATE".equals(phase) ? null : "session",
                "UPLOAD_PART".equals(phase) ? 1 : null);
            assertEquals(call, pending.get());
            var busy = assertThrows(DocumentStorageException.class,
                () -> storage.cleanAttempt(candidate, pending::get, () -> pending.set(null)));
            assertEquals(DocumentStorageException.Code.SETTLEMENT_UNKNOWN, busy.code());
            assertEquals(call, pending.get());
            assertEquals(1, fixture.dispatches(), "The SDK/HTTP transport repeated a mutation");
            assertEquals(0, fixture.aborts());
            assertEquals(0, fixture.deletes());

            fixture.applyLateEffect();
            fixture.assertLateArtifact(original);
            storage.cleanAttempt(candidate, pending::get, () -> assertEquals(call, pending.getAndSet(null)));
            assertNull(pending.get());
            storage.cleanAttempt(candidate, pending::get, () ->
            {
                throw new AssertionError("Repeated the settlement acknowledgement");
            });
            fixture.assertErased();
            assertEquals(1, fixture.dispatches());
            assertEquals("COMPLETE".equals(phase) ? 0 : 1, fixture.aborts());
            assertEquals("COMPLETE".equals(phase) ? 1 : 0, fixture.deletes());
        }
    }
}
