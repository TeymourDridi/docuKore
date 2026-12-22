package com.docukore.cabinet.prescription;

import com.docukore.support.HttpErrorContract;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.support.TestSchemaAllocator;
import com.zaxxer.hikari.HikariDataSource;
import com.docukore.cabinet.access.AuthorizedCabinetAccess;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.time.Instant;
import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real session, CSRF, tenant and restricted-runtime coverage for reusable designs. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PrescriptionDesignHttpIntegrationTest extends SharedSpringBootTest
{
    /** Class-owned platform. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("prescription_platform");
    /** HTTP response decoder. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Design endpoint shared by all cases. */
    private static final String PATH = "/api/prescriptions/design";
    /** Fictional fixture password, unrelated to installation credentials. */
    private static final String PASSWORD = "Fictional-prescription-test-passphrase!";
    /** Authored text, with line breaks and mixed scripts preserved. */
    private static final String ELEMENT = """
        {"id":"ar-0","text":"عيادة خيالية +216\\nÉtage 🩺","language":"ar","x":76,"y":8,"width":64,
         "style":{"font":"sans","size":8,"align":"right","spacing":1}}
        """;
    /** Complete layout with a geometry boundary, nested style and decimal values. */
    private static final String LAYOUT = layout(ELEMENT);
    /** Runtime pool, closed before reaping owned schemas. */
    private final HikariDataSource dataSource;
    /** Tenant fixture scope. */
    private final OwnedTestDatabase.Scope resources;
    /** Platform/migrator fixture connection. */
    private final JdbcTemplate jdbc;
    /** Encoder for session login fixtures. */
    private final PasswordEncoder passwords;
    /** Actual server port. */
    private final int port;
    /** Tenant gateway for a fresh repository instance after HTTP allocation. */
    private final AuthorizedCabinetAccess cabinetAccess;
    /** Same transaction factory as runtime persistence. */
    private final EntityManagerFactory entityManagers;
    /** Explicit test transaction boundary. */
    private final TransactionTemplate transactions;
    /** First reusable cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independent reusable cabinet. */
    private TestFixtures.CabinetFixture second;
    /** Fixture password hash. */
    private String hash;

    PrescriptionDesignHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
        PasswordEncoder passwords, AuthorizedCabinetAccess cabinetAccess, EntityManagerFactory entityManagers,
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.cabinetAccess = cabinetAccess;
        this.entityManagers = entityManagers;
        this.transactions = new TransactionTemplate(transactionManager);
        this.port = port;
        this.dataSource = dataSource;
        this.passwords = passwords;
        this.jdbc = PLATFORM.jdbc();
        this.resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @BeforeAll
    void fixtures()
    {
        hash = passwords.encode(PASSWORD);
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), account(null), resources);
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), account(null), resources);
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @Test
    void unsavedDesignIncludesOnlyTheActorsExactDisplayNameAndNullLayout() throws Exception
    {
        UUID owner = owner(first, "  Dr Éloïse  ");
        var opened = login(owner).get(PATH);
        JsonNode context = response(opened, 200);
        String token = opened.headers().firstValue("X-Prescription-Context").orElseThrow();
        assertFalse(token.isBlank());
        assertEquals(JSON.readTree("{\"savedDesign\":null,\"doctorFullName\":\"  Dr Éloïse  \"}"), context);
        JsonNode noDisplayName = response(login(owner(first, "   ")).get(PATH), 200);
        assertEquals(JSON.readTree("{\"savedDesign\":null,\"doctorFullName\":null}"), noDisplayName);
    }

    @Test
    void activeOwnerOfTenantWithoutPrescriptionSchemaReceivesASafePersistenceError() throws Exception
    {
        UUID doctor = account("Fictional Doctor");
        var cabinet = TestSchemaAllocator.allocateSchema(jdbc, PLATFORM.schema(), resources, doctor, "8")
            .toCabinetFixture(doctor);
        addMembership(cabinet, doctor, "OWNER", "DOCTOR");
        var opened = login(doctor).get(PATH);
        assertEquals(JSON.readTree("{\"code\":\"UNAVAILABLE\",\"message\":\"Please try again later.\"}"),
            response(opened, 500));
        assertTrue(opened.headers().firstValue("X-Prescription-Context").isEmpty());
    }

    @Test
    void savesReopensAndReplacesAnOrderedUnicodeLayoutOnlyForTheCurrentOwner() throws Exception
    {
        UUID owner = owner(first, null);
        UUID colleague = owner(first, "Dr Fictional Colleague");
        String layout = layout(ELEMENT + "," + ELEMENT.replace("ar-0", "fr-0").replace("\"ar\"", "\"fr\""));
        JsonNode saved = response(login(owner).put(PATH, layout, true), 200);
        assertEquals(JSON.readTree(layout), saved.get("savedDesign"));
        assertTrue(saved.get("doctorFullName").isNull());
        assertEquals(saved, response(login(owner).get(PATH), 200));
        assertTrue(response(login(colleague).get(PATH), 200).get("savedDesign").isNull());
        String replacement = layout(ELEMENT.replace("ar-0", UUID.randomUUID().toString())
            .replace("عيادة", "مكتب"));
        assertEquals(JSON.readTree(replacement), response(login(colleague).put(PATH, replacement, true), 200)
            .get("savedDesign"));
        assertEquals(JSON.readTree(replacement), response(login(owner).put(PATH, replacement, true), 200)
            .get("savedDesign"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM "
            + OwnedTestDatabase.identifier(first.schemaName()) + ".prescription_designs WHERE doctor_account_id = ?",
            Integer.class, owner));
        assertEquals(JSON.readTree(replacement), response(login(owner).get(PATH), 200).get("savedDesign"));
    }

    @Test
    void neverOpensAnAmbiguousOrClientSelectedCabinetAndKeepsDesignsIsolatedWhenMembershipsChange() throws Exception
    {
        UUID doctor = owner(first, null);
        Browser browser = login(doctor);
        var firstDesign = browser.put(PATH, LAYOUT, true);
        assertEquals(JSON.readTree(LAYOUT), response(firstDesign, 200).get("savedDesign"));
        String firstContext = browser.get(PATH).headers().firstValue("X-Prescription-Context").orElseThrow();
        addMembership(second, doctor, "OWNER", "DOCTOR");
        String spoofed = PATH + "?cabinetId=" + first.cabinetId() + "&schema=" + first.schemaName();
        error(browser.get(spoofed), 409, "CABINET_SELECTION_REQUIRED");
        error(browser.put(spoofed, LAYOUT, true), 409, "CABINET_SELECTION_REQUIRED");

        setMembershipStatus(first, doctor, "INACTIVE");
        assertTrue(response(browser.get(spoofed), 200).get("savedDesign").isNull());
        error(browser.put(PATH, LAYOUT, true, firstContext), 409, "PRESCRIPTION_CONTEXT_CHANGED");
        assertTrue(response(browser.get(PATH), 200).get("savedDesign").isNull());
        String secondLayout = LAYOUT.replace("Étage", "Rue");
        response(browser.put(spoofed, secondLayout, true), 200);
        assertEquals(JSON.readTree(secondLayout), response(browser.get(PATH), 200).get("savedDesign"));

        setMembershipStatus(second, doctor, "INACTIVE");
        setMembershipStatus(first, doctor, "ACTIVE");
        assertEquals(JSON.readTree(LAYOUT), response(browser.get(PATH), 200).get("savedDesign"));
    }

    @Test
    void deniesAnonymousNonOwnersRevokedOwnersAndWritesWithoutCsrf() throws Exception
    {
        Browser anonymous = new Browser(port);
        error(anonymous.get(PATH), 401, "AUTHENTICATION_FAILED");
        assertEquals(204, anonymous.get("/api/auth/csrf").statusCode());
        error(anonymous.put(PATH, LAYOUT, true), 401, "AUTHENTICATION_FAILED");

        UUID member = account(null);
        addMembership(first, member, "MEMBER", "DOCTOR");
        jdbc.update("INSERT INTO " + table("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) SELECT ?, id, 'READ_WRITE', now() FROM "
            + table("cabinet_memberships") + " WHERE cabinet_id = ? AND user_id = ?",
            UUID.randomUUID(), first.cabinetId(), member);
        Browser writer = login(member);
        error(writer.get(PATH), 403, "ACCESS_DENIED");
        error(writer.put(PATH, LAYOUT, true), 403, "ACCESS_DENIED");

        UUID owner = owner(first, null);
        Browser browser = login(owner);
        error(browser.put(PATH, LAYOUT, false), 403, "ACCESS_DENIED");
        assertTrue(response(browser.get(PATH), 200).get("savedDesign").isNull());
        setMembershipStatus(first, owner, "INACTIVE");
        error(browser.get(PATH), 403, "ACCESS_DENIED");
        error(browser.put(PATH, LAYOUT, true), 403, "ACCESS_DENIED");
    }

    @Test
    void rejectsInvalidShapeTextGeometryStylesAndElementIdsWithoutOverwriting() throws Exception
    {
        Browser browser = login(owner(first, null));
        response(browser.put(PATH, LAYOUT, true), 200);
        String emoji = "🩺";
        String maxText = LAYOUT.replace("عيادة خيالية +216\\nÉtage 🩺", emoji.repeat(500));
        response(browser.put(PATH, maxText, true), 200);
        String excessiveElements = IntStream.range(0, 25)
            .mapToObj(index -> ELEMENT.replace("ar-0", "ar-" + index)).collect(Collectors.joining(","));
        List<String> malformed = List.of("null", "[]", "{}", layout("null"), layout(ELEMENT + "," + ELEMENT),
            layout(excessiveElements), maxText.replace(emoji.repeat(500), emoji.repeat(500) + "a"),
            LAYOUT.replace("ar-0", " "), LAYOUT.replace("ar-0", "a".repeat(65)),
            LAYOUT.replace("Étage", "\\u0000"), LAYOUT.replace("Étage", "\\uD800"),
            LAYOUT.replace("\"ar\"", "\"en\""), LAYOUT.replace("\"x\":76", "\"x\":7.99"),
            LAYOUT.replace("\"y\":8", "\"y\":7.99"), LAYOUT.replace("\"width\":64", "\"width\":0.99"),
            LAYOUT.replace("\"width\":64", "\"width\":64.000000000000001"),
            LAYOUT.replace("\"y\":8", "\"y\":202"), LAYOUT.replace("\"x\":76", "\"x\":\"76\""),
            LAYOUT.replace("\"x\":76", "\"x\":1e900"), LAYOUT.replace("\"y\":46", "\"y\":7.99"),
            LAYOUT.replace("\"y\":46", "\"y\":202.01"), LAYOUT.replace("\"size\":8", "\"size\":7.99"),
            LAYOUT.replace("\"size\":22", "\"size\":22.01"), LAYOUT.replace("\"spacing\":1}", "\"spacing\":0.99}"),
            LAYOUT.replace("\"spacing\":2", "\"spacing\":2.01"), LAYOUT.replace("\"right\"", "\"start\""),
            LAYOUT.replace("\"sans\"", "\"url(private-font)\""),
            LAYOUT.replace("\"text\":", "\"html\":\"rejected-canary\",\"text\":"),
            LAYOUT.replace("\"font\":", "\"css\":\"rejected-canary\",\"font\":"),
            LAYOUT.replace("\"dateSlot\":", "\"cabinetId\":\"rejected-canary\",\"dateSlot\":"),
            LAYOUT.replace("\"width\":64", "\"width\":64,\"width\":64"));
        for (String body : malformed)
        {
            error(browser.put(PATH, body, true), 400, "INVALID_INPUT");
        }
        assertEquals(JSON.readTree(maxText), response(browser.get(PATH), 200).get("savedDesign"));
    }

    @Test
    void serialBatchesAreConcurrentStableOwnerScopedAndTemporary() throws Exception
    {
        UUID doctor = owner(first, null);
        Browser browser = login(doctor);
        String job = serialPath(Instant.now());
        JsonNode batch = response(browser.post(job, "{\"count\":3}", true), 200);
        assertEquals(3, batch.get("serials").size());
        assertTrue(batch.get("serials").get(0).asString().matches("[1-9][0-9]*-[0-9]{4}-[0-9]"));
        assertEquals(batch, response(browser.post(job, "{\"count\":3}", true), 200));
        UUID jobId = UUID.fromString(job.split("/")[4]);
        var previousSecurity = SecurityContextHolder.getContext();
        var security = SecurityContextHolder.createEmptyContext();
        var principal = User.withUsername(doctor.toString()).password("synthetic-unused")
            .authorities("ACCOUNT").build();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
            principal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(security);
        try
        {
            var reopened = cabinetAccess.execute(first.cabinetId(), () -> transactions.execute(status ->
                new PrescriptionSerialRepository(entityManagers).allocate(doctor, jobId, 3,
                    Instant.ofEpochMilli(jobId.getMostSignificantBits() >>> 16).plusSeconds(86400))));
            assertEquals(batch.get("serials").toString(), JSON.valueToTree(reopened).toString());
        } finally
        {
            SecurityContextHolder.setContext(previousSecurity);
        }
        error(browser.post(job, "{\"count\":2}", true), 409, "PRESCRIPTION_JOB_COUNT_CHANGED");
        assertFalse(batch.equals(response(login(owner(first, null)).post(job, "{\"count\":3}", true), 200)));
        response(login(owner(second, null)).post(job, "{\"count\":3}", true), 200);
        // Each cabinet has its own numeric sequence; identical values across tenants are intentional.
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM "
            + OwnedTestDatabase.identifier(second.schemaName()) + ".prescription_print_jobs WHERE job_id = ?",
            Integer.class, jobId));

        try (var executor = Executors.newFixedThreadPool(6))
        {
            String concurrentJob = serialPath(Instant.now());
            List<Callable<JsonNode>> retries = IntStream.range(0, 6).mapToObj(index -> (Callable<JsonNode>) () ->
                response(browser.post(concurrentJob, "{\"count\":50}", true), 200)).toList();
            var results = executor.invokeAll(retries);
            JsonNode allocated = results.getFirst().get();
            for (var result : results)
            {
                assertEquals(allocated, result.get());
            }
            List<Callable<JsonNode>> jobs = IntStream.range(0, 6).mapToObj(index -> (Callable<JsonNode>) () ->
                response(browser.post(serialPath(Instant.now()), "{\"count\":50}", true), 200)).toList();
            var unique = new HashSet<String>();
            for (var result : executor.invokeAll(jobs))
            {
                JsonNode serials = result.get().get("serials");
                long previous = -1;
                for (JsonNode serial : serials)
                {
                    String value = serial.asString();
                    assertTrue(unique.add(value));
                    long number = Long.parseLong(value.replace("-", ""));
                    if (previous != -1)
                    {
                        assertEquals(previous + 1, number);
                    }
                    previous = number;
                }
            }
            assertEquals(300, unique.size());
        }
        String jobsTable = OwnedTestDatabase.identifier(first.schemaName()) + ".prescription_print_jobs";
        jdbc.update("UPDATE " + jobsTable + " SET expires_at = now() - interval '1 second'"
            + " WHERE doctor_account_id = ? AND job_id = ?", doctor, UUID.fromString(job.split("/")[4]));
        error(browser.post(job, "{\"count\":3}", true), 410, "PRESCRIPTION_JOB_EXPIRED");
        response(browser.post(serialPath(Instant.now()), "{\"count\":1}", true), 200);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + jobsTable
            + " WHERE job_id = ? AND doctor_account_id = ?", Integer.class, jobId, doctor));
        error(browser.post(serialPath(Instant.now().minusSeconds(86401)), "{\"count\":1}", true),
            410, "PRESCRIPTION_JOB_EXPIRED");
    }

    @Test
    void serialsRequireOwnerCsrfValidCountAndSavedSerialElement() throws Exception
    {
        Browser browser = login(owner(first, null));
        String job = serialPath(Instant.now());
        error(browser.post(job, "{\"count\":1}", false), 403, "ACCESS_DENIED");
        for (String invalid : List.of("{}", "{\"count\":0}", "{\"count\":51}", "{\"count\":1.5}",
            "{\"count\":\"1\"}", "{\"count\":1,\"extra\":true}"))
        {
            error(browser.post(job, invalid, true), 400, "INVALID_INPUT");
        }
        error(browser.post(serialPath(Instant.now().plusSeconds(120)), "{\"count\":1}", true), 400, "INVALID_INPUT");
        error(browser.post("/api/prescriptions/print-jobs/" + UUID.randomUUID() + "/serials",
            "{\"count\":1}", true), 400, "INVALID_INPUT");
        response(browser.put(PATH, LAYOUT, true), 200);
        String sequence = OwnedTestDatabase.identifier(first.schemaName()) + ".prescription_serial_seq";
        Long before = jdbc.queryForObject("SELECT last_value FROM " + sequence, Long.class);
        error(browser.post(job, "{\"count\":1}", true), 409, "PRESCRIPTION_SERIAL_MISSING");
        assertEquals(before, jdbc.queryForObject("SELECT last_value FROM " + sequence, Long.class));
        String serialLayout = LAYOUT.replace("\"id\":\"ar-0\"", "\"type\":\"serial\",\"id\":\"ar-0\"");
        response(browser.put(PATH, serialLayout, true), 200);
        response(browser.post(job, "{\"count\":1}", true), 200);
        UUID member = account(null);
        addMembership(first, member, "MEMBER", "DOCTOR");
        error(login(member).post(job, "{\"count\":1}", true), 403, "ACCESS_DENIED");
        Browser anonymous = new Browser(port);
        anonymous.get("/api/auth/csrf");
        error(anonymous.post(job, "{\"count\":1}", true), 401, "AUTHENTICATION_FAILED");
    }

    private static String serialPath(Instant instant)
    {
        long timestamp = instant.toEpochMilli();
        UUID random = UUID.randomUUID();
        UUID job = new UUID((timestamp << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL),
            random.getLeastSignificantBits());
        return "/api/prescriptions/print-jobs/" + job + "/serials";
    }

    private UUID account(String fullName)
    {
        UUID id = TestFixtures.createUser(jdbc, PLATFORM.schema());
        jdbc.update("UPDATE " + table("users") + " SET password_hash = ?, full_name = ? WHERE id = ?",
            hash, fullName, id);
        return id;
    }

    private UUID owner(TestFixtures.CabinetFixture cabinet, String fullName)
    {
        UUID id = account(fullName);
        addMembership(cabinet, id, "OWNER", "DOCTOR");
        return id;
    }

    private void addMembership(TestFixtures.CabinetFixture cabinet, UUID id, String role, String staff)
    {
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), cabinet.cabinetId(), id, role, staff);
    }

    private void setMembershipStatus(TestFixtures.CabinetFixture cabinet, UUID id, String status)
    {
        jdbc.update("UPDATE " + table("cabinet_memberships") + " SET status = ? WHERE cabinet_id = ? AND user_id = ?",
            status, cabinet.cabinetId(), id);
    }

    private Browser login(UUID id) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(id).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
    }

    private static String layout(String elements)
    {
        return """
            {"elements":[%s],"dateSlot":{"y":46,"style":{"font":"serif","size":22,"align":"center","spacing":2}},
             "bodyStyle":{"font":"sans","size":12.5,"align":"left","spacing":1.25}}
            """.formatted(elements);
    }

    private static String table(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static JsonNode response(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        var body = JSON.readTree(response.body());
        return status >= 400 ? HttpErrorContract.businessFields(response, body) : body;
    }

    private static void error(HttpResponse<String> response, int status, String code)
    {
        assertEquals(code, response(response, status).get("code").asString());
        assertFalse(response.body().contains("rejected-canary"));
    }

    /** Cookie-backed test browser for the session and CSRF filters. */
    private static final class Browser
    {
        /** Actual local server port. */
        private final int port;
        /** HTTP cookies held by this browser only. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Client for this session. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        HttpResponse<String> get(String path) throws Exception
        {
            return send(request(path).GET());
        }

        HttpResponse<String> put(String path, String body, boolean withCsrf) throws Exception
        {
            String context = get(PATH).headers().firstValue("X-Prescription-Context").orElse(null);
            return put(path, body, withCsrf, context);
        }

        HttpResponse<String> put(String path, String body, boolean withCsrf, String context) throws Exception
        {
            var request = request(path).header("Content-Type", "application/json");
            if (withCsrf)
            {
                request.header("X-XSRF-TOKEN", csrf());
            }
            if (context != null)
            {
                request.header("X-Prescription-Context", context);
            }
            return send(request.PUT(HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> post(String path, String body, boolean withCsrf) throws Exception
        {
            var request = request(path).header("Content-Type", "application/json");
            if (withCsrf)
            {
                request.header("X-XSRF-TOKEN", csrf());
            }
            return send(request.POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> login(UUID id) throws Exception
        {
            String form = "username=" + id + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(form)));
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception
        {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        private String csrf()
        {
            return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElseThrow();
        }
    }
}
