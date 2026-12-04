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
import java.util.LinkedHashMap;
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
    /** Fictional charts exercised only by the native-browser acceptance workflow. */
    private final Map<String, String> clinicalPatients = new LinkedHashMap<>();
    /** Exact prior audit identifiers whose survival is independent of legitimate browser VIEW events. */
    private final Map<UUID, UUID> priorClinicalAudits = new LinkedHashMap<>();
    /** Chart whose final audit insert is deliberately rejected to prove transaction rollback. */
    private UUID rollbackPatientId;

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
        // Four parallel chart reads retain their connections while separate VIEW audits acquire another four.
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "8");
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
        jdbc.update("INSERT INTO " + platform("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) VALUES (?, ?, 'READ', now())",
            UUID.randomUUID(), duplicateMemberId);
        for (String purpose : new String[]{"owner", "coOwner", "individual", "stale", "rollback", "appointment"})
        {
            UUID patient = clinicalPatient();
            clinicalPatients.put(purpose, patient.toString());
            clinicalRecords(patient, purpose.equals("individual") ? 21 : 1);
        }
        rollbackPatientId = UUID.fromString(clinicalPatients.get("rollback"));
        jdbc.execute("ALTER TABLE " + tenant(cabinet, "audit_logs")
            + " ADD CONSTRAINT reject_browser_chart_audit CHECK (operation <> 'DELETE' OR entity_id <> '"
            + rollbackPatientId + "'::uuid) NOT VALID");
        UUID appointment = UUID.randomUUID();
        UUID appointmentPatient = UUID.fromString(clinicalPatients.get("appointment"));
        jdbc.update("INSERT INTO " + tenant(cabinet, "appointments")
            + " (id, patient_id, starts_at, ends_at, duration_minutes, status, created_at, updated_at,"
            + " created_by, updated_by) VALUES (?, ?, now(), now() + interval '30 minutes', 30,"
            + " 'CANCELLED', now(), now(), ?, ?)", appointment, appointmentPatient, ownerId, ownerId);
        jdbc.update("INSERT INTO " + tenant(cabinet, "appointment_events")
            + " (id, appointment_id, version, event_kind, actor_id, actor_role, occurred_at, new_starts_at,"
            + " new_ends_at, new_status, changed_fields) VALUES (?, ?, 1, 'CREATED', ?, 'OWNER', now(),"
            + " now(), now() + interval '30 minutes', 'CANCELLED', ARRAY['status'])",
            UUID.randomUUID(), appointment, ownerId);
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
        Map<String, Object> input = Map.ofEntries(
            Map.entry("backendPort", port),
            Map.entry("ownerUsername", ownerUsername),
            Map.entry("coOwnerUsername", coOwnerUsername),
            Map.entry("memberUsername", memberUsername),
            Map.entry("memberId", memberId.toString()),
            Map.entry("readMemberUsername", jdbc.queryForObject("SELECT user_id FROM "
                + platform("cabinet_memberships") + " WHERE id = ?", UUID.class, duplicateMemberId).toString()),
            Map.entry("duplicateMemberId", duplicateMemberId.toString()),
            Map.entry("unnamedMemberId", unnamedMemberId.toString()),
            Map.entry("patients", clinicalPatients),
            Map.entry("password", PASSWORD),
            Map.entry("artifactDirectory", artifactDirectory.toString()));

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
            assertTrue(report.matches("Browser verification passed: \\d+ checks; ten confirmed permission writes\\.?"),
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

        assertPermissionHistory(memberId, "READ_WRITE", 3L);
        assertPermissionHistory(memberId, "DELETE_RECORDS", 1L);
        assertPermissionHistory(duplicateMemberId, "READ_WRITE", 1L);
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM " + platform("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = 'READ' AND revoked_at IS NULL",
            Long.class, duplicateMemberId));
        assertEquals(10L, jdbc.queryForObject("SELECT count(*) FROM " + tenant(cabinet, "audit_logs")
            + " WHERE entity_type = 'membership' AND operation = 'UPDATE' AND entity_id IN (?, ?)"
            + " AND user_id = ? AND changed_fields IS NULL AND previous_values IS NULL AND new_values IS NULL"
            + " AND ip_address IS NULL AND user_agent IS NULL", Long.class, memberId, duplicateMemberId, ownerId));
        assertValueFreeOwnerAudit();
        assertClinicalEndState();
    }

    private UUID clinicalPatient()
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + tenant(cabinet, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Browser chart', now(), now())", id, cabinet.cabinetId(), id.toString());
        return id;
    }

    private void clinicalRecords(UUID patient, int alertCount)
    {
        jdbc.update("INSERT INTO " + tenant(cabinet, "consultations")
            + " (id, patient_id, consultation_date, note, created_at, updated_at)"
            + " VALUES (?, ?, now(), 'Fictional browser visit', now(), now())", UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + tenant(cabinet, "patient_allergies")
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, is_active, created_at,"
            + " updated_at, created_by) VALUES (?, ?, 'DRUG', 'Fictional browser allergen', 'UNKNOWN',"
            + " false, now(), now(), ?)", UUID.randomUUID(), patient, ownerId);
        jdbc.update("INSERT INTO " + tenant(cabinet, "patient_conditions")
            + " (id, patient_id, condition_name, is_active, created_at, updated_at, created_by)"
            + " VALUES (?, ?, 'Fictional browser condition', false, now(), now(), ?)",
            UUID.randomUUID(), patient, ownerId);
        for (int index = 0; index < alertCount; index++)
        {
            jdbc.update("INSERT INTO " + tenant(cabinet, "patient_medical_alerts")
                + " (id, patient_id, alert_type, alert_description, severity, effective_from, is_active,"
                + " created_at, created_by) VALUES (?, ?, 'OTHER', 'Fictional browser alert', 'INFO',"
                + " now(), false, now(), ?)", UUID.randomUUID(), patient, ownerId);
        }
        UUID priorAudit = UUID.randomUUID();
        priorClinicalAudits.put(patient, priorAudit);
        jdbc.update("INSERT INTO " + tenant(cabinet, "audit_logs")
            + " (id, cabinet_id, entity_type, entity_id, operation, user_id, user_role, timestamp)"
            + " VALUES (?, ?, 'patient', ?, 'VIEW', ?, 'OWNER', now())",
            priorAudit, cabinet.cabinetId(), patient, ownerId);
    }

    private void assertClinicalEndState()
    {
        for (var entry : clinicalPatients.entrySet())
        {
            UUID patient = UUID.fromString(entry.getValue());
            boolean deleted = entry.getKey().equals("owner") || entry.getKey().equals("coOwner");
            assertEquals(deleted ? 0L : 1L, clinicalCount("patients", "id", patient));
            for (String table : new String[]{"consultations", "patient_allergies", "patient_conditions"})
            {
                long expected = deleted || entry.getKey().equals("individual") ? 0L
                    : entry.getKey().equals("stale") && table.equals("consultations") ? 2L : 1L;
                assertEquals(expected, clinicalCount(table, "patient_id", patient));
            }
            long expectedAlerts = deleted ? 0L : entry.getKey().equals("individual") ? 20L : 1L;
            assertEquals(expectedAlerts, clinicalCount("patient_medical_alerts", "patient_id", patient));
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM " + tenant(cabinet, "audit_logs")
                + " WHERE id = ? AND cabinet_id = ? AND entity_type = 'patient' AND entity_id = ?"
                + " AND operation = 'VIEW' AND user_id = ? AND user_role = 'OWNER'",
                Long.class, priorClinicalAudits.get(patient), cabinet.cabinetId(), patient, ownerId));
        }
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM " + tenant(cabinet, "appointments")
            + " WHERE status = 'CANCELLED'", Long.class));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM " + tenant(cabinet, "appointment_events"),
            Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM " + tenant(cabinet, "audit_logs")
            + " WHERE operation = 'DELETE' AND entity_id = ?", Long.class, rollbackPatientId));
    }

    private long clinicalCount(String table, String key, UUID id)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + tenant(cabinet, table) + " WHERE "
            + OwnedTestDatabase.identifier(key) + " = ?", Long.class, id);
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

    private void assertPermissionHistory(UUID membershipId, String permission, long revokedCount)
    {
        String table = platform("membership_permissions");
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE membership_id = ? AND permission_code = ? AND revoked_at IS NULL", Long.class,
            membershipId, permission));
        assertEquals(revokedCount, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE membership_id = ? AND permission_code = ? AND revoked_at IS NOT NULL", Long.class,
            membershipId, permission));
    }

    private void assertValueFreeOwnerAudit()
    {
        String table = tenant(cabinet, "audit_logs");
        assertEquals(8L, jdbc.queryForObject("SELECT count(*) FROM " + table
            + " WHERE entity_type = 'membership' AND entity_id = ? AND operation = 'UPDATE'", Long.class, memberId));
        assertEquals(8L, jdbc.queryForObject("SELECT count(*) FROM " + table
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
