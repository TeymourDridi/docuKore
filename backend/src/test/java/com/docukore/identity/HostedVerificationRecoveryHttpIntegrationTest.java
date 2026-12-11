package com.docukore.identity;

import com.docukore.support.HttpErrorContract;
import com.docukore.identity.registration.VerificationMailTransport;
import com.docukore.identity.registration.VerificationMailTransport.VerificationMail;
import com.docukore.platform.provisioning.CabinetProvisioningException;
import com.docukore.platform.provisioning.CabinetProvisioningService;
import com.docukore.platform.provisioning.ProvisioningResult;
import com.docukore.platform.provisioning.ProvisioningStatus;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.TestConstructor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static com.docukore.identity.registration.VerificationMailTransport.DeliveryResult.DELIVERED;
import static com.docukore.identity.registration.VerificationMailTransport.DeliveryResult.DELIVERY_REJECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Hosted recovery through real HTTP, account persistence, and verification tokens without external mail. */
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestPropertySource(properties = "docukore.diagnostics.directory=target/wp2-hosted-recovery")
@MockitoBean(types = {VerificationMailTransport.class, CabinetProvisioningService.class}, enforceOverride = true)
class HostedVerificationRecoveryHttpIntegrationTest extends SharedSpringBootTest
{
    /** Isolated platform registered before application properties are bound. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("recovery_platform");
    /** Codec for synthetic requests and HTTP response assertions. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional hosted login name and mail recipient. */
    private static final String EMAIL = "verification-recovery@example.test";
    /** Fictional account passphrase, never an installation credential. */
    private static final String PASSWORD = "Fictional-recovery-test-passphrase!";
    /** Random port assigned to the test server. */
    private final int port;
    /** Runtime pool retired before the test platform is dropped. */
    private final HikariDataSource dataSource;
    /** JDBC access to the isolated PostgreSQL test platform. */
    private final JdbcTemplate jdbc;
    /** Validated platform identifier for fixture SQL. */
    private final String schema;
    /** Replaces the provider before its factory can create a real network client. */
    private final VerificationMailTransport mail;
    /** Simulates a provisioning outage and subsequent recovery without allocating tenant schemas. */
    private final CabinetProvisioningService provisioner;

    HostedVerificationRecoveryHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
        VerificationMailTransport mail, CabinetProvisioningService provisioner)
    {
        this.port = port;
        this.dataSource = dataSource;
        this.jdbc = PLATFORM.jdbc();
        this.schema = OwnedTestDatabase.identifier(PLATFORM.schema());
        this.mail = mail;
        this.provisioner = provisioner;
    }

    @DynamicPropertySource
    static void hosted(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
        registry.add("docukore.deployment.mode", () -> "HOSTED");
        registry.add("docukore.mail.provider", () -> "RESEND");
        registry.add("docukore.signup.app-base-uri", () -> "https://app.example.test");
        registry.add("docukore.signup.resend-cooldown", () -> "PT1H");
    }

    @AfterAll
    void closePlatform()
    {
        dataSource.close();
        PLATFORM.close();
    }

    @Test
    void hostedPendingAccountCanRecoverThroughVerificationBeforeLoggingIn() throws Exception
    {
        var attempts = new CopyOnWriteArrayList<VerificationMail>();
        when(mail.send(any())).thenAnswer(call ->
        {
            attempts.add(call.getArgument(0));
            return attempts.size() == 2 ? DELIVERY_REJECTED : DELIVERED;
        });

        try (var browser = new Browser(port))
        {
            assertEquals(204, browser.get("/csrf").statusCode());
            var signup = response(browser.post("/signup", Map.of(
                "email", EMAIL, "password", PASSWORD, "fullName", "Fictional Doctor",
                "cabinetName", "Fictional Practice", "idempotencyKey", UUID.randomUUID())), 202);
            assertEquals("PENDING_EMAIL_VERIFICATION", signup.path("status").asString());
            UUID registrationId = UUID.fromString(signup.path("registrationId").asString());
            UUID accountId = jdbc.queryForObject("SELECT account_id FROM " + schema
                + ".initial_cabinet_registrations WHERE id = ?", UUID.class, registrationId);
            assertNotNull(accountId);
            assertEquals(1, attempts.size());
            VerificationMail original = attempts.getFirst();
            assertEquals(EMAIL, original.recipient());

            var unknownResend = browser.post("/resend-verification", Map.of("email", "unknown@example.test"));
            var unknownLogin = browser.login("unknown@example.test", PASSWORD);
            assertError(unknownLogin, 401, "AUTHENTICATION_FAILED");
            var wrongPassword = browser.login(EMAIL, "Fictional-wrong-passphrase!");
            assertEquals(response(unknownLogin, 401), response(wrongPassword, 401));
            assertNoSession(wrongPassword);

            changeAccountStatus(accountId, "LOCKED");
            var locked = browser.login(EMAIL, PASSWORD);
            assertEquals(response(unknownLogin, 401), response(locked, 401));
            assertNoSession(locked);
            changeAccountStatus(accountId, "PENDING_ACTIVATION");

            var pending = browser.login(EMAIL, PASSWORD);
            assertError(pending, 401, "EMAIL_NOT_VERIFIED");
            assertEquals("no-store", pending.headers().firstValue("Cache-Control").orElseThrow());
            assertNoSession(pending);
            assertError(browser.get("/me"), 401, "AUTHENTICATION_FAILED");
            assertFalse(hasRecordedLogin(accountId));

            var accepted = response(unknownResend, 202);
            assertEquals("ACCEPTED", accepted.path("status").asString());
            assertEquals(accepted, response(browser.post("/resend-verification", Map.of("email", EMAIL)), 202));
            assertEquals(1, attempts.size());

            elapseCooldown(original.attemptId());
            assertEquals(accepted, response(browser.post("/resend-verification", Map.of("email", EMAIL)), 202));
            assertEquals(2, attempts.size());
            assertEquals(accepted, response(browser.post("/resend-verification", Map.of("email", EMAIL)), 202));
            assertEquals(2, attempts.size());

            elapseCooldown(attempts.getLast().attemptId());
            assertEquals(accepted, response(browser.post("/resend-verification", Map.of("email", EMAIL)), 202));
            assertEquals(3, attempts.size());
            VerificationMail current = attempts.getLast();
            assertEquals(EMAIL, current.recipient());
            assertError(browser.post("/verify-email", Map.of("token", proof(original))), 400, "INVALID_VERIFICATION");

            UUID cabinetId = UUID.randomUUID();
            when(provisioner.provision(registrationId, accountId))
                .thenThrow(new CabinetProvisioningException("PROVISIONING_DISABLED"))
                .thenReturn(new ProvisioningResult(cabinetId, ProvisioningStatus.ACTIVE));
            var verification = browser.post("/verify-email", Map.of("token", proof(current)));
            assertEquals("PROVISIONING_PENDING", response(verification, 202).path("status").asString());
            assertNoSession(verification);
            assertError(browser.get("/me"), 401, "AUTHENTICATION_FAILED");

            var login = browser.login(EMAIL, PASSWORD);
            assertTrue(response(login, 200).path("authenticated").asBoolean());
            assertTrue(setsSessionCookie(login));
            var me = response(browser.get("/me"), 200);
            assertEquals(accountId.toString(), me.path("id").asString());
            assertEquals(EMAIL, me.path("email").asString());
            assertTrue(hasRecordedLogin(accountId));

            assertEquals(204, browser.get("/csrf").statusCode());
            var retry = response(browser.post("/registration/retry", Map.of("registrationId", registrationId)), 200);
            assertEquals("ACTIVE", retry.path("status").asString());
            assertEquals(cabinetId.toString(), retry.path("cabinetId").asString());
        }
    }

    private void changeAccountStatus(UUID accountId, String status)
    {
        assertEquals(1, jdbc.update("UPDATE " + schema + ".users SET account_status = ? WHERE id = ?",
            status, accountId));
    }

    private void elapseCooldown(UUID attemptId)
    {
        assertEquals(1, jdbc.update("UPDATE " + schema + ".email_verification_tokens"
            + " SET last_delivery_at = CURRENT_TIMESTAMP - INTERVAL '2 hours' WHERE id = ?", attemptId));
    }

    private boolean hasRecordedLogin(UUID accountId)
    {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT last_login_at IS NOT NULL FROM " + schema
            + ".users WHERE id = ?", Boolean.class, accountId));
    }

    private static String proof(VerificationMail mail)
    {
        String fragment = mail.verificationLink().getFragment();
        assertTrue(fragment.startsWith("token="));
        return fragment.substring("token=".length());
    }

    private static void assertNoSession(HttpResponse<String> response)
    {
        assertFalse(setsSessionCookie(response));
    }

    private static boolean setsSessionCookie(HttpResponse<String> response)
    {
        return response.headers().allValues("Set-Cookie").stream().anyMatch(value -> value.startsWith("SESSION="));
    }

    private static void assertError(HttpResponse<String> response, int status, String code)
    {
        assertEquals(code, response(response, status).path("code").asString());
    }

    private static JsonNode response(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        var body = JSON.readTree(response.body());
        if (status >= 400)
        {
            assertFalse(body.has("diagnostics") || body.has("trace") || body.has("stackTrace"));
            return HttpErrorContract.businessFields(response, body);
        }
        return body;
    }

    private static final class Browser implements AutoCloseable
    {
        /** Loopback endpoint for the real application. */
        private final URI base;
        /** Retains the CSRF and session cookies issued by the server. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Local-only HTTP client, with no external provider configured. */
        private final HttpClient client = HttpClient.newHttpClient();

        private Browser(int port)
        {
            base = URI.create("http://localhost:" + port);
        }

        private HttpResponse<String> get(String path) throws Exception
        {
            return send(request(path).GET().build());
        }

        private HttpResponse<String> post(String path, Map<String, ?> body) throws Exception
        {
            return post(path, "application/json", JSON.writeValueAsString(body));
        }

        private HttpResponse<String> login(String username, String password) throws Exception
        {
            String body = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
            return post("/login", "application/x-www-form-urlencoded", body);
        }

        private HttpResponse<String> post(String path, String contentType, String body) throws Exception
        {
            String csrf = cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElseThrow();
            return send(request(path).header("Content-Type", contentType).header("X-XSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
        }

        private HttpRequest.Builder request(String path)
        {
            var request = HttpRequest.newBuilder(base.resolve("/api/auth" + path));
            // Replay HOSTED Secure cookies explicitly because this test server uses loopback HTTP without TLS.
            String header = cookies.getCookieStore().getCookies().stream()
                .map(cookie -> cookie.getName() + "=" + cookie.getValue()).collect(Collectors.joining("; "));
            if (!header.isEmpty())
            {
                request.header("Cookie", header);
            }
            return request;
        }

        private HttpResponse<String> send(HttpRequest request) throws Exception
        {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            cookies.put(request.uri(), response.headers().map());
            return response;
        }

        @Override
        public void close()
        {
            client.close();
        }
    }
}
