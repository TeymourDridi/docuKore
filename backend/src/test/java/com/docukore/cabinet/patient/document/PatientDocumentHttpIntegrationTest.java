package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.ClinicalDocumentStorageFixture.Point;
import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.DocumentUploadValidator;
import com.docukore.cabinet.patient.document.DocumentWriterOwnership;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Candidate;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.cabinet.patient.document.S3DelayedMutationFixture;
import com.docukore.cabinet.patient.document.S3OriginalDocumentStorage;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.tenant.DocumentRecoveryTenantAccess;
import com.docukore.tenant.TenantContext;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

import static com.docukore.cabinet.patient.document.ClinicalDocumentStorageFixture.Point.CLEANUP_SELECTED;
import static com.docukore.cabinet.patient.document.ClinicalDocumentStorageFixture.Point.PUBLISHED;
import static com.docukore.cabinet.patient.document.ClinicalDocumentStorageFixture.Point.READING;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real authenticated document requests, restricted runtime SQL, physical originals and durable cleanup. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Import(PatientDocumentHttpIntegrationTest.StorageConfiguration.class)
class PatientDocumentHttpIntegrationTest extends SharedSpringBootTest
{
    /** Isolated invocation-owned platform. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("document_platform");
    /** Fictional session credential. */
    private static final String PASSWORD = "Fictional-document-test-passphrase!";
    /** HTTP codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Project-contained physical fixtures. */
    private static final Path ROOT = Path.of("target", "document-http-" + UUID.randomUUID()).toAbsolutePath();
    /** Restricted application pool. */
    private final HikariDataSource dataSource;
    /** Class-owned schemas only. */
    private final OwnedTestDatabase.Scope resources;
    /** Fixture-owner access. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Fictional password encoding. */
    private final PasswordEncoder passwords;
    /** Trusted scheduled access. */
    private final DocumentRecoveryTenantAccess tenants;
    /** Real lifecycle retry worker. */
    private final PatientDocumentRecoveryWorker recovery;
    /** Real LOCAL storage with controlled faults. */
    private final ClinicalDocumentStorageFixture storage;
    /** Verifies scheduled recovery is registered. */
    private final ScheduledAnnotationBeanPostProcessor scheduling;
    /** Random application port. */
    private final int port;
    /** Doctor with erasure permission. */
    private UUID owner;
    /** Secretary with read/write only. */
    private UUID writer;
    /** Secretary with read only. */
    private UUID reader;
    /** Active cabinet fixture. */
    private TestFixtures.CabinetFixture first;
    /** Independent cabinet for isolation. */
    private TestFixtures.CabinetFixture second;
    /** Doctor in the independent cabinet, with no membership in the first. */
    private UUID otherOwner;

    PatientDocumentHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
        PasswordEncoder passwords, DocumentRecoveryTenantAccess tenants, PatientDocumentRecoveryWorker recovery,
        ClinicalDocumentStorageFixture storage, ScheduledAnnotationBeanPostProcessor scheduling)
    {
        this.port = port;
        this.dataSource = dataSource;
        this.passwords = passwords;
        this.tenants = tenants;
        this.recovery = recovery;
        this.storage = storage;
        this.scheduling = scheduling;
        this.resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
        registry.add("docukore.documents.local.root", () -> ROOT.resolve("configured-originals").toString());
        registry.add("docukore.documents.scratch-root", () -> ROOT.resolve("scratch").toString());
    }

    @BeforeAll
    void fixtures()
    {
        // Keep registration observable, but drive this class-owned worker explicitly at each race boundary.
        scheduling.getScheduledTasks().stream()
            .filter(task -> task.getTask().getRunnable().toString().contains("PatientDocumentRecoveryWorker"))
            .forEach(task -> task.cancel(false));
        owner = account();
        writer = account();
        reader = account();
        otherOwner = account();
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), otherOwner, resources);
        membership(first, owner, "OWNER", "DOCTOR", null);
        membership(first, writer, "MEMBER", "SECRETARY", "READ_WRITE");
        membership(first, reader, "MEMBER", "SECRETARY", "READ");
        membership(second, otherOwner, "OWNER", "DOCTOR", null);
    }

    @AfterAll
    void removeOnlyOwnedFixtures() throws Exception
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
        if (Files.exists(ROOT))
        {
            try (var paths = Files.walk(ROOT))
            {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                {
                    Files.delete(path);
                }
            }
        }
    }

    @Test
    void freshReservationSurvivesRecoveryAndAcceptsItsFirstContent() throws Exception
    {
        Browser browser = login(writer);
        UUID patient = patient(first);
        byte[] bytes = png(0);
        JsonNode reservation = json(browser.reserve(patient, null, UUID.randomUUID(), bytes.length, true), 201);
        UUID upload = UUID.fromString(reservation.get("uploadId").asString());
        UUID document = UUID.fromString(reservation.get("documentId").asString());
        var candidate = primary(document);
        // A probe's scheduling timestamp is not the immutable first-content admission deadline.
        makeDue(upload);
        recover();

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "patient_document_upload_attempts")
            + " WHERE id=? AND document_id=? AND writer_state='RESERVED' AND NOT cancelled", Integer.class,
            upload, document));
        assertEquals(0, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
        assertFalse(Files.exists(storage.original(candidate)));
        assertFalse(Files.exists(storage.scratch(candidate)));
        assertEquals(document.toString(), json(browser.content(patient, upload, bytes), 201).get("id").asString());
        var downloaded = browser.get(docPath(patient, document) + "/content");
        assertEquals(200, downloaded.statusCode());
        assertArrayEquals(bytes, downloaded.body());
        assertAudit(document, "CREATE", writer, "SECRETARY");
    }

    @Test
    void expiredFirstContentIsRejectedAndRecoveryLeavesNoScratch() throws Exception
    {
        Browser browser = login(writer);
        UUID patient = patient(first);
        byte[] bytes = png(0);
        var reserved = reserve(browser, patient, bytes);
        var candidate = primary(reserved.documentId());
        assertEquals(1, jdbc.update("UPDATE " + table(first, "patient_document_upload_attempts")
            + " SET reserve_until=now()-interval '1 second',recover_after=now()+interval '1 hour' WHERE id=?",
            reserved.uploadId()));

        error(browser.content(patient, reserved.uploadId(), bytes), 409, "DOCUMENT_UPLOAD_PENDING");
        assertFalse(Files.exists(storage.original(candidate)));
        assertFalse(Files.exists(storage.scratch(candidate)));
        makeDue(reserved.uploadId());
        recover();
        assertEquals(0, count(patient, "patient_documents"));
        assertEquals(0, count(reserved.uploadId(), "patient_document_upload_attempts", "id"));
        assertFalse(Files.exists(storage.scratch(candidate)));
        assertFalse(Files.exists(storage.original(candidate)));
        error(browser.content(patient, reserved.uploadId(), bytes), 404, "DOCUMENT_UPLOAD_NOT_FOUND");
    }

    @Test
    void firstContentIsBoundToReservingActorAndTenant() throws Exception
    {
        Browser author = login(writer);
        Browser colleague = login(owner);
        Browser foreign = login(otherOwner);
        UUID patient = patient(first);
        UUID foreignPatient = patient(second);
        byte[] bytes = png(0);
        var reserved = reserve(author, patient, bytes);
        var candidate = primary(reserved.documentId());

        error(colleague.content(patient, reserved.uploadId(), bytes), 404, "DOCUMENT_UPLOAD_NOT_FOUND");
        error(foreign.content(foreignPatient, reserved.uploadId(), bytes), 404, "DOCUMENT_UPLOAD_NOT_FOUND");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "patient_document_upload_attempts")
            + " WHERE id=? AND reserved_by=? AND writer_state='RESERVED' AND NOT cancelled", Integer.class,
            reserved.uploadId(), writer));
        assertFalse(Files.exists(storage.scratch(candidate)));
        assertFalse(Files.exists(storage.original(candidate)));
        assertEquals(reserved.documentId().toString(), json(author.content(patient, reserved.uploadId(), bytes), 201)
            .get("id").asString());
        assertArrayEquals(bytes, colleague.get(docPath(patient, reserved.documentId()) + "/content").body());
        error(foreign.get(docPath(foreignPatient, reserved.documentId()) + "/content"), 404, "DOCUMENT_NOT_FOUND");
        assertEquals(0, json(foreign.get(base(foreignPatient) + "/documents"), 200).get("totalElements").asInt());
        assertAudit(reserved.documentId(), "CREATE", writer, "SECRETARY");
    }

    @Test
    void reservationJournalsAnOwnedAttemptBeforeAnyPhysicalBytes() throws Exception
    {
        Browser browser = login(writer);
        UUID patient = patient(first);
        var metadata = Map.of("requestId", UUID.randomUUID(), "originalFilename", "fictional.png",
            "declaredMediaType", "image/png", "declaredSizeBytes", 12, "category", "OTHER");
        var response = browser.send(browser.csrf(browser.request(base(patient) + "/documents/uploads"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(metadata))));
        JsonNode reserved = json(response, 201);
        assertFalse(reserved.path("uploadId").asText().isBlank());
        assertEquals(1, count(patient, "patient_documents"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM \"" + first.schemaName()
            + "\".patient_document_upload_attempts a JOIN \"" + first.schemaName()
            + "\".patient_documents d ON d.id=a.document_id WHERE d.patient_id=?"
            + " AND a.writer_state='RESERVED' AND a.provider_phase='IDLE'", Integer.class, patient));
        assertEquals(0, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
    }

    @Test
    void uploadsReplayExactBytesRangesMetadataAndAuditWithoutExposingReceipts() throws Exception
    {
        Browser browser = login(writer);
        UUID patient = patient(first);
        UUID request = UUID.randomUUID();
        byte[] bytes = png(0);
        JsonNode created = json(browser.upload(patient, null, request, bytes, true), 201);
        UUID document = UUID.fromString(created.get("id").asString());
        assertEquals(bytes.length, created.get("fileSizeBytes").asLong());
        assertEquals("image/png", created.get("mediaType").asString());
        assertFalse(created.toString().contains("storage"));
        assertFalse(created.toString().contains("target"));
        assertEquals(created, json(browser.upload(patient, null, request, bytes, true), 200));
        error(browser.upload(patient, null, request, png(0xff0000), true), 409, "DOCUMENT_REPLAY_CONFLICT");
        assertEquals(1, count(patient, "patient_documents"));
        var content = browser.get(docPath(patient, document) + "/content");
        assertEquals(200, content.statusCode());
        assertArrayEquals(bytes, content.body());
        assertEquals("nosniff", content.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("no-store, private", content.headers().firstValue("Cache-Control").orElseThrow());
        var ranged = browser.send(browser.request(docPath(patient, document) + "/content")
            .header("Range", "bytes=2-9").GET());
        assertEquals(206, ranged.statusCode());
        assertArrayEquals(Arrays.copyOfRange(bytes, 2, 10), ranged.body());
        assertEquals("bytes 2-9/" + bytes.length, ranged.headers().firstValue("Content-Range").orElseThrow());
        var invalid = browser.send(browser.request(docPath(patient, document) + "/content")
            .header("Range", "bytes=999999-").GET());
        error(invalid, 416, "DOCUMENT_RANGE_INVALID");
        assertEquals("bytes */" + bytes.length, invalid.headers().firstValue("Content-Range").orElseThrow());
        assertTrue(browser.get(docPath(patient, document) + "/download").headers()
            .firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
        var patched = browser.patch(docPath(patient, document), Map.of("category", "IMAGING", "active", false));
        assertEquals("no-store, private", patched.headers().firstValue("Cache-Control").orElseThrow());
        json(patched, 200);
        assertEquals(0, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
        assertEquals(1, json(browser.get(base(patient) + "/documents?inactive=true"), 200)
            .get("totalElements").asInt());
        assertArrayEquals(bytes, browser.get(docPath(patient, document) + "/content").body());
        json(browser.patch(docPath(patient, document), Map.of("active", true)), 200);
        assertAudit(document, "CREATE", writer, "SECRETARY");
        assertAudit(document, "EXPORT", writer, "SECRETARY");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type='document' AND entity_id=? AND operation='CREATE'", Integer.class, document));
    }

    @Test
    void interruptedReadsReturnJsonOnlyBeforeTheResponseCommits() throws Exception
    {
        var browser = login(writer);
        UUID patient = patient(first);
        var image = new BufferedImage(160, 160, BufferedImage.TYPE_INT_RGB);
        var pixels = new java.util.Random(17).ints(image.getWidth() * image.getHeight()).toArray();
        image.setRGB(0, 0, image.getWidth(), image.getHeight(), pixels, 0, image.getWidth());
        var encoded = new ByteArrayOutputStream();
        ImageIO.write(image, "png", encoded);
        byte[] bytes = encoded.toByteArray();
        assertTrue(bytes.length > 65536);
        UUID document = UUID.fromString(json(browser.upload(patient, null, UUID.randomUUID(), bytes, true), 201)
            .get("id").asString());
        String path = docPath(patient, document) + "/download";
        storage.interruptRead = primary(document).receipt();
        try
        {
            var before = browser.send(browser.request(path).header("Range", "bytes=2-9").GET());
            error(before, 503, "DOCUMENT_STORAGE_UNAVAILABLE");
            assertEquals("Document operation could not be completed.", JSON.readTree(before.body()).get("message")
                .asString());
            assertTrue(before.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
            for (String header : List.of("Content-Disposition", "Content-Range", "Accept-Ranges"))
            {
                assertTrue(before.headers().firstValue(header).isEmpty(), header);
            }

            var after = browser.client.send(browser.request(path).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
            try (var body = after.body())
            {
                assertEquals(200, after.statusCode());
                assertEquals(bytes.length, after.headers().firstValueAsLong("Content-Length").orElseThrow());
                assertArrayEquals(Arrays.copyOf(bytes, 32768), body.readNBytes(32768));
                // A committed short body must terminate promptly, not append JSON or hang until keep-alive expires.
                var end = java.util.concurrent.CompletableFuture.runAsync(() ->
                    assertThrows(java.io.IOException.class, body::read));
                end.get(5, TimeUnit.SECONDS);
            }
        } finally
        {
            storage.interruptRead = null;
        }
        assertArrayEquals(bytes, browser.get(path).body());
    }

    @Test
    void categoryOnlyPatchPreservesActivationAndOriginalBytes() throws Exception
    {
        Browser browser = login(writer);
        UUID patient = patient(first);
        byte[] original = png(0);
        UUID document = UUID.fromString(json(browser.upload(patient, null, UUID.randomUUID(), original, true), 201)
            .get("id").asString());
        String path = docPath(patient, document);
        assertEquals("IMAGING", json(browser.patch(path, Map.of("category", "IMAGING")), 200)
            .get("category").asString());
        assertEquals(1, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
        json(browser.patch(path, Map.of("active", false)), 200);
        assertEquals("REPORT", json(browser.patch(path, Map.of("category", "REPORT")), 200)
            .get("category").asString());
        assertEquals(0, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
        assertEquals(1, json(browser.get(base(patient) + "/documents?inactive=true"), 200)
            .get("totalElements").asInt());
        assertArrayEquals(original, browser.get(path + "/content").body());
    }

    @Test
    void filtersDocumentCategoriesBeforeCountingAndPaging() throws Exception
    {
        Browser doctor = login(owner);
        UUID patient = patient(first);
        UUID visit = consultation(patient);
        UUID generalScan = uploaded(doctor, patient, null);
        UUID generalDocument = uploaded(doctor, patient, null);
        UUID visitScan = uploaded(doctor, patient, visit);
        UUID visitDocument = uploaded(doctor, patient, visit);
        UUID inactiveScan = uploaded(doctor, patient, null);
        json(doctor.patch(docPath(patient, generalScan), Map.of("category", "PRIOR_RECORD")), 200);
        json(doctor.patch(docPath(patient, visitScan), Map.of("category", "PRIOR_RECORD")), 200);
        json(doctor.patch(docPath(patient, visitDocument), Map.of("category", "REPORT")), 200);
        json(doctor.patch(docPath(patient, inactiveScan), Map.of("category", "PRIOR_RECORD", "active", false)), 200);

        Browser readonly = login(reader);
        String list = base(patient) + "/documents";
        assertDocumentPage(readonly.get(list), 4, 1, visitDocument, visitScan, generalDocument, generalScan);
        assertDocumentPage(readonly.get(list + "?category=PRIOR_RECORD&size=1"), 2, 2, visitScan);
        assertDocumentPage(readonly.get(list + "?category=PRIOR_RECORD&size=1&page=1"), 2, 2, generalScan);
        assertDocumentPage(readonly.get(list + "?excludedCategory=PRIOR_RECORD&size=1"), 2, 2, visitDocument);
        assertDocumentPage(readonly.get(list + "?excludedCategory=PRIOR_RECORD&size=1&page=1"), 2, 2, generalDocument);
        assertDocumentPage(readonly.get(list + "?excludedCategory=PRIOR_RECORD&size=1&page=2"), 2, 2);
        assertDocumentPage(readonly.get(list + "?scope=general&category=PRIOR_RECORD"), 1, 1, generalScan);
        assertDocumentPage(readonly.get(list + "?scope=consultation&consultationId=" + visit
            + "&category=PRIOR_RECORD&excludedCategory=OTHER"), 1, 1, visitScan);
        assertDocumentPage(readonly.get(list + "?category=PRIOR_RECORD&excludedCategory=PRIOR_RECORD"), 0, 0);
        assertDocumentPage(readonly.get(list + "?inactive=true&category=PRIOR_RECORD"), 1, 1, inactiveScan);
        assertDocumentPage(readonly.get(list + "?inactive=true&excludedCategory=PRIOR_RECORD"), 0, 0);
        assertDocumentPage(readonly.get(base(patient(first)) + "/documents?category=PRIOR_RECORD"), 0, 0);
        error(login(otherOwner).get(list + "?category=PRIOR_RECORD"), 404, "DOCUMENT_NOT_FOUND");
        error(readonly.get(list + "?category=UNSUPPORTED"), 400, "INVALID_INPUT");
        error(readonly.get(list + "?excludedCategory=UNSUPPORTED"), 400, "INVALID_INPUT");
    }

    private static void assertDocumentPage(HttpResponse<byte[]> response, int total, int pages, UUID... expected)
    {
        var page = json(response, 200);
        assertEquals(total, page.get("totalElements").asInt());
        assertEquals(pages, page.get("totalPages").asInt());
        var items = page.get("items");
        assertEquals(expected.length, items.size());
        for (int i = 0; i < expected.length; i++)
        {
            assertEquals(expected[i].toString(), items.get(i).get("id").asString());
        }
    }

    @Test
    void enforcesAuthenticationCsrfMembershipAssociationAndArchivedReadOnly() throws Exception
    {
        UUID patient = patient(first);
        UUID other = patient(first);
        UUID foreign = patient(second);
        UUID visit = consultation(other);
        Browser doctor = login(owner);
        UUID document = UUID.fromString(json(doctor.upload(patient, null, UUID.randomUUID(), png(0), true), 201)
            .get("id").asString());
        assertEquals(401, new Browser(port).get(docPath(patient, document) + "/content").statusCode());
        assertEquals(403, doctor.upload(patient, null, UUID.randomUUID(), png(0), false).statusCode());
        Browser readonly = login(reader);
        assertEquals(200, readonly.get(docPath(patient, document) + "/content").statusCode());
        error(readonly.upload(patient, null, UUID.randomUUID(), png(0), true), 403, "ACCESS_DENIED");
        error(readonly.patch(docPath(patient, document), Map.of("active", false)), 403, "ACCESS_DENIED");
        error(doctor.get(docPath(other, document)), 404, "DOCUMENT_NOT_FOUND");
        error(doctor.get(docPath(foreign, document)), 404, "DOCUMENT_NOT_FOUND");
        error(doctor.upload(patient, visit, UUID.randomUUID(), png(0), true), 404, "DOCUMENT_NOT_FOUND");
        jdbc.update("UPDATE " + table(first, "patients") + " SET archived_at=now() WHERE id=?", patient);
        assertEquals(200, doctor.get(docPath(patient, document) + "/content").statusCode());
        error(doctor.upload(patient, null, UUID.randomUUID(), png(0), true), 409, "PATIENT_ARCHIVED");
        error(doctor.patch(docPath(patient, document), Map.of("active", false)), 409, "PATIENT_ARCHIVED");
        assertEquals(0, count(foreign, "patient_documents"));
    }

    @Test
    void rejectsForgedPayloadKeepsJournalUntilRecoveryAndNeverTouchesAvailableOriginal() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID good = UUID.fromString(json(browser.upload(patient, null, UUID.randomUUID(), png(0), true), 201)
            .get("id").asString());
        error(browser.upload(patient, null, UUID.randomUUID(), "not an image".getBytes(StandardCharsets.UTF_8), true),
            415, "DOCUMENT_TYPE_UNSUPPORTED");
        assertEquals(2, count(patient, "patient_documents"));
        recover();
        assertEquals(1, count(patient, "patient_documents"));
        assertArrayEquals(png(0), browser.get(docPath(patient, good) + "/content").body());
    }

    @Test
    void patientErasureRetainsFailedReceiptsFencesRequestsAndRetriesWithoutRepeatConfirmation() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID document = UUID.fromString(json(browser.upload(patient, null, UUID.randomUUID(), png(0), true), 201)
            .get("id").asString());
        String stale = impact(browser, patient).get("confirmationToken").asString();
        json(browser.patch(docPath(patient, document), Map.of("active", false)), 200);
        error(browser.delete(base(patient), stale), 409, "DELETION_CONFIRMATION_STALE");
        JsonNode preview = impact(browser, patient);
        assertEquals(1, preview.get("documents").asInt());
        assertEquals(png(0).length, preview.get("documentBytes").asLong());
        var candidate = primary(document);
        storage.failCleanup = candidate;
        try
        {
            JsonNode accepted = json(browser.delete(base(patient), preview.get("confirmationToken").asString()), 202);
            String location = accepted.get("statusUrl").asString();
            assertEquals(accepted.get("id"), json(browser.delete(base(patient), null), 202).get("id"));
            error(browser.delete(docPath(patient, document), null), 409, "DOCUMENT_DELETION_PENDING");
            recover();
            JsonNode failed = json(browser.get(location), 200);
            assertEquals("FAILED", failed.get("state").asString());
            assertEquals(1, failed.get("remainingDocuments").asInt());
            assertEquals(1, count(patient, "patients", "id"));
            assertTrue(Files.exists(storage.original(candidate)));
            error(browser.get(docPath(patient, document) + "/content"), 409, "DOCUMENT_DELETION_PENDING");
            error(browser.upload(patient, null, UUID.randomUUID(), png(0), true), 409, "DOCUMENT_DELETION_PENDING");
            error(browser.patch(base(patient), Map.of("firstName", "Fictional change")),
                409, "DOCUMENT_DELETION_PENDING");
            error(login(writer).get(location), 403, "ACCESS_DENIED");
            storage.failCleanup = null;
            json(browser.post(location + "/retry"), 200);
            recover();
            assertEquals("COMPLETED", json(browser.get(location), 200).get("state").asString());
            assertEquals(0, count(patient, "patients", "id"));
            assertEquals(0, count(patient, "patient_documents"));
            assertFalse(Files.exists(storage.original(candidate)));
            json(browser.post(location + "/retry"), 200);
            assertAudit(document, "DELETE", owner, "OWNER");
        } finally
        {
            storage.failCleanup = null;
        }
    }

    @Test
    void mixedErasureStaysPendingForLiveWriterThenFailsOnlyForRemainingOriginalAndRetries() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0x4400);
        var targets = independentTransfers(browser, patient, bytes, 3);
        var blocked = targets.get(0);
        var erased = targets.get(1);
        var active = targets.get(2);
        json(browser.content(patient, blocked.uploadId(), bytes), 201);
        json(browser.content(patient, erased.uploadId(), bytes), 201);
        var blockedKey = primary(blocked.documentId());
        var erasedKey = primary(erased.documentId());
        var activeKey = primary(active.documentId());
        storage.failCleanup = blockedKey;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var published = storage.pause(active.uploadId(), PUBLISHED))
        {
            var upload = executor.submit(() -> browser.content(patient, active.uploadId(), bytes));
            published.awaitArrival();
            assertActive(activeKey);
            assertArrayEquals(bytes, Files.readAllBytes(storage.original(erasedKey)));
            String confirmation = impact(browser, patient).get("confirmationToken").asString();
            String location = json(browser.delete(base(patient), confirmation), 202).get("statusUrl").asString();
            recover();
            assertFalse(Files.exists(storage.original(erasedKey)));
            assertArrayEquals(bytes, Files.readAllBytes(storage.original(blockedKey)));
            assertArrayEquals(bytes, Files.readAllBytes(storage.original(activeKey)));
            assertArrayEquals(bytes, Files.readAllBytes(storage.scratch(activeKey).resolve("payload.stage")));
            assertEquals("PENDING", json(browser.get(location), 200).get("state").asString());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM "
                + table(first, "patient_document_upload_attempts") + " WHERE id=? AND erased AND scratch_clean",
                Integer.class, erased.uploadId()));
            assertEquals(3, count(patient, "patient_documents"));
            for (var target : targets)
            {
                assertEquals(0, deleteAudits(target.documentId()));
            }

            // A retry must consume the existing receipt, never erase this sibling a second time.
            storage.crashAfterErase = erasedKey;
            published.close();
            error(upload.get(10, TimeUnit.SECONDS), 409, "DOCUMENT_DELETION_PENDING");
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM "
                + table(first, "patient_document_upload_attempts")
                + " WHERE id=? AND writer_state='UNCERTAIN' AND cancelled AND NOT erased", Integer.class,
                active.uploadId()));
            json(browser.post(location + "/retry"), 200);
            recover();
            assertEquals("FAILED", json(browser.get(location), 200).get("state").asString());
            assertFalse(Files.exists(storage.original(activeKey)));
            assertFalse(Files.exists(storage.scratch(activeKey)));
            assertArrayEquals(bytes, Files.readAllBytes(storage.original(blockedKey)));
            assertEquals(3, count(patient, "patient_documents"));
            assertEquals(1, count(patient, "patients", "id"));
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM "
                + table(first, "patient_document_upload_attempts") + " WHERE id IN (?,?) AND erased AND scratch_clean",
                Integer.class, erased.uploadId(), active.uploadId()));

            storage.failCleanup = null;
            json(browser.post(location + "/retry"), 200);
            recover();
            assertEquals("COMPLETED", json(browser.get(location), 200).get("state").asString());
            json(browser.post(location + "/retry"), 200);
            recover();
            assertEquals(0, count(patient, "patients", "id"));
            assertEquals(0, count(patient, "patient_documents"));
            for (var candidate : List.of(blockedKey, erasedKey, activeKey))
            {
                assertFalse(Files.exists(storage.original(candidate)));
                assertFalse(Files.exists(storage.scratch(candidate)));
                assertEquals(0, count(candidate.attemptId(), "patient_document_upload_attempts", "id"));
            }
            for (var target : targets)
            {
                assertEquals(1, deleteAudits(target.documentId()));
                assertAudit(target.documentId(), "DELETE", owner, "OWNER");
            }
        } finally
        {
            storage.crashAfterErase = null;
            storage.failCleanup = null;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyMatchingProviderCanProbeAndUnresolvedCallsStopAtManualReview(boolean deleting) throws Exception
    {
        var browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0x4411);
        String attempts = table(first, "patient_document_upload_attempts");
        try (var provider = new S3DelayedMutationFixture("CREATE"); var client = provider.client())
        {
            var hosted = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals", ROOT.resolve("scratch"),
                new DocumentUploadValidator());
            storage.hosted = hosted;
            var reservation = reserve(browser, patient, bytes);
            UUID id = reservation.uploadId();
            provider.releaseResponse();
            error(browser.content(patient, id, bytes), 503, "DOCUMENT_STORAGE_UNAVAILABLE");
            assertTrue(jdbc.queryForObject("SELECT settlement_recovery='RETRY_1M' AND recover_after="
                + "updated_at+interval '1 minute' FROM " + attempts + " WHERE id=?", Boolean.class, id));
            String initial = jdbc.queryForObject("SELECT recover_after::text FROM " + attempts + " WHERE id=?",
                String.class, id);
            String token = deleting ? impact(browser, patient).get("confirmationToken").asString() : null;
            String location = deleting ? json(browser.delete(base(patient), token), 202).get("statusUrl").asString()
                : null;
            recover(); // Neither acceptance nor a routine scan should shorten the one-minute wait.
            assertEquals(initial, jdbc.queryForObject("SELECT recover_after::text FROM " + attempts + " WHERE id=?",
                String.class, id));
            makeDue(id);
            String timestamps = "SELECT recover_after::text || '/' || updated_at::text FROM " + attempts
                + " WHERE id=?";
            String before = jdbc.queryForObject(timestamps, String.class, id);
            storage.hosted = null; // Same tenant, same volume, wrong provider.
            try (var logs = AuditFailureLogCapture.open())
            {
                recover();
                assertEquals(0, logs.warningsForAttempt(id));
            }
            assertEquals(0, provider.listings());
            assertEquals(before, jdbc.queryForObject(timestamps, String.class, id), "LOCAL must not claim S3 work");
            if (deleting)
            {
                assertTrue(jdbc.queryForObject("SELECT retry_at IS NULL AND claim_id IS NULL FROM "
                    + table(first, "patient_document_deletions") + " WHERE patient_id=?", Boolean.class, patient));
            }
            storage.hosted = hosted;
            try (var logs = AuditFailureLogCapture.open())
            {
                int probes = 0;
                for (String expected : List.of("RETRY_15M", "RETRY_OVERNIGHT", "NEEDS_MANUAL_REVIEW"))
                {
                    if (deleting)
                    {
                        json(browser.post(location + "/retry"), 200);
                    }
                    makeDue(id); // Advance the stored deadline; do not sleep or change the system clock.
                    recover();
                    assertEquals(++probes, provider.listings(), "One read-only lookup per due CREATE");
                    String due = switch (expected)
                    {
                        case "RETRY_15M" -> "recover_after=updated_at+interval '15 minutes'";
                        case "RETRY_OVERNIGHT" -> "recover_after=(date_trunc('day',updated_at AT TIME ZONE 'UTC')"
                            + "+interval '1 day 2 hours') AT TIME ZONE 'UTC'";
                        default -> "true";
                    };
                    assertTrue(jdbc.queryForObject("SELECT settlement_recovery=? AND " + due + " AND NOT erased"
                        + " AND provider_phase='CREATING' FROM " + attempts + " WHERE id=?",
                        Boolean.class, expected, id));
                    String scheduled = jdbc.queryForObject(timestamps, String.class, id);
                    if (deleting)
                    {
                        json(browser.post(location + "/retry"), 200);
                    }
                    recover();
                    assertEquals(scheduled, jdbc.queryForObject(timestamps, String.class, id));
                }
                makeDue(id); // Even a past deadline and new worker pass cannot resurrect manual review.
                recover();
                assertEquals(3, provider.listings(), "Retries and later scans must not issue extra probes");
                provider.assertHealthy();
                logs.event(null, "DOCUMENT_RECOVERY_REVIEW_REQUIRED", "attemptId=" + id, "outcome=NEEDS_MANUAL_REVIEW");
                assertEquals(1, logs.warningsForAttempt(id));
            }
            assertEquals(1, count(reservation.documentId(), "patient_documents", "id"));
            assertEquals(0, deleteAudits(reservation.documentId()));
            assertEquals(1, provider.dispatches());
            assertEquals(0, provider.aborts());
            assertEquals(0, provider.deletes());
        } finally
        {
            storage.hosted = null;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostedLeavesFilesystemRecoveryForLocalEvenOnTheSameVolume(boolean deleting) throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        var reservation = reserve(browser, patient, png(0x4403));
        UUID id = reservation.uploadId();
        var candidate = primary(reservation.documentId());
        assertEquals(Provider.FILESYSTEM, candidate.provider());
        String attempts = table(first, "patient_document_upload_attempts");
        jdbc.update("UPDATE " + attempts + " SET reserve_until=now()-interval '1 minute' WHERE id=?", id);
        String token = deleting ? impact(browser, patient).get("confirmationToken").asString() : null;
        String location = deleting ? json(browser.delete(base(patient), token), 202).get("statusUrl").asString() : null;
        makeDue(id);
        String clocks = "SELECT recover_after::text || '/' || updated_at::text FROM " + attempts + " WHERE id=?";
        String before = jdbc.queryForObject(clocks, String.class, id);
        try (var provider = new S3DelayedMutationFixture("CREATE"); var client = provider.client();
             var logs = AuditFailureLogCapture.open())
        {
            storage.hosted = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals",
                ROOT.resolve("scratch"), new DocumentUploadValidator());
            recover();
            assertEquals(before, jdbc.queryForObject(clocks, String.class, id), "HOSTED must not claim LOCAL work");
            assertEquals(0, logs.warningsForAttempt(id));
            assertEquals(0, provider.listings());
            assertEquals(0, provider.dispatches());
            provider.assertHealthy();
            if (deleting)
            {
                assertTrue(jdbc.queryForObject("SELECT retry_at IS NULL AND claim_id IS NULL FROM "
                    + table(first, "patient_document_deletions") + " WHERE patient_id=?", Boolean.class, patient));
            }
        } finally
        {
            storage.hosted = null;
        }
        recover();
        assertEquals(0, count(id, "patient_document_upload_attempts", "id"));
        assertEquals(0, count(reservation.documentId(), "patient_documents", "id"));
        if (deleting)
        {
            assertEquals("COMPLETED", json(browser.get(location), 200).get("state").asString());
            assertEquals(1, deleteAudits(reservation.documentId()));
        }
    }

    @ParameterizedTest
    @CsvSource({"CREATE,CreateMultipartUploadRequest,CREATE_NOT_SENT", "UPLOAD_PART,UploadPartRequest,PART_NOT_SENT",
                "COMPLETE,CompleteMultipartUploadRequest,COMPLETE_NOT_SENT"})
    void localSdkFailureRecordsNonDispatchWithoutAcknowledgingOrErasing(String phase, String request, String expected)
        throws Exception
    {
        var browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0x4402);
        try (var provider = new S3DelayedMutationFixture(phase); var client = provider.failBeforeSigning(request))
        {
            provider.releaseResponse(); // A regression must fail an assertion, not hang the wire fixture.
            storage.hosted = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals",
                ROOT.resolve("scratch"), new DocumentUploadValidator());
            var reservation = reserve(browser, patient, bytes);
            var candidate = primary(reservation.documentId());
            provider.expectKey(candidate.key()); // Even a never-dispatched CREATE has a journal-owned cleanup prefix.
            error(browser.content(patient, reservation.uploadId(), bytes), 503, "DOCUMENT_STORAGE_UNAVAILABLE");
            assertEquals(0, provider.dispatches());
            String attemptTable = table(first, "patient_document_upload_attempts");
            assertEquals(expected, jdbc.queryForObject("SELECT provider_phase FROM " + attemptTable + " WHERE id=?",
                String.class, reservation.uploadId()));
            assertTrue(jdbc.queryForObject("SELECT NOT erased AND writer_state='UNCERTAIN' FROM " + attemptTable
                + " WHERE id=?", Boolean.class, reservation.uploadId()));
            assertEquals(0, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
            assertEquals(0, provider.aborts());
            assertEquals(0, provider.deletes());
            assertEquals(!"CREATE".equals(phase), provider.hasArtifacts());
            makeDue(reservation.uploadId());
            recover();
            provider.assertErased();
            assertEquals("CREATE".equals(phase) ? 0 : 1, provider.aborts());
            assertEquals(0, provider.deletes());
            assertEquals(0, provider.dispatches(), "Recovery must not resend the failed mutation");
            assertFalse(Files.exists(storage.scratch(candidate)));
            assertEquals(0, count(reservation.uploadId(), "patient_document_upload_attempts", "id"));
            assertEquals(0, deleteAudits(reservation.documentId()));
        } finally
        {
            storage.hosted = null;
        }
    }

    @Test
    void failedHostedVerificationKeepsCompletedJournalButNeverPublishes() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0x4400);
        try (var provider = new S3DelayedMutationFixture("VERIFY"); var client = provider.client())
        {
            storage.hosted = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals",
                ROOT.resolve("scratch"), new DocumentUploadValidator());
            var reservation = reserve(browser, patient, bytes);
            error(browser.content(patient, reservation.uploadId(), bytes), 503, "DOCUMENT_STORAGE_UNAVAILABLE");
            provider.awaitReceived();
            provider.assertHealthy();
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM "
                + table(first, "patient_document_upload_attempts") + " WHERE id=? AND provider_phase='COMPLETED'"
                + " AND NOT erased", Integer.class, reservation.uploadId()));
            assertEquals(0, json(browser.get(base(patient) + "/documents"), 200).get("totalElements").asInt());
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
                + " WHERE entity_type='document' AND entity_id=? AND operation='CREATE'", Integer.class,
                reservation.documentId()));
            assertTrue(provider.hasArtifacts());
            assertEquals(0, provider.aborts());
            assertEquals(0, provider.deletes());
            makeDue(reservation.uploadId());
            recover();
            provider.assertErased();
            assertEquals(0, provider.aborts());
            assertEquals(1, provider.deletes());
        } finally
        {
            storage.hosted = null;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPLOAD_PART", "COMPLETE"})
    void consultationErasureWaitsForTheFailedUploadsExactProviderCall(String phase) throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID visit = consultation(patient);
        byte[] bytes = png(0x4400);
        try (var provider = new S3DelayedMutationFixture(phase); var client = provider.client())
        {
            storage.hosted = new S3OriginalDocumentStorage(client, "fictional-bucket", "originals",
                ROOT.resolve("scratch"), new DocumentUploadValidator());
            JsonNode row = json(browser.reserve(patient, visit, UUID.randomUUID(), bytes.length, true), 201);
            UUID document = UUID.fromString(row.get("documentId").asString());
            UUID attempt = UUID.fromString(row.get("uploadId").asString());
            var candidate = primary(document);
            assertEquals(Provider.S3, candidate.provider());
            // Fail the actual PUT while its original provider request can still apply a mutation.
            provider.releaseResponse();
            error(browser.content(patient, attempt, bytes), 503, "DOCUMENT_STORAGE_UNAVAILABLE");
            String location = json(browser.delete(base(patient) + "/consultations/" + visit, null), 202)
                .get("statusUrl").asString();
            recover();
            assertEquals("PENDING", json(browser.get(location), 200).get("state").asString());
            assertEquals(1, count(visit, "consultations", "id"));
            assertEquals(0, deleteAudits(document));
            assertArrayEquals(bytes, Files.readAllBytes(storage.scratch(candidate).resolve("payload.stage")));
            assertEquals(0, provider.aborts());
            assertEquals(0, provider.deletes());

            provider.applyLateEffect();
            provider.assertLateArtifact(bytes);
            json(browser.post(location + "/retry"), 200);
            recover();
            assertEquals("PENDING", json(browser.get(location), 200).get("state").asString());
            makeDue(attempt); // Retrying the deletion never shortens this attempt's evidence deadline.
            recover();
            assertEquals("COMPLETED", json(browser.get(location), 200).get("state").asString());
            provider.assertErased();
            assertEquals(1, provider.dispatches());
            assertFalse(Files.exists(storage.scratch(candidate)));
            assertEquals(0, count(attempt, "patient_document_upload_attempts", "id"));
            assertEquals(0, count(document, "patient_documents", "id"));
            assertEquals(0, count(visit, "consultations", "id"));
            assertEquals(1, count(patient, "patients", "id"));
            assertEquals(1, deleteAudits(document));
        } finally
        {
            storage.hosted = null;
        }
    }

    @Test
    void singleDocumentErasurePreservesItsConsultationPatientAndSiblingOriginals() throws Exception
    {
        Browser doctor = login(owner);
        UUID patient = patient(first);
        UUID visit = consultation(patient);
        UUID request = UUID.randomUUID();
        byte[] bytes = png(0);
        UUID document = UUID.fromString(json(doctor.upload(patient, visit, request, bytes, true), 201)
            .get("id").asString());
        UUID sibling = uploaded(doctor, patient, visit);
        UUID general = uploaded(doctor, patient, null);
        UUID appointment = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(first, "appointments")
            + " (id,patient_id,starts_at,ends_at,duration_minutes,status,created_at,updated_at,created_by,updated_by)"
            + " VALUES (?,?,now(),now()+interval '30 minutes',30,'CANCELLED',now(),now(),?,?)",
            appointment, patient, owner, owner);
        String path = docPath(patient, document);
        var candidate = primary(document);
        error(login(writer).delete(path, null), 403, "ACCESS_DENIED");
        error(login(reader).delete(path, null), 403, "ACCESS_DENIED");
        UUID foreign = patient(second);
        error(login(otherOwner).delete(docPath(foreign, document), null), 404, "DOCUMENT_NOT_FOUND");
        error(doctor.delete(docPath(patient(first), document), null), 404, "DOCUMENT_NOT_FOUND");
        assertEquals(403, doctor.send(doctor.request(path).DELETE()).statusCode());

        JsonNode accepted = json(doctor.delete(path, null), 202);
        String location = accepted.get("statusUrl").asString();
        assertEquals("DOCUMENT", accepted.get("targetKind").asString());
        assertEquals("PENDING", accepted.get("state").asString());
        assertEquals(1, accepted.get("remainingDocuments").asInt());
        UUID operation = UUID.fromString(accepted.get("id").asString());
        assertTrue(deletionDue(operation, candidate.ownerId()), "Canonical discovery must expose a due file intent");
        assertFalse(deletionDue(operation, UUID.randomUUID()), "Another storage owner must not discover the intent");
        assertEquals(accepted.get("id"), json(doctor.delete(path, null), 202).get("id"));
        error(doctor.delete(base(patient), null), 409, "DOCUMENT_DELETION_PENDING");
        error(doctor.delete(base(patient) + "/consultations/" + visit, null), 409, "DOCUMENT_DELETION_PENDING");
        error(doctor.get(path + "/download"), 409, "DOCUMENT_DELETION_PENDING");
        error(doctor.reserve(patient, visit, request, bytes.length, true), 409, "DOCUMENT_DELETION_PENDING");
        json(doctor.patch(base(patient), Map.of("firstName", "Fictional updated name")), 200);
        assertEquals(0, deleteAudits(document));
        assertTrue(Files.exists(storage.original(candidate)));
        UUID later = uploaded(doctor, patient, visit);
        assertArrayEquals(png(0), doctor.get(docPath(patient, sibling) + "/download").body());

        storage.failCleanup = candidate;
        try
        {
            recover();
            assertEquals("FAILED", json(doctor.get(location), 200).get("state").asString());
            assertTrue(Files.exists(storage.original(candidate)));
            assertEquals(0, deleteAudits(document));
        } finally
        {
            storage.failCleanup = null;
        }
        json(doctor.post(location + "/retry"), 200);
        recover();
        var done = json(doctor.get(location), 200);
        assertEquals("COMPLETED", done.get("state").asString());
        assertEquals(0, done.get("remainingDocuments").asInt());
        assertFalse(Files.exists(storage.original(candidate)));
        assertFalse(Files.exists(storage.scratch(candidate)));
        error(doctor.get(path + "/download"), 404, "DOCUMENT_NOT_FOUND");
        assertEquals(0, count(document, "patient_document_upload_attempts", "document_id"));
        assertEquals(1, count(patient, "patients", "id"));
        assertEquals(1, count(visit, "consultations", "id"));
        assertEquals(1, count(appointment, "appointments", "id"));
        assertEquals(1, deleteAudits(document));
        assertAudit(document, "DELETE", owner, "OWNER");
        for (var kept : List.of(sibling, general, later))
        {
            assertArrayEquals(png(0), doctor.get(docPath(patient, kept) + "/download").body());
            assertEquals(0, deleteAudits(kept));
        }
    }

    @Test
    void consultationErasureLeavesGeneralAndOtherConsultationOriginalsAndParentIntact() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID firstVisit = consultation(patient);
        UUID otherVisit = consultation(patient);
        UUID general = uploaded(browser, patient, null);
        UUID removed = uploaded(browser, patient, firstVisit);
        UUID kept = uploaded(browser, patient, otherVisit);
        var removedCandidate = primary(removed);
        assertEquals(2, json(browser.get(base(patient) + "/documents?scope=consultation"), 200)
            .get("totalElements").asInt());
        assertEquals(1, json(browser.get(base(patient) + "/documents?scope=general"), 200)
            .get("totalElements").asInt());
        assertEquals(1, json(browser.get(base(patient) + "/documents?scope=consultation&consultationId=" + firstVisit),
            200).get("totalElements").asInt());
        JsonNode accepted = json(browser.delete(base(patient) + "/consultations/" + firstVisit, null), 202);
        error(browser.delete(docPath(patient, removed), null), 409, "DOCUMENT_DELETION_PENDING");
        byte[] laterBytes = png(0xff1199);
        error(browser.reserve(patient, firstVisit, UUID.randomUUID(), laterBytes.length, true),
            409, "DOCUMENT_DELETION_PENDING");
        UUID later = UUID.fromString(json(browser.upload(patient, otherVisit, UUID.randomUUID(), laterBytes, true), 201)
            .get("id").asString());
        recover();
        assertEquals("COMPLETED", json(browser.get(accepted.get("statusUrl").asString()), 200)
            .get("state").asString());
        assertEquals(3, count(patient, "patient_documents"));
        assertEquals(1, count(patient, "patients", "id"));
        assertEquals(1, count(patient, "consultations"));
        assertFalse(Files.exists(storage.original(removedCandidate)));
        assertFalse(Files.exists(storage.scratch(removedCandidate)));
        assertArrayEquals(png(0), browser.get(docPath(patient, general) + "/content").body());
        assertArrayEquals(png(0), browser.get(docPath(patient, kept) + "/content").body());
        var unrelated = browser.get(docPath(patient, later) + "/content");
        assertEquals(200, unrelated.statusCode());
        assertArrayEquals(laterBytes, unrelated.body());
        assertEquals(0, deleteAudits(general));
        assertEquals(0, deleteAudits(kept));
        assertEquals(0, deleteAudits(later));
        assertEquals(1, deleteAudits(removed));
        assertAudit(removed, "DELETE", owner, "OWNER");
    }

    @Test
    void recoverySelectedBeforePublicationCannotEraseNowAvailableOriginal() throws Exception
    {
        Browser browser = login(writer);
        UUID patient = patient(first);
        byte[] bytes = png(0xff00);
        var reserved = reserve(browser, patient, bytes);
        var candidate = primary(reserved.documentId());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var writerPause = storage.pause(reserved.uploadId(), READING);
             var selected = storage.pause(reserved.uploadId(), CLEANUP_SELECTED))
        {
            var upload = executor.submit(() -> browser.content(patient, reserved.uploadId(), bytes));
            writerPause.awaitArrival();
            assertActive(candidate);
            // A second content request cannot take over the same primary key, even for the reserving actor.
            error(browser.content(patient, reserved.uploadId(), bytes), 409, "DOCUMENT_UPLOAD_PENDING");
            assertActive(candidate);
            makeDue(reserved.uploadId());
            var worker = executor.submit(this::recover);
            selected.awaitArrival(); // Selection and UPLOADING routing happened, but the cleanup guard is not held.
            writerPause.close();
            assertEquals(reserved.documentId().toString(), json(upload.get(10, TimeUnit.SECONDS), 201)
                .get("id").asString());
            var available = json(browser.get(docPath(patient, reserved.documentId())), 200);
            assertEquals(reserved.documentId().toString(), available.get("id").asString());
            selected.close();
            worker.get(10, TimeUnit.SECONDS);
        }
        assertArrayEquals(bytes, Files.readAllBytes(storage.original(candidate)));
        assertFalse(Files.exists(storage.scratch(candidate)));
        var content = browser.get(docPath(patient, reserved.documentId()) + "/content");
        assertEquals(200, content.statusCode());
        assertArrayEquals(bytes, content.body());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "patient_document_upload_attempts")
            + " WHERE id=? AND writer_state='SETTLED' AND scratch_clean AND NOT erased AND NOT cancelled",
            Integer.class, reserved.uploadId()));
        assertAudit(reserved.documentId(), "CREATE", writer, "SECRETARY");
    }

    @ParameterizedTest
    @EnumSource(value = Point.class, names = {"PARTIALLY_WRITTEN", "PUBLISHED"})
    void acceptedIntentFencesAlreadyAdmittedUploadAndRecoveryWaitsForPhysicalLease(Point boundary) throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0);
        var reserved = reserve(browser, patient, bytes);
        var candidate = primary(reserved.documentId());
        var waiting = reserve(browser, patient, bytes);
        var waitingKey = primary(waiting.documentId());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var transfer = storage.pause(reserved.uploadId(), boundary))
        {
            var upload = executor.submit(() -> browser.content(patient, reserved.uploadId(), bytes));
            transfer.awaitArrival();
            assertActive(candidate);
            Path payload = storage.scratch(candidate).resolve("payload.stage");
            byte[] spooled = Files.readAllBytes(payload);
            if (boundary == PUBLISHED)
            {
                assertArrayEquals(bytes, spooled);
                assertArrayEquals(bytes, Files.readAllBytes(storage.original(candidate)));
            } else
            {
                assertTrue(spooled.length > 0 && spooled.length < bytes.length);
                assertArrayEquals(Arrays.copyOf(bytes, spooled.length), spooled);
                assertFalse(Files.exists(storage.original(candidate)));
            }
            JsonNode preview = impact(browser, patient);
            assertEquals(2, preview.get("incompleteUploads").asInt());
            JsonNode accepted = json(browser.delete(base(patient), preview.get("confirmationToken").asString()), 202);
            UUID operation = UUID.fromString(accepted.get("id").asString());
            String location = accepted.get("statusUrl").asString();
            error(browser.reserve(patient, null, UUID.randomUUID(), bytes.length, true),
                409, "DOCUMENT_DELETION_PENDING");
            error(browser.content(patient, waiting.uploadId(), bytes), 409, "DOCUMENT_DELETION_PENDING");
            assertFalse(Files.exists(storage.scratch(waitingKey)));
            assertFalse(Files.exists(storage.original(waitingKey)));
            assertTrue(deletionDue(operation, candidate.ownerId()));
            assertFalse(deletionDue(operation, UUID.randomUUID()));
            recover();
            JsonNode pending = json(browser.get(location), 200);
            assertEquals("PENDING", pending.get("state").asString());
            assertEquals(2, pending.get("remainingDocuments").asInt());
            assertFalse(deletionDue(operation, candidate.ownerId()));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM "
                + table(first, "patient_document_upload_attempts")
                + " WHERE id=? AND writer_state='ACTIVE' AND cancelled AND NOT erased", Integer.class,
                reserved.uploadId()));
            assertEquals(2, count(patient, "patient_documents"));
            assertEquals(1, count(patient, "patients", "id"));
            assertEquals(0, deleteAudits(reserved.documentId()));
            assertArrayEquals(spooled, Files.readAllBytes(payload));
            if (boundary == PUBLISHED)
            {
                assertArrayEquals(bytes, Files.readAllBytes(storage.original(candidate)));
            } else
            {
                assertFalse(Files.exists(storage.original(candidate)));
            }

            transfer.close();
            error(upload.get(10, TimeUnit.SECONDS), 409, "DOCUMENT_DELETION_PENDING");
            if (boundary == PUBLISHED)
            {
                assertArrayEquals(bytes, Files.readAllBytes(storage.original(candidate)));
            } else
            {
                assertFalse(Files.exists(storage.original(candidate)));
            }
            json(browser.post(location + "/retry"), 200);
            assertTrue(deletionDue(operation, candidate.ownerId()));
            recover();
            assertEquals("COMPLETED", json(browser.get(location), 200).get("state").asString());
            assertFalse(Files.exists(storage.original(candidate)));
            assertFalse(Files.exists(storage.scratch(candidate)));
            assertEquals(0, count(reserved.uploadId(), "patient_document_upload_attempts", "id"));
            assertEquals(0, count(waiting.uploadId(), "patient_document_upload_attempts", "id"));
            assertFalse(Files.exists(storage.scratch(waitingKey)));
            assertFalse(Files.exists(storage.original(waitingKey)));
            assertEquals(0, count(patient, "patient_documents"));
            assertEquals(0, count(patient, "patients", "id"));
            assertAudit(reserved.documentId(), "DELETE", owner, "OWNER");
            assertAudit(waiting.documentId(), "DELETE", owner, "OWNER");
        }
    }

    @Test
    void abandonedActiveWriterScratchIsRecoveredWithoutReusingTheAttemptOrDeletingPublishedBytes() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0x4400);
        UUID available = uploaded(browser, patient, null);
        var reserved = reserve(browser, patient, bytes);
        var candidate = primary(reserved.documentId());
        storage.stopAtPublication = candidate;
        try
        {
            assertEquals(500, browser.content(patient, reserved.uploadId(), bytes).statusCode());
        } finally
        {
            storage.stopAtPublication = null;
        }
        // No cooperative request can settle it: the injected loss bypassed the UNCERTAIN update.
        assertActive(candidate);
        Path scratch = storage.scratch(candidate);
        assertTrue(Files.isRegularFile(scratch.resolve("owner.marker")));
        assertArrayEquals(bytes, Files.readAllBytes(scratch.resolve("payload.stage")));
        assertFalse(Files.exists(storage.original(candidate)));
        error(browser.content(patient, reserved.uploadId(), bytes), 409, "DOCUMENT_UPLOAD_PENDING");
        makeDue(reserved.uploadId());
        recover();

        assertEquals(0, count(reserved.uploadId(), "patient_document_upload_attempts", "id"));
        assertEquals(0, count(reserved.documentId(), "patient_documents", "id"));
        assertEquals(1, count(patient, "patient_documents"));
        assertFalse(Files.exists(scratch));
        assertFalse(Files.exists(storage.original(candidate)));
        error(browser.content(patient, reserved.uploadId(), bytes), 404, "DOCUMENT_UPLOAD_NOT_FOUND");
        var protectedOriginal = browser.get(docPath(patient, available) + "/content");
        assertEquals(200, protectedOriginal.statusCode());
        assertArrayEquals(png(0), protectedOriginal.body());
        assertEquals(0, deleteAudits(available));
    }

    @Test
    void restartAfterPhysicalEraseBeforeAcknowledgementRetriesTheSameReceipt() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        byte[] bytes = png(0x4400);
        var reserved = reserve(browser, patient, bytes);
        var candidate = primary(reserved.documentId());
        json(browser.content(patient, reserved.uploadId(), bytes), 201);
        assertArrayEquals(bytes, Files.readAllBytes(storage.original(candidate)));
        JsonNode accepted = json(browser.delete(base(patient), impact(browser, patient)
            .get("confirmationToken").asString()), 202);
        UUID operation = UUID.fromString(accepted.get("id").asString());
        String location = accepted.get("statusUrl").asString();
        storage.crashAfterErase = candidate;
        try
        {
            assertThrows(ClinicalDocumentStorageFixture.WorkerStopped.class, this::recover);
        } finally
        {
            storage.crashAfterErase = null;
        }
        assertFalse(TenantContext.isPresent());
        assertFalse(Files.exists(storage.original(candidate)));
        assertFalse(Files.exists(storage.scratch(candidate)));
        JsonNode interrupted = json(browser.get(location), 200);
        assertEquals("CLEANING", interrupted.get("state").asString());
        assertEquals(1, interrupted.get("remainingDocuments").asInt());
        assertEquals(1, count(patient, "patients", "id"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "patient_document_upload_attempts")
            + " WHERE id=? AND cancelled AND NOT erased", Integer.class, reserved.uploadId()));
        assertEquals(0, deleteAudits(reserved.documentId()));
        error(browser.get(docPath(patient, reserved.documentId()) + "/content"), 409, "DOCUMENT_DELETION_PENDING");

        // Advance only the deceased worker's claim, not its erasure receipt or the clinical state.
        assertEquals(1, jdbc.update("UPDATE " + table(first, "patient_document_deletions")
            + " SET claimed_until=now()-interval '1 second' WHERE id=? AND state='CLEANING' AND claim_id IS NOT NULL",
            operation));
        assertTrue(deletionDue(operation, candidate.ownerId()));
        recover();
        assertEquals("COMPLETED", json(browser.get(location), 200).get("state").asString());
        assertEquals(0, count(patient, "patients", "id"));
        assertEquals(0, count(reserved.uploadId(), "patient_document_upload_attempts", "id"));
        assertEquals(0, count(patient, "patient_documents"));
        assertFalse(Files.exists(storage.original(candidate)));
        assertFalse(Files.exists(storage.scratch(candidate)));
        json(browser.post(location + "/retry"), 200);
        recover();
        assertEquals(1, deleteAudits(reserved.documentId()));
        assertAudit(reserved.documentId(), "DELETE", owner, "OWNER");
    }

    @Test
    void fourPhysicalTransfersLeaveTheRuntimePoolFreeForReadsDeletionRecoveryAndPublication() throws Exception
    {
        Browser author = login(writer);
        Browser doctor = login(owner);
        Browser readonly = login(reader);
        UUID patient = patient(first);
        UUID visit = consultation(patient);
        UUID readable = uploaded(author, patient, null);
        UUID victim = patient(first);
        var erased = primary(uploaded(doctor, victim, null));
        String confirmation = impact(doctor, victim).get("confirmationToken").asString();
        byte[] bytes = png(0xff00);
        var reserved = independentTransfers(author, patient, bytes, 5, erased);
        assertEquals(4, dataSource.getMaximumPoolSize());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor())
        {
            List<Future<HttpResponse<byte[]>>> uploads = new ArrayList<>();
            List<ClinicalDocumentStorageFixture.Pause> pauses = new ArrayList<>();
            try
            {
                for (int index = 0; index < 4; index++)
                {
                    var attempt = reserved.get(index);
                    pauses.add(storage.pause(attempt.uploadId(), index == 3 ? PUBLISHED : READING));
                    uploads.add(executor.submit(() -> author.content(patient, attempt.uploadId(), bytes)));
                }
                for (var pause : pauses)
                {
                    pause.awaitArrival();
                }
                // All four real requests still own physical guards. Even the entire ordinary pool is borrowable.
                var poolProbe = executor.submit(this::borrowWholeRuntimePool);
                try
                {
                    assertEquals(4, poolProbe.get(10, TimeUnit.SECONDS));
                } finally
                {
                    poolProbe.cancel(true);
                }
                var detail = executor.submit(() -> readonly.get(base(patient)));
                var visits = executor.submit(() -> readonly.get(base(patient) + "/consultations"));
                var read = executor.submit(() -> readonly.get(docPath(patient, readable) + "/content"));
                var delete = executor.submit(() -> doctor.delete(base(victim), confirmation));
                var fifth = reserved.get(4);
                var excess = executor.submit(() -> author.content(patient, fifth.uploadId(), bytes));
                assertEquals(patient.toString(), json(detail.get(10, TimeUnit.SECONDS), 200).get("id").asString());
                var page = json(visits.get(10, TimeUnit.SECONDS), 200);
                assertEquals(1, page.get("totalElements").asInt());
                assertEquals(visit.toString(), page.get("content").get(0).get("id").asString());
                var downloaded = read.get(10, TimeUnit.SECONDS);
                assertEquals(200, downloaded.statusCode());
                assertArrayEquals(png(0), downloaded.body());
                String status = json(delete.get(10, TimeUnit.SECONDS), 202).get("statusUrl").asString();
                error(excess.get(10, TimeUnit.SECONDS), 503, "DOCUMENT_UPLOAD_BUSY");
                executor.submit(this::recover).get(10, TimeUnit.SECONDS);
                assertEquals("COMPLETED", json(doctor.get(status), 200).get("state").asString());
                assertFalse(Files.exists(storage.original(erased)));
                assertFalse(Files.exists(storage.scratch(erased)));

                // Free just one writer slot. Publication and a new admitted transfer progress with three still stuck.
                pauses.get(3).close();
                json(uploads.get(3).get(10, TimeUnit.SECONDS), 201);
                assertEquals(fifth.documentId().toString(), json(author.content(patient, fifth.uploadId(), bytes), 201)
                    .get("id").asString());
                assertArrayEquals(bytes, readonly.get(docPath(patient, fifth.documentId()) + "/content").body());
            } finally
            {
                pauses.forEach(ClinicalDocumentStorageFixture.Pause::close);
            }
            for (int index = 0; index < 4; index++)
            {
                var doc = reserved.get(index).documentId();
                assertEquals(doc.toString(), json(uploads.get(index).get(10, TimeUnit.SECONDS), 201)
                    .get("id").asString());
                assertArrayEquals(bytes, readonly.get(docPath(patient, doc) + "/content").body());
            }
        }
    }

    @Test
    void trustedRecoveryEnumeratesReadyTenantsAndDisposesContextOnSuccessAndFailure()
    {
        assertTrue(scheduling.getScheduledTasks().stream()
            .anyMatch(task -> task.getTask().getRunnable().toString().contains("PatientDocumentRecoveryWorker")));
        assertTrue(tenants.readyCabinets().contains(first.cabinetId()));
        jdbc.update("UPDATE " + platformTable("cabinets") + " SET migration_status='MIGRATION_FAILED' WHERE id=?",
            second.cabinetId());
        try
        {
            assertFalse(tenants.readyCabinets().contains(second.cabinetId()));
            assertEquals(first.cabinetId(), tenants.execute(first.cabinetId(), TenantContext::requireCabinetId));
            assertThrows(IllegalStateException.class, () -> tenants.execute(first.cabinetId(), () ->
            {
                throw new IllegalStateException("Fictional recovery failure");
            }));
            assertFalse(TenantContext.isPresent());
            assertThrows(RuntimeException.class, () -> tenants.execute(second.cabinetId(), () -> true));
            assertFalse(TenantContext.isPresent());
        } finally
        {
            jdbc.update("UPDATE " + platformTable("cabinets") + " SET migration_status='READY' WHERE id=?",
                second.cabinetId());
        }
    }

    private void recover()
    {
        tenants.execute(first.cabinetId(), () ->
        {
            recovery.recoverTenant();
            return null;
        });
        assertFalse(TenantContext.isPresent());
    }

    private static PatientDocumentUploadService.Reservation reserve(Browser browser, UUID patient, byte[] bytes)
        throws Exception
    {
        JsonNode row = json(browser.reserve(patient, null, UUID.randomUUID(), bytes.length, true), 201);
        return new PatientDocumentUploadService.Reservation(UUID.fromString(row.get("uploadId").asString()),
            UUID.fromString(row.get("documentId").asString()));
    }

    private Candidate primary(UUID document)
    {
        return jdbc.queryForObject("SELECT a.storage_provider,a.storage_key,a.id,a.owner_id,a.instance_id FROM "
            + table(first, "patient_document_upload_attempts") + " a JOIN " + table(first, "patient_documents")
            + " d ON d.id=a.document_id AND d.storage_key=a.storage_key AND d.storage_provider=a.storage_provider"
            + " WHERE d.id=?", (row, index) -> new Candidate(Provider.valueOf(row.getString(1)), row.getString(2),
                row.getObject(3, UUID.class), row.getObject(4, UUID.class), row.getObject(5, UUID.class)), document);
    }

    private void assertActive(Candidate candidate)
    {
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "patient_document_upload_attempts")
            + " WHERE id=? AND writer_state='ACTIVE' AND NOT cancelled AND NOT erased", Integer.class,
            candidate.attemptId()));
    }

    private void makeDue(UUID attempt)
    {
        assertEquals(1, jdbc.update("UPDATE " + table(first, "patient_document_upload_attempts")
            + " SET recover_after=now()-interval '1 second' WHERE id=?", attempt));
    }

    private boolean deletionDue(UUID operation, UUID volume)
    {
        return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + table(first, "patient_document_deletions_due")
            + "(?,?) WHERE operation_id=?)", Boolean.class, volume, storage.provider().name(), operation);
    }

    private int deleteAudits(UUID document)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type='document' AND entity_id=? AND operation='DELETE'", Integer.class, document);
    }

    private List<PatientDocumentUploadService.Reservation> independentTransfers(Browser browser, UUID patient,
        byte[] bytes, int required, Candidate... exclude) throws Exception
    {
        // Two independent UUIDs may share a stable lock stripe. Select physically independent work, not a lucky seed.
        var ownership = new DocumentWriterOwnership(ROOT.resolve("scratch"));
        List<DocumentWriterOwnership.Guard> guards = new ArrayList<>();
        List<PatientDocumentUploadService.Reservation> reservations = new ArrayList<>();
        List<PatientDocumentUploadService.Reservation> collisions = new ArrayList<>();
        try
        {
            for (var candidate : exclude)
            {
                guards.add(ownership.acquire(candidate));
            }
            for (int probe = 0; reservations.size() < required && probe < 32; probe++)
            {
                var attempt = reserve(browser, patient, bytes);
                try
                {
                    guards.add(ownership.acquire(primary(attempt.documentId())));
                    reservations.add(attempt);
                } catch (DocumentStorageException collision)
                {
                    assertEquals(DocumentStorageException.Code.WRITER_BUSY, collision.code());
                    collisions.add(attempt);
                }
            }
        } finally
        {
            guards.forEach(DocumentWriterOwnership.Guard::close);
        }
        // Do not leave collision probes counted in the patient's clinical deletion impact.
        for (var collision : collisions)
        {
            assertEquals(1, jdbc.update("UPDATE " + table(first, "patient_document_upload_attempts")
                + " SET reserve_until=now()-interval '1 second',recover_after=now()-interval '1 hour'"
                + " WHERE id=? AND writer_state='RESERVED'", collision.uploadId()));
            recover();
            assertEquals(0, count(collision.documentId(), "patient_documents", "id"));
        }
        assertEquals(required, reservations.size(), "Could not select enough independent fixture attempts");
        return reservations;
    }

    private int borrowWholeRuntimePool() throws SQLException
    {
        List<Connection> borrowed = new ArrayList<>();
        try
        {
            for (int index = 0; index < dataSource.getMaximumPoolSize(); index++)
            {
                borrowed.add(dataSource.getConnection());
            }
            return borrowed.size();
        } finally
        {
            for (var connection : borrowed)
            {
                connection.close();
            }
        }
    }

    private UUID uploaded(Browser browser, UUID patient, UUID consultation) throws Exception
    {
        return UUID.fromString(json(browser.upload(patient, consultation, UUID.randomUUID(), png(0), true), 201)
            .get("id").asString());
    }

    private UUID account()
    {
        UUID id = TestFixtures.createUser(jdbc, PLATFORM.schema());
        jdbc.update("UPDATE " + platformTable("users") + " SET password_hash=? WHERE id=?",
            passwords.encode(PASSWORD), id);
        return id;
    }

    private void membership(TestFixtures.CabinetFixture cabinet, UUID account, String role, String profession,
        String permission)
    {
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), cabinet.cabinetId(), account, role, profession);
        if (permission != null)
        {
            jdbc.update("INSERT INTO " + platformTable("membership_permissions")
                + " (id,membership_id,permission_code,granted_at) SELECT ?,id,?,now() FROM "
                + platformTable("cabinet_memberships") + " WHERE cabinet_id=? AND user_id=?",
                UUID.randomUUID(), permission, cabinet.cabinetId(), account);
        }
    }

    private UUID patient(TestFixtures.CabinetFixture cabinet)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(cabinet, "patients")
            + " (id,cabinet_id,patient_number,legal_given_name,legal_family_name,created_at,updated_at)"
            + " VALUES (?,?,?,'Fictional','Document',now(),now())", id, cabinet.cabinetId(), id.toString());
        return id;
    }

    private UUID consultation(UUID patient)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(first, "consultations")
            + " (id,patient_id,consultation_date,note,created_at,updated_at)"
            + " VALUES (?,?,now(),'Fictional visit',now(),now())", id, patient);
        return id;
    }

    private long count(UUID patient, String name)
    {
        return count(patient, name, "patient_id");
    }

    private long count(UUID patient, String name, String column)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(first, name) + " WHERE "
            + OwnedTestDatabase.identifier(column) + "=?", Long.class, patient);
    }

    private void assertAudit(UUID document, String action, UUID actor, String role)
    {
        var rows = jdbc.queryForList("SELECT user_id,user_role,previous_values,new_values,metadata FROM "
            + table(first, "audit_logs") + " WHERE entity_type='document' AND entity_id=? AND operation=?",
            document, action);
        assertFalse(rows.isEmpty());
        for (var row : rows)
        {
            assertEquals(actor, row.get("user_id"));
            assertEquals(role, row.get("user_role"));
            assertNull(row.get("previous_values"));
            assertNull(row.get("new_values"));
            assertNull(row.get("metadata"));
        }
    }

    private Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(account).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
    }

    private static byte[] png(int color) throws Exception
    {
        var image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, color);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    private static String base(UUID patient)
    {
        return "/api/patients/" + patient;
    }

    private static String docPath(UUID patient, UUID document)
    {
        return base(patient) + "/documents/" + document;
    }

    private static String table(TestFixtures.CabinetFixture cabinet, String name)
    {
        return OwnedTestDatabase.identifier(cabinet.schemaName()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static String platformTable(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static JsonNode impact(Browser browser, UUID patient) throws Exception
    {
        return json(browser.get(base(patient) + "/deletion-impact"), 200);
    }

    private static JsonNode json(HttpResponse<byte[]> response, int status)
    {
        assertEquals(status, response.statusCode(), () -> new String(response.body(), StandardCharsets.UTF_8));
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static void error(HttpResponse<byte[]> response, int status, String code)
    {
        var body = json(response, status);
        assertEquals(code, body.get("code").asString());
        String id = response.headers().firstValue("X-Request-ID").orElseThrow();
        assertEquals(UUID.fromString(id).toString(), id);
        assertEquals(id, body.path("requestId").asString());
        assertEquals(id, body.path("correlationId").asString());
        assertFalse(body.has("diagnostics"));
    }

    /** Real cookie-backed browser requests, including multipart parsing and CSRF filtering. */
    private static final class Browser
    {
        /** Application fixture port. */
        private final int port;
        /** Session and CSRF cookies. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Real HTTP transport. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        private HttpResponse<byte[]> get(String path) throws Exception
        {
            return send(request(path).GET());
        }

        private HttpResponse<byte[]> login(UUID account) throws Exception
        {
            String body = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send(csrf(request("/api/auth/login")).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        private HttpResponse<byte[]> upload(UUID patient, UUID consultation, UUID requestId, byte[] bytes,
            boolean withCsrf) throws Exception
        {
            var reserved = reserve(patient, consultation, requestId, bytes.length, withCsrf);
            if (reserved.statusCode() != 201)
            {
                return reserved;
            }
            UUID upload = UUID.fromString(JSON.readTree(reserved.body()).get("uploadId").asString());
            return content(patient, upload, bytes);
        }

        private HttpResponse<byte[]> reserve(UUID patient, UUID consultation, UUID requestId, int length,
            boolean withCsrf) throws Exception
        {
            var metadata = new java.util.HashMap<String, Object>();
            metadata.put("requestId", requestId);
            metadata.put("originalFilename", "fictional.png");
            metadata.put("declaredMediaType", "image/png");
            metadata.put("declaredSizeBytes", length);
            metadata.put("category", "OTHER");
            metadata.put("consultationId", consultation);
            var reservation = request(base(patient) + "/documents/uploads").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(metadata)));
            return send(withCsrf ? csrf(reservation) : reservation);
        }

        private HttpResponse<byte[]> content(UUID patient, UUID upload, byte[] bytes) throws Exception
        {
            return send(csrf(request(base(patient) + "/documents/uploads/" + upload + "/content"))
                .header("Content-Type", "application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)));
        }

        private HttpResponse<byte[]> patch(String path, Map<String, ?> body) throws Exception
        {
            return send(csrf(request(path)).header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
        }

        private HttpResponse<byte[]> post(String path) throws Exception
        {
            return send(csrf(request(path)).POST(HttpRequest.BodyPublishers.noBody()));
        }

        private HttpResponse<byte[]> delete(String path, String token) throws Exception
        {
            var request = csrf(request(path)).DELETE();
            if (token != null)
            {
                request.header("X-Deletion-Confirmation", token);
            }
            return send(request);
        }

        private HttpRequest.Builder csrf(HttpRequest.Builder request)
        {
            String token = cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> "XSRF-TOKEN".equals(cookie.getName())).map(HttpCookie::getValue).findFirst()
                .orElseThrow();
            return request.header("X-XSRF-TOKEN", token);
        }

        private HttpResponse<byte[]> send(HttpRequest.Builder request) throws Exception
        {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30));
        }
    }

    /** A real LOCAL adapter with controlled physical failure/admitted-writer timing, never mocked persistence. */
    @TestConfiguration(proxyBeanMethods = false)
    static class StorageConfiguration
    {
        @Bean
        @Primary
        ClinicalDocumentStorageFixture controlledStorage()
        {
            return new ClinicalDocumentStorageFixture(ROOT);
        }
    }
}
