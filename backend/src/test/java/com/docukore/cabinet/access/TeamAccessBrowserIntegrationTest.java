package com.docukore.cabinet.access;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Production-bundle browser verification against an invocation-owned team-access fixture. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TeamAccessBrowserIntegrationTest extends SharedSpringBootTest
{
    /** Fully migrated, class-owned platform fixture. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("team_access_browser");
    /** JSON encoder for the child-process standard input. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional password used only by the owned accounts in this test. */
    private static final String PASSWORD = "Fictional-browser-verification-test!";
    /** Browser verification process deadline. */
    private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(120);
    /** Maximum output retained from the trusted verification script. */
    private static final int MAX_OUTPUT_BYTES = 8192;
    /** Spring Boot application port. */
    private final int port;
    /** Application runtime pool closed before the fixture schemas. */
    private final HikariDataSource dataSource;
    /** Fixture writes use the migration role; HTTP requests use the application runtime role. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Exact ownership receipts for the cabinet tenant schema. */
    private final OwnedTestDatabase.Scope resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    /** Password hash shared by the fictional test accounts. */
    private final String passwordHash;
    /** The single owned cabinet used by the browser workflow. */
    private TestFixtures.CabinetFixture cabinet;
    /** Owner account identifier and login name. */
    private UUID ownerId;
    /** Owner login name. */
    private String ownerUsername;
    /** Co-owner login name. */
    private String coOwnerUsername;
    /** Regular member login name. */
    private String memberUsername;
    /** Membership identifier for the regular member. */
    private UUID memberId;
    /** Membership identifier for the duplicate-name member. */
    private UUID duplicateMemberId;
    /** Membership identifier for the unnamed member. */
    private UUID unnamedMemberId;

    TeamAccessBrowserIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
        PasswordEncoder passwords)
    {
        this.port = port;
        this.dataSource = dataSource;
        this.passwordHash = passwords.encode(PASSWORD);
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @BeforeAll
    void createOwnedFixture()
    {
        ownerId = account("Fictional Browser Owner");
        ownerUsername = ownerId.toString();
        cabinet = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), ownerId, resources);
        membership(cabinet, ownerId, "OWNER", "DOCTOR");

        UUID coOwnerId = account("Fictional Browser Co-owner");
        coOwnerUsername = coOwnerId.toString();
        membership(cabinet, coOwnerId, "OWNER", "DOCTOR");

        UUID memberAccount = account("Fictional Browser Member");
        memberUsername = memberAccount.toString();
        memberId = membership(cabinet, memberAccount, "MEMBER", "SECRETARY");
        duplicateMemberId = membership(cabinet, account("Fictional Browser Member"), "MEMBER", "SECRETARY");
        unnamedMemberId = membership(cabinet, account(null), "MEMBER", "SECRETARY");
    }

    @AfterAll
    void removeOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @Test
    void productionBrowserManagesMemberPermissionsAndLeavesValueFreeAudit() throws Exception
    {
        Path projectRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().getParent();
        Path backendTarget = projectRoot.resolve("backend").resolve("target").toAbsolutePath().normalize();
        Path script = projectRoot.resolve("scripts").resolve("team-access-browser-verification.mjs");
        Path productionIndex = projectRoot.resolve("frontend").resolve("dist").resolve("frontend")
            .resolve("browser").resolve("index.html");
        boolean installedBrowser = Files.isRegularFile(Path.of("C:/Program Files/Google/Chrome/Application/chrome.exe"))
            || Files.isRegularFile(Path.of("C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"));
        Assumptions.assumeTrue(installedBrowser, "Installed Chrome or Edge is required for browser verification");
        Assumptions.assumeTrue(Files.isRegularFile(productionIndex),
            "Production frontend build is missing; build it before browser verification");

        Path artifactDirectory = backendTarget;
        Map<String, Object> input = Map.of(
            "backendPort", port,
            "ownerUsername", ownerUsername,
            "coOwnerUsername", coOwnerUsername,
            "memberUsername", memberUsername,
            "memberId", memberId.toString(),
            "duplicateMemberId", duplicateMemberId.toString(),
            "unnamedMemberId", unnamedMemberId.toString(),
            "password", PASSWORD,
            "artifactDirectory", artifactDirectory.toString());

        ProcessBuilder builder = new ProcessBuilder("node", script.toString());
        builder.directory(projectRoot.toFile());
        builder.environment().keySet().removeIf(key -> key.startsWith("DB_") || key.startsWith("DOCUKORE_")
            || key.startsWith("SPRING_") || key.startsWith("PG"));
        builder.redirectErrorStream(true);
        Process process = builder.start();
        CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> readSafeOutput(process));
        try
        {
            try (OutputStream stdin = process.getOutputStream())
            {
                stdin.write(JSON.writeValueAsBytes(input));
            }
            if (!process.waitFor(PROCESS_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
            {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                assertTrue(false, "Browser verification exceeded its 120-second timeout");
            }
            String report = output.get(10, TimeUnit.SECONDS).trim();
            assertEquals(0, process.exitValue(), "Browser verification failed; inspect its safe result artifact");
            assertTrue(report.matches("Browser verification passed: \\d+ checks; four confirmed permission writes\\.?"),
                "Browser verification did not return its expected safe summary");
            System.out.println(report);
        } finally
        {
            if (process.isAlive())
            {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }

        assertPermissionHistory("READ_WRITE");
        assertPermissionHistory("DELETE_RECORDS");
        assertValueFreeOwnerAudit();
    }

    private UUID account(String fullName)
    {
        UUID id = UUID.randomUUID();
        String username = id.toString();
        jdbc.update("INSERT INTO " + platform("users") + " (id, username, username_normalized, password_hash,"
            + " full_name, deployment_mode, account_status, activated_at, created_at)"
            + " VALUES (?, ?, ?, ?, ?, 'local', 'ACTIVE', now(), now())",
            id, username, username, passwordHash, fullName);
        return id;
    }

    private UUID membership(TestFixtures.CabinetFixture ownedCabinet, UUID account, String role, String staff)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + platform("cabinet_memberships")
            + " (id, cabinet_id, user_id, membership_role, staff_type, status) VALUES (?, ?, ?, ?, ?, 'ACTIVE')",
            id, ownedCabinet.cabinetId(), account, role, staff);
        return id;
    }

    private void assertPermissionHistory(String permission)
    {
        String table = platform("membership_permissions");
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE membership_id = ? AND permission_code = ? AND revoked_at IS NULL", Long.class,
            memberId, permission));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE membership_id = ? AND permission_code = ? AND revoked_at IS NOT NULL", Long.class,
            memberId, permission));
    }

    private void assertValueFreeOwnerAudit()
    {
        String table = tenant(cabinet, "audit_logs");
        assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'", Long.class, memberId));
        assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'"
            + " AND cabinet_id = ? AND user_id = ? AND user_role = 'OWNER'"
            + " AND changed_fields IS NULL AND previous_values IS NULL AND new_values IS NULL"
            + " AND ip_address IS NULL AND user_agent IS NULL", Long.class, memberId, cabinet.cabinetId(), ownerId));
    }

    private static String platform(String relation)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(relation);
    }

    private static String tenant(TestFixtures.CabinetFixture ownedCabinet, String relation)
    {
        return OwnedTestDatabase.identifier(ownedCabinet.schemaName()) + "."
            + OwnedTestDatabase.identifier(relation);
    }

    private static String readSafeOutput(Process process)
    {
        try (InputStream stdout = process.getInputStream(); ByteArrayOutputStream safe = new ByteArrayOutputStream())
        {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = stdout.read(buffer)) != -1)
            {
                int retained = Math.min(count, MAX_OUTPUT_BYTES - safe.size());
                if (retained > 0)
                {
                    safe.write(buffer, 0, retained);
                }
            }
            return safe.toString(StandardCharsets.UTF_8);
        } catch (IOException failure)
        {
            throw new IllegalStateException("Could not read browser verification summary");
        }
    }
}
