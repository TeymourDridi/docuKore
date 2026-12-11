package com.docukore.cabinet.patient.document;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One fictional unversioned key. The original HTTP handler applies its mutation after its caller has failed. */
public final class S3DelayedMutationFixture implements AutoCloseable
{
    /** Loopback endpoint for the production SDK transport. */
    private final HttpServer server;
    /** Listings can run while the original request still awaits application at the provider. */
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    /** One delayed operation per immutable attempt. */
    private final String phase;
    /** The uncertain request reached the loopback provider. */
    private final CountDownLatch received = new CountDownLatch(1);
    /** Allow the ambiguous response to reach the writer. */
    private final CountDownLatch respond = new CountDownLatch(1);
    /** Allow only the original request handler to create the late artifact. */
    private final CountDownLatch apply = new CountDownLatch(1);
    /** The original handler has applied its retained bytes or reported a fixture error. */
    private final CountDownLatch applied = new CountDownLatch(1);
    /** Set only when the fault injector actually rejects the selected SDK request locally. */
    private final AtomicBoolean rejectedBeforeTransport = new AtomicBoolean();
    /** Counts dispatches of the selected operation at the wire. */
    private final AtomicInteger dispatches = new AtomicInteger();
    /** Read-only multipart listings; CREATE settlement probes issue one each in this single-page fixture. */
    private final AtomicInteger listings = new AtomicInteger();
    /** Exact upload aborts. */
    private final AtomicInteger aborts = new AtomicInteger();
    /** Explicit null-version deletes. */
    private final AtomicInteger deletes = new AtomicInteger();
    /** Assertions in HTTP server threads must reach the test thread. */
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    /** Opaque original key observed in the actual create request. */
    private volatile String key;
    /** Metadata stored on initiation and copied onto the completed object. */
    private volatile String attemptTag;
    /** Applied multipart session state, independent of which phase is delayed. */
    private final AtomicBoolean session = new AtomicBoolean();
    /** Exact bytes received by UploadPart; abort or completion consumes the part. */
    private final AtomicReference<byte[]> part = new AtomicReference<>();
    /** Actual current object populated only by completion and removed only by version-specific deletion. */
    private final AtomicReference<byte[]> object = new AtomicReference<>();

    public S3DelayedMutationFixture(String phase) throws IOException
    {
        this.phase = phase;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(handlers);
        server.createContext("/", this::handle);
        server.start();
    }

    public S3Client client()
    {
        return client(server);
    }

