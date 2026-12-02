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
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Team and Access through real HTTP sessions and the restricted runtime role. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TeamAccessHttpIntegrationTest extends SharedSpringBootTest
{
    /** Fully migrated, class-owned platform fixture. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("team_access");
    /** Response decoder. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional credential shared by the test accounts. */
    private static final String PASSWORD = "Fictional-team-access-test!";
    /** Owner roster resource. */
    private static final String MEMBERS = "/api/cabinet/team/members";
    /** Existing deletion grant resource. */
    private static final String DELETION_PERMISSIONS = "/api/cabinet/deletion-permissions";
    /** Existing per-session deletion capability resource. */
    private static final String DELETION_CAPABILITIES = "/api/cabinet/deletion-capabilities";
    /** Valid body requesting a grant. */
    private static final String GRANT = "{\"granted\":true}";
    /** Valid body requesting revocation. */
    private static final String REVOKE = "{\"granted\":false}";
    /** Application test port. */
    private final int port;
    /** Runtime pool closed before owned database resources. */
    private final HikariDataSource dataSource;
    /** Fixture writes use the migration owner; requests use the restricted runtime role. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Exact ownership receipts for the test cabinets. */
    private final OwnedTestDatabase.Scope resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    /** Password hash for the test accounts. */
    private final String hash;
    /** Test owner's cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independently migrated cabinet used to check tenant boundaries. */
    private TestFixtures.CabinetFixture second;
    /** Test owner's membership identifier, distinct from the account identifier. */
    private UUID ownerMembership;
    /** Second owner in the first cabinet, not the account named in cabinets.owner_id. */
    private UUID coOwner;
    /** Other cabinet's owner membership identifier. */
    private UUID otherOwnerMembership;

    TeamAccessHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource, PasswordEncoder passwords)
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
        UUID owner = account("Fictional Primary Owner");
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        ownerMembership = membership(first, owner, "OWNER", "DOCTOR", "ACTIVE");
        coOwner = account("Fictional Co-owner");
        membership(first, coOwner, "OWNER", "DOCTOR", "ACTIVE");
        UUID otherOwner = account("Fictional Other Owner");
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), otherOwner, resources);
        otherOwnerMembership = membership(second, otherOwner, "OWNER", "DOCTOR", "ACTIVE");
    }

    @AfterAll
    void removeOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @Test
    void ownerRosterIncludesTheOwnerWithTheFullMembershipReference() throws Exception
    {
        JsonNode body = response(login(first.ownerId()).get(MEMBERS), 200);
        JsonNode owner = row(body, ownerMembership);
        assertEquals(JSON.valueToTree(Map.ofEntries(
            Map.entry("membershipId", ownerMembership.toString()),
            Map.entry("memberReference", ownerMembership.toString()),
            Map.entry("fullName", "Fictional Primary Owner"), Map.entry("role", "OWNER"),
            Map.entry("effectiveAccess", "READ_WRITE"), Map.entry("deletionGranted", false),
            Map.entry("canDeleteRecords", true), Map.entry("canGrantReadWrite", false),
            Map.entry("canRevokeReadWrite", false), Map.entry("canGrantDeletion", false),
            Map.entry("canRevokeDeletion", false), Map.entry("readWriteManagementAvailable", true),
            Map.entry("deletionManagementAvailable", true))), owner);
    }

    @Test
    void rosterFiltersMembershipsAndKeepsSameNameAndUnnamedMembersDistinguishable() throws Exception
    {
        String sharedName = "Fictional Shared Name";
        UUID doctor = membership(first, account(sharedName), "MEMBER", "DOCTOR", "ACTIVE");
        UUID secretary = membership(first, account(sharedName), "MEMBER", "SECRETARY", "ACTIVE");
        UUID blank = membership(first, account("  "), "MEMBER", "SECRETARY", "ACTIVE");
        UUID unnamed = membership(first, account(null), "MEMBER", "SECRETARY", "ACTIVE");
        UUID inactive = membership(first, account("Fictional Inactive"), "MEMBER", "SECRETARY", "INACTIVE");
        UUID revoked = membership(first, account("Fictional Revoked"), "MEMBER", "SECRETARY", "ACTIVE");
        jdbc.update("UPDATE " + platform("cabinet_memberships") + " SET revoked_at = now() WHERE id = ?", revoked);
        UUID pending = membership(first, account("Fictional Pending"), "MEMBER", "SECRETARY", "PENDING_INVITATION");
        grant(doctor, "READ");
        grant(doctor, "DELETE_RECORDS");
        grant(secretary, "READ_WRITE");
        grant(blank, "READ_WRITE");
        jdbc.update("UPDATE " + platform("membership_permissions") + " SET revoked_at = now() WHERE membership_id = ?",
            blank);

        JsonNode roster = response(login(coOwner).get(MEMBERS + "?cabinetId=" + second.cabinetId()), 200);
        for (UUID hidden : List.of(inactive, revoked, pending, otherOwnerMembership))
        {
            assertFalse(roster.valueStream().anyMatch(entry -> hidden.toString().equals(
                entry.path("membershipId").asString())));
        }
        JsonNode reader = assertIdentity(roster, doctor, sharedName);
        assertState(reader, "READ", true, false);
        assertActions(reader, true, false, false, true);
        JsonNode writer = assertIdentity(roster, secretary, sharedName);
        assertState(writer, "READ_WRITE", false, false);
        assertActions(writer, false, true, true, false);
        JsonNode noAccess = assertIdentity(roster, blank, null);
        assertState(noAccess, "NONE", false, false);
        assertActions(noAccess, true, false, false, false);
        assertIdentity(roster, unnamed, null);
    }

    @Test
    void rosterAndWriteManagementRequireAnOwnerOfExactlyOneAvailableCabinet() throws Exception
    {
        var anonymous = new Browser(port);
        assertError(anonymous.get(MEMBERS), 401, "AUTHENTICATION_FAILED");
        assertEquals(204, anonymous.get("/api/auth/csrf").statusCode());
        assertError(anonymous.put(readWritePath(ownerMembership), GRANT, true), 401, "AUTHENTICATION_FAILED");
        Browser noMembership = login(account("Fictional Account Without Cabinet"));
        assertError(noMembership.get(MEMBERS), 403, "ACCESS_DENIED");
        assertError(noMembership.put(readWritePath(ownerMembership), GRANT, true), 403, "ACCESS_DENIED");
        UUID revokedAccount = account("Fictional Revoked Owner");
        UUID revokedOwner = membership(first, revokedAccount, "OWNER", "DOCTOR", "ACTIVE");
        Browser revokedOwnerSession = login(revokedAccount);
        jdbc.update("UPDATE " + platform("cabinet_memberships") + " SET revoked_at = now() WHERE id = ?",
            revokedOwner);
        assertError(revokedOwnerSession.get(MEMBERS), 403, "ACCESS_DENIED");
        assertError(revokedOwnerSession.put(readWritePath(ownerMembership), GRANT, true), 403, "ACCESS_DENIED");
        for (String staff : List.of("DOCTOR", "SECRETARY"))
        {
            UUID account = account("Fictional Non-owner " + staff);
            UUID member = membership(first, account, "MEMBER", staff, "ACTIVE");
            grant(member, "READ_WRITE");
            grant(member, "DELETE_RECORDS");
            Browser browser = login(account);
            assertError(browser.get(MEMBERS), 403, "ACCESS_DENIED");
            assertError(browser.put(readWritePath(member), REVOKE, true), 403, "ACCESS_DENIED");
            assertEquals(1L, grantCount(member, "READ_WRITE", false));
            assertEquals(0L, auditCount(member));
        }
        UUID multiOwner = account("Fictional Owner of Two Cabinets");
        membership(first, multiOwner, "OWNER", "DOCTOR", "ACTIVE");
        membership(second, multiOwner, "OWNER", "DOCTOR", "ACTIVE");
        Browser ambiguous = login(multiOwner);
        assertError(ambiguous.get(MEMBERS), 409, "CABINET_SELECTION_REQUIRED");
        assertError(ambiguous.put(readWritePath(ownerMembership), GRANT, true), 409, "CABINET_SELECTION_REQUIRED");
    }

    @Test
    void writeMutationDoesNotDiscloseIneligibleTargets() throws Exception
    {
        UUID foreign = membership(second, account("Fictional Foreign Member"), "MEMBER", "SECRETARY", "ACTIVE");
        UUID inactive = membership(first, account("Fictional Inactive Target"), "MEMBER", "SECRETARY", "INACTIVE");
        UUID revoked = membership(first, account("Fictional Revoked Target"), "MEMBER", "SECRETARY", "ACTIVE");
        jdbc.update("UPDATE " + platform("cabinet_memberships") + " SET revoked_at = now() WHERE id = ?", revoked);
        Browser owner = login(coOwner);
        for (UUID hidden : List.of(foreign, inactive, revoked, ownerMembership, UUID.randomUUID()))
        {
            assertError(owner.put(readWritePath(hidden), GRANT, true), 404, "MEMBERSHIP_NOT_FOUND");
            assertError(owner.put(readWritePath(hidden), REVOKE, true), 404, "MEMBERSHIP_NOT_FOUND");
            assertEquals(0L, grantCount(hidden, "READ_WRITE", true));
            assertEquals(0L, auditCount(hidden));
        }
        JsonNode otherRoster = response(login(second.ownerId()).get(MEMBERS), 200);
        assertIdentity(otherRoster, foreign, "Fictional Foreign Member");
        assertFalse(otherRoster.valueStream().anyMatch(entry -> ownerMembership.toString().equals(
            entry.path("membershipId").asString())));
    }

    @Test
    void writeMutationRequiresCsrfAndExactlyOneBooleanField() throws Exception
    {
        UUID member = membership(first, account("Fictional Malformed Target"), "MEMBER", "SECRETARY", "ACTIVE");
        Browser owner = login(coOwner);
        String path = readWritePath(member);
        assertError(owner.put(path, GRANT, false), 403, "ACCESS_DENIED");
        assertError(owner.put(MEMBERS + "/not-a-uuid/read-write", GRANT, true), 400, "INVALID_INPUT");
        for (String invalid : List.of("", "null", "true", "[]", "{}", "{\"granted\":null}", "{\"granted\":1}",
            "{\"granted\":\"true\"}", "{\"granted\":true,\"permission\":\"DELETE_RECORDS\"}",
            "{\"granted\":false,\"granted\":true}", "{\"granted\":true} {}"))
        {
            assertError(owner.put(path, invalid, true), 400, "INVALID_INPUT");
        }
        assertEquals(0L, grantCount(member, "READ_WRITE", true));
        assertEquals(0L, auditCount(member));
    }

    @Test
    void writeGrantLifecycleKeepsReadAndDeletionIndependentInAnExistingSession() throws Exception
    {
        UUID account = account("Fictional Delegated Secretary");
        UUID member = membership(first, account, "MEMBER", "SECRETARY", "ACTIVE");
        grant(member, "READ");
        Browser owner = login(coOwner);
        Browser secretary = login(account);
        String path = readWritePath(member);

        assertNoContent(owner.put(path, REVOKE, true));
        assertEquals(0L, auditCount(member));
        String patientPhone = "28 123 456";
        assertError(secretary.createPatient(patientPhone), 403, "ACCESS_DENIED");
        assertError(owner.put(DELETION_PERMISSIONS + "/" + member, GRANT, true), 409,
            "DELETION_PERMISSION_NOT_GRANTABLE");
        assertNoContent(owner.put(path, GRANT, true));
        assertNoContent(owner.put(path, GRANT, true));
        assertEquals(1L, grantCount(member, "READ_WRITE", true));
        assertEquals(1L, grantCount(member, "READ_WRITE", false));
        assertEquals(coOwner, jdbc.queryForObject("SELECT granted_by FROM " + platform("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = 'READ_WRITE'", UUID.class, member));
        assertSanitizedAudit(member);
        assertState(rosterRow(owner, member), "READ_WRITE", false, false);
        assertDeleteCapability(secretary, false);
        String createdPatient = response(secretary.createPatient(patientPhone), 201).get("id").asString();

        assertNoContent(owner.put(DELETION_PERMISSIONS + "/" + member, GRANT, true));
        assertState(rosterRow(owner, member), "READ_WRITE", true, true);
        assertDeleteCapability(secretary, true);
        assertNoContent(owner.put(path, REVOKE, true));
        assertNoContent(owner.put(path, REVOKE, true));
        JsonNode reader = rosterRow(owner, member);
        assertState(reader, "READ", true, false);
        assertActions(reader, true, false, false, true);
        assertDeleteCapability(secretary, false);
        assertError(secretary.createPatient("29 123 456"), 403, "ACCESS_DENIED");
        assertEquals(createdPatient, response(secretary.get("/api/patients/" + createdPatient), 200).get("id")
            .asString());
        assertEquals(1L, grantCount(member, "READ", false));
        assertEquals(1L, grantCount(member, "DELETE_RECORDS", false));
        assertEquals(1L, grantCount(member, "READ_WRITE", true));
        assertEquals(0L, grantCount(member, "READ_WRITE", false));
        assertEquals(3L, auditCount(member));

        assertNoContent(owner.put(path, GRANT, true));
        assertState(rosterRow(owner, member), "READ_WRITE", true, true);
        assertDeleteCapability(secretary, true);
        assertEquals(2L, grantCount(member, "READ_WRITE", true));
        assertEquals(1L, grantCount(member, "READ_WRITE", false));
        assertEquals(4L, auditCount(member));
        assertNoContent(owner.put(DELETION_PERMISSIONS + "/" + member, REVOKE, true));
        assertState(rosterRow(owner, member), "READ_WRITE", false, false);
        assertDeleteCapability(secretary, false);
        assertEquals(5L, auditCount(member));
    }

    @Test
    void auditFailureRollsBackBothGrantAndRevokeButDoesNotAffectNoOps() throws Exception
    {
        UUID reader = membership(first, account("Fictional Failed Grant"), "MEMBER", "SECRETARY", "ACTIVE");
        UUID writer = membership(first, account("Fictional Failed Revoke"), "MEMBER", "SECRETARY", "ACTIVE");
        grant(writer, "READ_WRITE");
        Browser owner = login(coOwner);
        String events = tenant(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + events + " ADD CONSTRAINT reject_team_audit_test"
            + " CHECK (entity_type <> 'membership' OR operation <> 'UPDATE') NOT VALID");
        try
        {
            assertError(owner.put(readWritePath(reader), GRANT, true), 500, "UNAVAILABLE");
            assertError(owner.put(readWritePath(writer), REVOKE, true), 500, "UNAVAILABLE");
            assertNoContent(owner.put(readWritePath(reader), REVOKE, true));
            assertNoContent(owner.put(readWritePath(writer), GRANT, true));
            assertEquals(0L, grantCount(reader, "READ_WRITE", true));
            assertEquals(1L, grantCount(writer, "READ_WRITE", false));
            assertEquals(0L, auditCount(reader));
            assertEquals(0L, auditCount(writer));
        } finally
        {
            jdbc.execute("ALTER TABLE " + events + " DROP CONSTRAINT reject_team_audit_test");
        }
    }

    @Test
    void rosterStaysAvailableWhenTheWriteManagementViewLosesRuntimePrivileges() throws Exception
    {
        UUID member = membership(first, account("Fictional Write View Outage"), "MEMBER", "SECRETARY", "ACTIVE");
        Browser owner = login(coOwner);
        String view = platform("read_write_permissions");
        jdbc.execute("REVOKE UPDATE (revoked_at) ON " + view + " FROM docukore_app");
        try
        {
            JsonNode entry = rosterRow(owner, member);
            assertState(entry, "NONE", false, false);
            assertActions(entry, false, false, false, false);
            assertAvailability(entry, false, true);
            assertError(owner.put(readWritePath(member), GRANT, true), 503, "READ_WRITE_MANAGEMENT_UNAVAILABLE");
            assertEquals(0L, grantCount(member, "READ_WRITE", true));
            assertEquals(0L, auditCount(member));
        } finally
        {
            jdbc.execute("GRANT UPDATE (revoked_at) ON " + view + " TO docukore_app");
        }
    }

    @Test
    void deletingClinicalRecordsAndDelegatingDeletionHaveDistinctReadiness() throws Exception
    {
        UUID target = account("Fictional Deletion View Outage");
        UUID member = membership(second, target, "MEMBER", "SECRETARY", "ACTIVE");
        grant(member, "READ_WRITE");
        grant(member, "DELETE_RECORDS");
        Browser owner = login(second.ownerId());
        Browser secretary = login(target);
        assertCapabilities(owner, true, true);
        assertCapabilities(login(coOwner), true, true);
        String deletionView = "record_deletion_permissions";
        String hiddenView = "temporarily_unavailable_deletion_permissions";
        jdbc.execute("ALTER VIEW " + platform(deletionView) + " RENAME TO " + hiddenView);
        try
        {
            JsonNode entry = rosterRow(owner, member);
            assertState(entry, "READ_WRITE", true, true);
            assertActions(entry, false, true, false, false);
            assertAvailability(entry, true, false);
            assertDeleteCapability(secretary, true);
            assertCapabilities(owner, true, false);
            assertCapabilities(login(coOwner), true, false);
            assertError(owner.get(DELETION_PERMISSIONS), 503, "DELETION_UNAVAILABLE");
            assertError(owner.put(DELETION_PERMISSIONS + "/" + member, REVOKE, true), 503, "DELETION_UNAVAILABLE");
        } finally
        {
            jdbc.execute("ALTER VIEW " + platform(hiddenView) + " RENAME TO " + deletionView);
        }

        String impact = tenant(second, "patient_deletion_impact") + "(uuid, uuid)";
        jdbc.execute("REVOKE EXECUTE ON FUNCTION " + impact + " FROM docukore_app");
        try
        {
            JsonNode entry = rosterRow(owner, member);
            assertState(entry, "READ_WRITE", true, false);
            assertActions(entry, false, true, false, false);
            assertAvailability(entry, true, false);
            assertDeleteCapability(secretary, false);
            assertError(owner.get(DELETION_PERMISSIONS), 503, "DELETION_UNAVAILABLE");
            assertAvailability(rosterRow(login(coOwner), ownerMembership), true, true);
            assertNoContent(owner.put(readWritePath(member), REVOKE, true));
            assertEquals(1L, grantCount(member, "DELETE_RECORDS", false));
        } finally
        {
            jdbc.execute("GRANT EXECUTE ON FUNCTION " + impact + " TO docukore_app");
        }
    }

    @Test
    void concurrentIdenticalGrantsWriteOneHistoryRowAndOneAuditEvent() throws Exception
    {
        UUID member = membership(first, account("Fictional Concurrent Target"), "MEMBER", "SECRETARY", "ACTIVE");
        var bothReady = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        Browser firstOwner = login(first.ownerId());
        Browser secondOwner = login(coOwner);
        try (var executor = Executors.newFixedThreadPool(2))
        {
            var firstRequest = executor.submit(() -> concurrentGrant(firstOwner, member, bothReady, start));
            var secondRequest = executor.submit(() -> concurrentGrant(secondOwner, member, bothReady, start));
            try
            {
                assertTrue(bothReady.await(10, TimeUnit.SECONDS));
            } finally
            {
                start.countDown();
            }
            assertNoContent(firstRequest.get(25, TimeUnit.SECONDS));
            assertNoContent(secondRequest.get(25, TimeUnit.SECONDS));
        }
        assertEquals(1L, grantCount(member, "READ_WRITE", true));
        assertEquals(1L, grantCount(member, "READ_WRITE", false));
        assertEquals(1L, auditCount(member));
    }

    @Test
    void deletionGrantWaitingBehindWriteRevocationRechecksAccessAfterTheCommit() throws Exception
    {
        UUID member = membership(first, account("Fictional Racing Target"), "MEMBER", "SECRETARY", "ACTIVE");
        grant(member, "READ_WRITE");
        Browser revokingOwner = login(first.ownerId());
        Browser grantingOwner = login(coOwner);
        String lockKey = "cabinet-member-permissions:" + first.cabinetId() + ":" + member;
        try (var executor = Executors.newFixedThreadPool(2))
        {
            Future<HttpResponse<String>> revocation;
            Future<HttpResponse<String>> deletion;
            try (Connection gate = PLATFORM.migratorDataSource().getConnection())
            {
                gate.setAutoCommit(false);
                try
                {
                    int gatePid = holdWriteGrantRow(gate, member);
                    revocation = executor.submit(() -> revokingOwner.put(readWritePath(member), REVOKE, true));
                    int revokePid = awaitBlockedPermissionWriter(lockKey, true, gatePid, revocation);
                    deletion = executor.submit(() -> grantingOwner.put(DELETION_PERMISSIONS + "/" + member,
                        GRANT, true));
                    awaitBlockedPermissionWriter(lockKey, false, revokePid, deletion);
                } finally
                {
                    gate.rollback();
                }
            }
            assertNoContent(revocation.get(25, TimeUnit.SECONDS));
            assertError(deletion.get(25, TimeUnit.SECONDS), 409, "DELETION_PERMISSION_NOT_GRANTABLE");
        }
        assertState(rosterRow(grantingOwner, member), "NONE", false, false);
        assertEquals(1L, grantCount(member, "READ_WRITE", true));
        assertEquals(0L, grantCount(member, "READ_WRITE", false));
        assertEquals(0L, grantCount(member, "DELETE_RECORDS", true));
        assertEquals(1L, auditCount(member));
    }

    private static int holdWriteGrantRow(Connection gate, UUID member) throws SQLException
    {
        // Keep the revoke's write blocked after it acquires the shared permission lock.
        try (var statement = gate.prepareStatement("SELECT pg_catalog.pg_backend_pid() FROM "
            + platform("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = 'READ_WRITE' AND revoked_at IS NULL FOR UPDATE"))
        {
            statement.setObject(1, member);
            try (var result = statement.executeQuery())
            {
                assertTrue(result.next());
                return result.getInt(1);
            }
        }
    }

    private int awaitBlockedPermissionWriter(String lockKey, boolean lockGranted, int blockerPid,
        Future<HttpResponse<String>> response) throws Exception
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline)
        {
            List<Integer> blocked = jdbc.queryForList("SELECT pid FROM pg_catalog.pg_locks"
                + " WHERE database = (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database())"
                + " AND locktype = 'advisory' AND objsubid = 1 AND granted = ?"
                + " AND ((classid::bigint << 32) | objid::bigint) = pg_catalog.hashtextextended(?, 0)"
                + " AND ? = ANY(pg_catalog.pg_blocking_pids(pid))", Integer.class, lockGranted, lockKey, blockerPid);
            if (!blocked.isEmpty())
            {
                return blocked.getFirst();
            }
            if (response.isDone())
            {
                fail("Permission request completed before the expected lock wait: " + response.get().statusCode());
            }
            Thread.sleep(20);
        }
        return fail("Permission writer did not wait behind the expected PostgreSQL lock holder");
    }

    private static HttpResponse<String> concurrentGrant(Browser owner, UUID member, CountDownLatch bothReady,
        CountDownLatch start) throws Exception
    {
        bothReady.countDown();
        assertTrue(start.await(10, TimeUnit.SECONDS));
        return owner.put(readWritePath(member), GRANT, true);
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

    private Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(account).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
    }

    private static JsonNode response(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static JsonNode row(JsonNode body, UUID member)
    {
        assertTrue(body.isArray());
        return body.valueStream().filter(row -> member.toString().equals(row.path("membershipId").asString()))
            .findFirst().orElseThrow();
    }

    private static String readWritePath(UUID member)
    {
        return MEMBERS + "/" + member + "/read-write";
    }

    private static String tenant(TestFixtures.CabinetFixture cabinet, String relation)
    {
        return OwnedTestDatabase.identifier(cabinet.schemaName()) + "." + OwnedTestDatabase.identifier(relation);
    }

    private void grant(UUID member, String code)
    {
        jdbc.update("INSERT INTO " + platform("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) VALUES (?, ?, ?, now())",
            UUID.randomUUID(), member, code);
    }

    private long grantCount(UUID member, String code, boolean includeRevoked)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + platform("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = ?"
            + (includeRevoked ? "" : " AND revoked_at IS NULL"), Long.class, member, code);
    }

    private long auditCount(UUID member)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + tenant(first, "audit_logs")
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'", Long.class, member);
    }

    private void assertSanitizedAudit(UUID member)
    {
        assertEquals(1L, auditCount(member));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM " + tenant(first, "audit_logs")
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'"
            + " AND cabinet_id = ? AND user_id = ? AND user_role = 'OWNER'"
            + " AND changed_fields IS NULL AND previous_values IS NULL AND new_values IS NULL"
            + " AND ip_address IS NULL AND user_agent IS NULL", Long.class, member, first.cabinetId(), coOwner));
    }

    private static JsonNode rosterRow(Browser browser, UUID member) throws Exception
    {
        return row(response(browser.get(MEMBERS), 200), member);
    }

    private static JsonNode assertIdentity(JsonNode roster, UUID member, String fullName)
    {
        JsonNode entry = row(roster, member);
        assertEquals(member.toString(), entry.get("memberReference").asString());
        assertEquals("MEMBER", entry.get("role").asString());
        if (fullName == null)
        {
            assertTrue(entry.get("fullName").isNull());
        } else
        {
            assertEquals(fullName, entry.get("fullName").asString());
        }
        return entry;
    }

    private static void assertState(JsonNode entry, String access, boolean granted, boolean effective)
    {
        assertEquals(access, entry.get("effectiveAccess").asString());
        assertEquals(granted, entry.get("deletionGranted").asBoolean());
        assertEquals(effective, entry.get("canDeleteRecords").asBoolean());
    }

    private static void assertActions(JsonNode entry, boolean grantWrite, boolean revokeWrite, boolean grantDelete,
        boolean revokeDelete)
    {
        assertEquals(grantWrite, entry.get("canGrantReadWrite").asBoolean());
        assertEquals(revokeWrite, entry.get("canRevokeReadWrite").asBoolean());
        assertEquals(grantDelete, entry.get("canGrantDeletion").asBoolean());
        assertEquals(revokeDelete, entry.get("canRevokeDeletion").asBoolean());
    }

    private static void assertAvailability(JsonNode entry, boolean write, boolean deletion)
    {
        assertEquals(write, entry.get("readWriteManagementAvailable").asBoolean());
        assertEquals(deletion, entry.get("deletionManagementAvailable").asBoolean());
    }

    private static void assertDeleteCapability(Browser browser, boolean delete) throws Exception
    {
        assertCapabilities(browser, delete, false);
    }

    private static void assertCapabilities(Browser browser, boolean delete, boolean manage) throws Exception
    {
        assertEquals(JSON.valueToTree(Map.of("canDeleteRecords", delete, "canManageDeletionPermission", manage)),
            response(browser.get(DELETION_CAPABILITIES), 200));
    }

    private static void assertError(HttpResponse<String> response, int status, String code)
    {
        assertEquals(code, response(response, status).get("code").asString());
    }

    private static void assertNoContent(HttpResponse<String> response)
    {
        assertEquals(204, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(response.body().isEmpty());
    }

    /** Cookie-backed client using the production security and CSRF filters. */
    private static final class Browser
    {
        /** Application test port. */
        private final int port;
        /** Session and CSRF cookies. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Client for real HTTP requests. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        private HttpResponse<String> get(String path) throws Exception
        {
            return send(request(path).GET());
        }

        private HttpResponse<String> login(UUID account) throws Exception
        {
            String form = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(form)));
        }

        private HttpResponse<String> put(String path, String json, boolean useCsrf) throws Exception
        {
            var request = request(path).header("Content-Type", "application/json");
            if (useCsrf)
            {
                request.header("X-XSRF-TOKEN", csrf());
            }
            return send(request.PUT(HttpRequest.BodyPublishers.ofString(json)));
        }

        private HttpResponse<String> createPatient(String phone) throws Exception
        {
            String json = JSON.writeValueAsString(Map.of("firstName", "Fictional", "familyName", "Team Access",
                "phone", phone));
            return send(request("/api/patients").header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(json)));
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(25));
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
