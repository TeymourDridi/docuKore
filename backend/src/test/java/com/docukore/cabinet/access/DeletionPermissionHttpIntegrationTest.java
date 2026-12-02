package com.docukore.cabinet.access;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Deletion delegation through real sessions, the tenant transaction and the restricted runtime role. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DeletionPermissionHttpIntegrationTest extends SharedSpringBootTest
{
    /** Isolated, fully migrated platform fixture. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("deletion_perms");
    /** Response decoder. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional credential shared by test accounts. */
    private static final String PASSWORD = "Fictional-deletion-permission-test!";
    /** Owner management resource. */
    private static final String PERMISSIONS = "/api/cabinet/deletion-permissions";
    /** Current user's capability resource. */
    private static final String CAPABILITIES = "/api/cabinet/deletion-capabilities";
    /** Request granting just the deletion permission. */
    private static final String GRANT = "{\"granted\":true}";
    /** Request revoking just the deletion permission. */
    private static final String REVOKE = "{\"granted\":false}";
    /** Test application port. */
    private final int port;
    /** Closes before removing the owned database resources. */
    private final HikariDataSource dataSource;
    /** Fixture writes as migration owner; HTTP uses the restricted runtime role. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Exact ownership receipts for the test cabinets. */
    private final OwnedTestDatabase.Scope resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    /** Test account password hash. */
    private final String hash;
    /** First cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independently migrated second cabinet. */
    private TestFixtures.CabinetFixture second;
    /** Second active OWNER, deliberately not cabinets.owner_id. */
    private UUID coOwner;

    DeletionPermissionHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
                                          PasswordEncoder passwords)
    {
        this.port = port;
        this.dataSource = dataSource;
        this.hash = passwords.encode(PASSWORD);
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @BeforeAll
    void fixtures()
    {
        first = cabinet("Fictional Primary Owner");
        second = cabinet("Fictional Other Owner");
        coOwner = account("Fictional Co-owner");
        membership(first, coOwner, "OWNER", "DOCTOR", "ACTIVE");
    }

    @AfterAll
    void removeOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @Test
    void coOwnerDelegatesToAnExplicitWriterAndRevokesEvenAfterWriteAccessIsLost() throws Exception
    {
        UUID account = account("Fictional Eligible Secretary");
        UUID member = membership(first, account, "MEMBER", "SECRETARY", "ACTIVE");
        grant(member, "READ_WRITE");
        Browser owner = login(coOwner);
        Browser writer = login(account);
        assertCapabilities(owner, true, true);
        assertCapabilities(writer, false, false);
        assertEntry(owner, member, "Fictional Eligible Secretary", true, false);

        assertEquals(204, owner.put(member, GRANT, true).statusCode());
        assertEquals(204, owner.put(member, GRANT, true).statusCode());
        assertCapabilities(writer, true, false);
        assertEntry(owner, member, "Fictional Eligible Secretary", true, true);
        assertEquals(1L, grantCount(member, false));
        assertEquals(coOwner, jdbc.queryForObject("SELECT granted_by FROM " + platform("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = 'DELETE_RECORDS'", UUID.class, member));
        assertAudit(member);

        jdbc.update("UPDATE " + platform("membership_permissions")
            + " SET revoked_at = now() WHERE membership_id = ? AND permission_code = 'READ_WRITE'", member);
        assertCapabilities(writer, false, false);
        assertEntry(owner, member, "Fictional Eligible Secretary", false, true);
        assertEquals(204, owner.put(member, REVOKE, true).statusCode());
        assertEquals(204, owner.put(member, REVOKE, true).statusCode());
        assertEquals(0L, grantCount(member, false));
        assertEquals(1L, grantCount(member, true));
        assertEquals(2L, auditCount(member));

        grant(member, "READ_WRITE");
        assertCapabilities(writer, false, false);
        assertEquals(204, owner.put(member, GRANT, true).statusCode());
        assertCapabilities(writer, true, false);
        assertEquals(2L, grantCount(member, true));
        assertEquals(1L, grantCount(member, false));
        assertEquals(3L, auditCount(member));
    }

    @Test
    void managementRequiresAnOwnerCsrfAndAnEligibleTargetInTheSoleCabinet() throws Exception
    {
        UUID doctor = account("Fictional Member Doctor");
        UUID member = membership(first, doctor, "MEMBER", "DOCTOR", "ACTIVE");
        grant(member, "READ");
        UUID inactive = membership(first, account("Fictional Inactive"), "MEMBER", "SECRETARY", "INACTIVE");
        UUID foreign = membership(second, account("Fictional Foreign"), "MEMBER", "SECRETARY", "ACTIVE");
        UUID ownerMembership = jdbc.queryForObject("SELECT id FROM " + platform("cabinet_memberships")
            + " WHERE cabinet_id = ? AND user_id = ?", UUID.class, first.cabinetId(), coOwner);
        grant(inactive, "READ_WRITE");
        grant(foreign, "READ_WRITE");
        Browser owner = login(coOwner);
        Browser reader = login(doctor);
        assertEquals(401, new Browser(port).get(CAPABILITIES).statusCode());
        assertCapabilities(reader, false, false);
        assertError(reader.get(PERMISSIONS), 403, "ACCESS_DENIED");
        assertError(reader.put(member, GRANT, true), 403, "ACCESS_DENIED");
        assertError(owner.put(member, GRANT, false), 403, "ACCESS_DENIED");
        for (UUID target : List.of(inactive, foreign, ownerMembership, UUID.randomUUID()))
        {
            assertError(owner.put(target, GRANT, true), 404, "MEMBERSHIP_NOT_FOUND");
        }
        assertEntry(owner, member, "Fictional Member Doctor", false, false);
        assertError(owner.put(member, GRANT, true), 409, "DELETION_PERMISSION_NOT_GRANTABLE");
        assertError(owner.put(member, "{\"granted\":\"true\"}", true), 400, "INVALID_INPUT");
        assertEquals(0L, grantCount(member, true));
        assertEquals(0L, grantCount(inactive, true));
        assertEquals(0L, grantCount(foreign, true));
        assertEquals(0L, auditCount(member));

        membership(second, doctor, "MEMBER", "DOCTOR", "ACTIVE");
        assertError(reader.get(CAPABILITIES), 409, "CABINET_SELECTION_REQUIRED");
    }

    @Test
    void denialOfTenantAuditRollsBackThePlatformGrant() throws Exception
    {
        UUID member = membership(first, account("Fictional Audit Rollback"), "MEMBER", "SECRETARY", "ACTIVE");
        grant(member, "READ_WRITE");
        String events = tenant(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + events + " ADD CONSTRAINT reject_membership_update_test"
            + " CHECK (entity_type <> 'membership' OR operation <> 'UPDATE') NOT VALID");
        try
        {
            assertError(login(coOwner).put(member, GRANT, true), 500, "UNAVAILABLE");
            assertEquals(0L, grantCount(member, true));
            assertEquals(0L, auditCount(member));
        } finally
        {
            jdbc.execute("ALTER TABLE " + events + " DROP CONSTRAINT reject_membership_update_test");
        }
    }

    @Test
    void missingTenantExecutionPrivilegeSuppressesBothCapabilities() throws Exception
    {
        String fingerprint = tenant(second, "patient_deletion_impact") + "(uuid, uuid)";
        Browser owner = login(second.ownerId());
        assertCapabilities(owner, true, true);
        jdbc.execute("REVOKE EXECUTE ON FUNCTION " + fingerprint + " FROM docukore_app");
        try
        {
            assertCapabilities(owner, false, false);
            assertError(owner.get(PERMISSIONS), 503, "DELETION_UNAVAILABLE");
            assertCapabilities(login(coOwner), true, true);
        } finally
        {
            jdbc.execute("GRANT EXECUTE ON FUNCTION " + fingerprint + " TO docukore_app");
        }
    }

    private void assertAudit(UUID member)
    {
        Map<String, Object> event = jdbc.queryForMap("SELECT cabinet_id, user_id, user_role, previous_values,"
            + " new_values, changed_fields, metadata FROM " + tenant(first, "audit_logs")
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'", member);
        assertEquals(first.cabinetId(), event.get("cabinet_id"));
        assertEquals(coOwner, event.get("user_id"));
        assertEquals("OWNER", event.get("user_role"));
        for (String field : List.of("previous_values", "new_values", "changed_fields", "metadata"))
        {
            assertNull(event.get(field));
        }
    }

    private long auditCount(UUID member)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + tenant(first, "audit_logs")
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'", Long.class, member);
    }

    private long grantCount(UUID member, boolean history)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + platform("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = 'DELETE_RECORDS'"
            + (history ? "" : " AND revoked_at IS NULL"), Long.class, member);
    }

    private void grant(UUID member, String code)
    {
        jdbc.update("INSERT INTO " + platform("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) VALUES (?, ?, ?, now())",
            UUID.randomUUID(), member, code);
    }

    private TestFixtures.CabinetFixture cabinet(String name)
    {
        UUID owner = account(name);
        var result = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        membership(result, owner, "OWNER", "DOCTOR", "ACTIVE");
        return result;
    }

    private UUID account(String displayName)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + platform("users") + " (id, username, username_normalized, password_hash,"
            + " full_name, deployment_mode, account_status, activated_at, created_at)"
            + " VALUES (?, ?, ?, ?, ?, 'local', 'ACTIVE', now(), now())",
            id, id.toString(), id.toString(), hash, displayName);
        return id;
    }

    private UUID membership(TestFixtures.CabinetFixture cabinet, UUID account, String role, String staff, String status)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + platform("cabinet_memberships")
            + " (id, cabinet_id, user_id, membership_role, staff_type, status) VALUES (?, ?, ?, ?, ?, ?)",
            id, cabinet.cabinetId(), account, role, staff, status);
        return id;
    }

    private static String platform(String table)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(table);
    }

    private static String tenant(TestFixtures.CabinetFixture cabinet, String relation)
    {
        return OwnedTestDatabase.identifier(cabinet.schemaName()) + "." + OwnedTestDatabase.identifier(relation);
    }

    private Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(account).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
    }

    private static void assertCapabilities(Browser browser, boolean delete, boolean manage) throws Exception
    {
        JsonNode capabilities = response(browser.get(CAPABILITIES), 200);
        assertEquals(JSON.valueToTree(Map.of("canDeleteRecords", delete, "canManageDeletionPermission", manage)),
            capabilities);
    }

    private static void assertEntry(Browser browser, UUID member, String fullName, boolean canGrant, boolean granted)
        throws Exception
    {
        JsonNode body = response(browser.get(PERMISSIONS), 200);
        assertTrue(body.isArray());
        JsonNode actual = body.valueStream().filter(row -> member.toString().equals(row.get("membershipId").asString()))
            .findFirst().orElseThrow();
        assertEquals(JSON.valueToTree(Map.of("membershipId", member.toString(), "fullName", fullName,
            "canGrant", canGrant, "granted", granted)), actual);
    }

    private static void assertError(HttpResponse<String> response, int status, String code)
    {
        assertEquals(code, response(response, status).get("code").asString());
    }

    private static JsonNode response(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    /** Cookie-backed client using the production security and CSRF filters. */
    private static final class Browser
    {
        /** Application's random test port. */
        private final int port;
        /** Owned cookie store for both the session and CSRF cookie. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Client used to send real HTTP requests. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        HttpResponse<String> get(String path) throws Exception
        {
            return send(request(path).GET());
        }

        HttpResponse<String> login(UUID account) throws Exception
        {
            String form = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(form)));
        }

        HttpResponse<String> put(UUID target, String json, boolean useCsrf) throws Exception
        {
            var request = request(PERMISSIONS + "/" + target).header("Content-Type", "application/json");
            if (useCsrf)
            {
                request.header("X-XSRF-TOKEN", csrf());
            }
            return send(request.PUT(HttpRequest.BodyPublishers.ofString(json)));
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
                .filter(cookie -> "XSRF-TOKEN".equals(cookie.getName())).findFirst().orElseThrow().getValue();
        }
    }
}