    public S3Client failBeforeSigning(String operation)
    {
        var builder = DocumentStorageConfiguration.s3ClientBuilder(Region.US_EAST_1)
            .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
            .forcePathStyle(true).credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create("fictional", "fictional")));
        // Append the fault without replacing the real dispatch witness, timeouts or single-dispatch policy.
        var overrides = builder.overrideConfiguration().toBuilder();
        var fault = new BeforeSigningFailure(operation, rejectedBeforeTransport);
        return builder.overrideConfiguration(overrides.addExecutionInterceptor(fault).build()).build();
    }

    /** Rejects only the named fictional mutation, after the production observer saw execution begin.
     * @param operation SDK request class name
     * @param rejected records the injection for the loopback server independently of any application journal
     */
    private record BeforeSigningFailure(String operation, AtomicBoolean rejected) implements
        software.amazon.awssdk.core.interceptor.ExecutionInterceptor
    {
        @Override
        public void beforeMarshalling(software.amazon.awssdk.core.interceptor.Context.BeforeMarshalling context,
            software.amazon.awssdk.core.interceptor.ExecutionAttributes attributes)
        {
            if (operation.equals(context.request().getClass().getSimpleName()))
            {
                rejected.set(true);
                throw new IllegalStateException("Fictional local request validation failure");
            }
        }
    }

    static S3Client client(HttpServer server)
    {
        return DocumentStorageConfiguration.s3ClientBuilder(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("fictional", "fictional")))
            .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
            .forcePathStyle(true).build();
    }

    public void awaitReceived() throws InterruptedException
    {
        assertTrue(received.await(30, TimeUnit.SECONDS), "Provider did not receive the delayed operation");
        assertHealthy();
    }

    public void releaseResponse()
    {
        respond.countDown();
    }

    public void applyLateEffect() throws InterruptedException
    {
        apply.countDown();
        assertTrue(applied.await(30, TimeUnit.SECONDS), "Original provider call did not finish");
        assertHealthy();
    }

    public int dispatches()
    {
        return dispatches.get();
    }

    public int listings()
    {
        return listings.get();
    }

    public void expectKey(String expected)
    {
        assertNull(key);
        key = expected;
    }

    public int aborts()
    {
        return aborts.get();
    }

    public int deletes()
    {
        return deletes.get();
    }

    public void assertHealthy()
    {
        if (error.get() != null)
        {
            throw new AssertionError("Loopback fixture failed", error.get());
        }
    }

    public void assertLateArtifact(byte[] expected)
    {
        if ("COMPLETE".equals(phase))
        {
            assertFalse(session.get());
            assertNull(part.get());
            assertArrayEquals(expected, object.get());
        } else
        {
            assertTrue(session.get());
            assertNull(object.get());
            if ("UPLOAD_PART".equals(phase))
            {
                assertArrayEquals(expected, part.get());
            } else
            {
                assertNull(part.get());
            }
        }
    }

    public boolean hasArtifacts()
    {
        return session.get() || part.get() != null || object.get() != null;
    }

    public void assertErased()
    {
        assertHealthy();
        assertFalse(session.get());
        assertNull(part.get());
        assertNull(object.get());
    }

    private void handle(HttpExchange exchange) throws IOException
    {
        try (exchange)
        {
            String method = exchange.getRequestMethod();
            var query = query(exchange.getRequestURI().getRawQuery());
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(method) && query.containsKey("uploads"))
            {
                String bucketPath = "/fictional-bucket/";
                assertTrue(path.startsWith(bucketPath));
                String requestedKey = path.substring(bucketPath.length());
                String tag = exchange.getRequestHeaders().getFirst("x-amz-meta-attempt-id");
                assertNotNull(tag);
                assertTrue(requestedKey.endsWith("/" + tag));
                if (key != null)
                {
                    assertEquals(key, requestedKey);
                }
                key = requestedKey;
                mutate(exchange, "CREATE", "<InitiateMultipartUploadResult><UploadId>session</UploadId>"
                    + "</InitiateMultipartUploadResult>", () ->
                    {
                        attemptTag = tag;
                        assertTrue(session.compareAndSet(false, true));
                    });
            } else if ("GET".equals(method) && (query.containsKey("uploads") || query.containsKey("versions")))
            {
                assertEquals(key, query.get("prefix"));
                if (query.containsKey("uploads"))
                {
                    listings.incrementAndGet();
                    send(exchange, "<ListMultipartUploadsResult><IsTruncated>false</IsTruncated>"
                        + (session.get() ? "<Upload><Key>" + key + "</Key><UploadId>session</UploadId></Upload>" : "")
                        + "</ListMultipartUploadsResult>");
                } else
                {
                    // This unversioned provider exposes the current object only by exact-key HEAD.
                    send(exchange, "<ListVersionsResult><IsTruncated>false</IsTruncated></ListVersionsResult>");
                }
            } else
            {
                assertEquals("/fictional-bucket/" + key, path);
                onKey(exchange, method, query);
            }
        } catch (Throwable failure)
        {
            error.compareAndSet(null, failure);
            received.countDown();
            applied.countDown();
        }
    }

    private void onKey(HttpExchange exchange, String method, Map<String, String> query) throws Exception
    {
        if (query.containsKey("uploadId"))
        {
            assertEquals("session", query.get("uploadId"));
        }
        if ("PUT".equals(method))
        {
            assertTrue(session.get());
            assertEquals("session", query.get("uploadId"));
            assertEquals("1", query.get("partNumber"));
            byte[] bytes = readPart(exchange);
            assertTrue(bytes.length > 0);
            exchange.getResponseHeaders().set("ETag", "\"part-etag\"");
            mutate(exchange, "UPLOAD_PART", "", () ->
            {
                assertTrue(session.get());
                assertTrue(part.compareAndSet(null, bytes));
            });
        } else if ("POST".equals(method))
        {
            assertEquals("session", query.get("uploadId"));
            assertNull(exchange.getRequestHeaders().getFirst("If-None-Match"));
            assertTrue(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                .contains("part-etag"));
            mutate(exchange, "COMPLETE", "<CompleteMultipartUploadResult><ETag>object-etag</ETag>"
                + "</CompleteMultipartUploadResult>", () ->
                {
                    assertTrue(session.compareAndSet(true, false));
                    byte[] bytes = part.getAndSet(null);
                    assertNotNull(bytes);
                    assertTrue(object.compareAndSet(null, bytes));
                });
        } else if ("GET".equals(method) && query.containsKey("uploadId"))
        {
            assertTrue(session.get());
            send(exchange, "<ListPartsResult><Key>" + key + "</Key><UploadId>session</UploadId>"
                + "<IsTruncated>false</IsTruncated>"
                + (part.get() == null ? "" : "<Part><PartNumber>1</PartNumber><ETag>part-etag</ETag></Part>")
                + "</ListPartsResult>");
        } else if ("HEAD".equals(method))
        {
            if ("VERIFY".equals(phase) && received.getCount() != 0)
            {
                assertNotNull(object.get(), "Verification must follow completed assembly");
                received.countDown();
                applied.countDown(); // No outstanding mutation: a later fenced cleanup may erase the object.
                exchange.sendResponseHeaders(503, -1);
            } else if (object.get() != null)
            {
                exchange.getResponseHeaders().set("x-amz-meta-attempt-id", attemptTag);
                exchange.getResponseHeaders().set("Content-Length", Integer.toString(object.get().length));
                exchange.sendResponseHeaders(200, -1);
            } else
            {
                exchange.sendResponseHeaders(404, -1);
            }
        } else if ("DELETE".equals(method))
        {
            if (rejectedBeforeTransport.get())
            {
                assertEquals(0, dispatches.get(), "A locally rejected mutation must never reach the wire");
            } else
            {
                assertEquals(0L, applied.getCount(), "Erasure before the original wire call settled");
            }
            if (query.containsKey("uploadId"))
            {
                assertTrue(session.compareAndSet(true, false));
                part.set(null);
                aborts.incrementAndGet();
            } else
            {
                assertEquals("null", query.get("versionId"));
                assertNotNull(object.getAndSet(null));
                deletes.incrementAndGet();
            }
            send(exchange, "");
        } else
        {
            throw new AssertionError("Unexpected fixture request");
        }
    }

    private void mutate(HttpExchange exchange, String operation, String success, Runnable effect) throws Exception
    {
        if (!phase.equals(operation))
        {
            effect.run();
            send(exchange, success);
            return;
        }
        dispatches.incrementAndGet();
        received.countDown();
        respond.await();
        if ("COMPLETE".equals(phase))
        {
            // The pinned client must not redispatch a nominal HTTP 200 containing a retryable embedded error.
            send(exchange, "<Error><Code>InternalError</Code><Message>fictional</Message></Error>");
        } else if ("UPLOAD_PART".equals(phase))
        {
            exchange.close(); // All bytes arrived; the response is lost.
        } else
        {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        }
        apply.await(); // Keep this exact received request alive independently of the writer or any list request.
        effect.run();
        applied.countDown();
    }

    private static Map<String, String> query(String raw)
    {
        Map<String, String> result = new HashMap<>();
        if (raw != null)
        {
            for (String parameter : raw.split("&"))
            {
                String[] entry = parameter.split("=", 2);
                result.put(entry[0], entry.length == 2 ? URLDecoder.decode(entry[1], StandardCharsets.UTF_8) : "");
            }
        }
        return result;
    }

    static byte[] readPart(HttpExchange exchange) throws IOException
    {
        byte[] wire = exchange.getRequestBody().readAllBytes();
        if (!"aws-chunked".equals(exchange.getRequestHeaders().getFirst("Content-Encoding")))
        {
            return wire;
        }
        var input = new ByteArrayInputStream(wire);
        var output = new ByteArrayOutputStream();
        while (true)
        {
            var line = new StringBuilder();
            for (int value; (value = input.read()) != -1 && value != '\n';)
            {
                if (value != '\r')
                {
                    line.append((char) value);
                }
            }
            int size = Integer.parseInt(line.toString().split(";", 2)[0], 16);
            if (size == 0)
            {
                return output.toByteArray();
            }
            byte[] chunk = input.readNBytes(size);
            assertEquals(size, chunk.length);
            output.write(chunk);
            assertEquals('\r', input.read());
            assertEquals('\n', input.read());
        }
    }

    static void send(HttpExchange exchange, String body) throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(200, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0)
        {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @Override
    public void close()
    {
        respond.countDown();
        apply.countDown();
        server.stop(0);
        handlers.close();
    }
}
