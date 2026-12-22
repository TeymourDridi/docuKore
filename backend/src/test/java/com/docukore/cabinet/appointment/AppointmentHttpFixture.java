package com.docukore.cabinet.appointment;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.TestFixtures;
import com.docukore.support.TestSchemaAllocator;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Shared fictional account, cabinet, patient and session fixtures for appointment HTTP tests. */
final class AppointmentHttpFixture implements AutoCloseable
{
    /** Fictional login password for test-only accounts. */
    private static final String PASSWORD = "Fictional-appointment-test-passphrase!";
    /** The independently owned platform data source used only for fixtures. */
    private final TestFixtures.OwnedPlatform platform;
    /** Fixture JDBC operations through the platform migrator role. */
    private final JdbcTemplate jdbc;
    /** Tenant allocation receipt owner for this fixture instance. */
    private final OwnedTestDatabase.Scope resources;
    /** Restricted application pool retired before owned schema cleanup. */
    private final HikariDataSource runtime;
    /** Password encoder for the real session login filter. */
    private final PasswordEncoder passwords;
    /** HTTP server's random port. */
    private final int port;
    /** Cabinet owner with ordinary full authority. */
    private final UUID owner;
    /** Co-owner with an active OWNER membership. */
    private final UUID coOwner;
    /** Member with explicit READ_WRITE grant. */
    private final UUID readWriteMember;
    /** Member with explicit READ grant. */
    private final UUID reader;
    /** Secretary without appointment permission. */
    private final UUID ungrantedSecretary;
    /** User with no cabinet membership, including platform administrator-shaped account. */
    private final UUID platformAdmin;
    /** Independent owner of the second cabinet. */
    private final UUID secondOwner;
    /** Owner membership's cabinet. */
    private final TestFixtures.CabinetFixture first;
    /** Independently provisioned owner cabinet. */
    private final TestFixtures.CabinetFixture second;

    /**
     * Creates isolated real-HTTP fixtures using the caller-owned platform and test runtime pool.
     *
     * @param platform isolated latest-migrated platform owned by the test class
     * @param runtime application runtime pool which this fixture retires at close
     * @param passwords encoder for fictional test login accounts
     * @param port actual random HTTP server port
     */
    AppointmentHttpFixture(TestFixtures.OwnedPlatform platform, HikariDataSource runtime,
                           PasswordEncoder passwords, int port)
    {
        this.platform = platform;
        this.jdbc = platform.jdbc();
        this.runtime = runtime;
        this.passwords = passwords;
        this.port = port;
        this.resources = OwnedTestDatabase.scope(platform.migratorDataSource());
        String hash = passwords.encode(PASSWORD);
        this.owner = account(platform, hash);
        this.coOwner = account(platform, hash);
        this.secondOwner = account(platform, hash);
        this.readWriteMember = account(platform, hash);
        this.reader = account(platform, hash);
        this.ungrantedSecretary = account(platform, hash);
        this.platformAdmin = account(platform, hash);
        this.first = TestFixtures.createCabinet(jdbc, platform.schema(), owner, resources);
        this.second = TestFixtures.createCabinet(jdbc, platform.schema(), secondOwner, resources);
        membership(platform, first, owner, "OWNER", "DOCTOR");
        membership(platform, first, coOwner, "OWNER", "DOCTOR");
        membership(platform, second, secondOwner, "OWNER", "DOCTOR");
        membership(platform, first, readWriteMember, "MEMBER", "SECRETARY");
        membership(platform, first, reader, "MEMBER", "SECRETARY");
        membership(platform, first, ungrantedSecretary, "MEMBER", "SECRETARY");
        grant(platform, first, readWriteMember, "READ_WRITE");
        grant(platform, first, reader, "READ");
    }

    /**
     * Constructor ordering compatible with concurrent/deletion test callers.
     *
     * @param port actual random HTTP server port
     * @param runtime application runtime pool which this fixture retires at close
     * @param passwords encoder for fictional test login accounts
     * @param platform isolated latest-migrated platform owned by the test class
     */
    AppointmentHttpFixture(int port, HikariDataSource runtime, PasswordEncoder passwords,
                           TestFixtures.OwnedPlatform platform)
    {
        this(platform, runtime, passwords, port);
    }

    JdbcTemplate jdbc()
    {
        return jdbc;
    }

    HikariDataSource fixtureDataSource()
    {
        return runtime;
    }

    HikariDataSource migratorDataSource()
    {
        return platform.migratorDataSource();
    }


    Browser anonymous()
    {
        return new Browser(port);
    }

    UUID newOwner()
    {
        return account(platform, passwords.encode(PASSWORD));
    }

    TestFixtures.CabinetFixture firstCabinet()
    {
        return first;
    }

    TestFixtures.CabinetFixture secondCabinet()
    {
        return second;
    }

    UUID owner()
    {
        return owner;
    }

    UUID coOwner()
    {
        return coOwner;
    }

    UUID otherOwner()
    {
        return secondOwner;
    }

    UUID secondOwner()
    {
        return secondOwner;
    }

    UUID readWriteMember()
    {
        return readWriteMember;
    }

    UUID reader()
    {
        return reader;
    }

    UUID ungrantedSecretary()
    {
        return ungrantedSecretary;
    }

    UUID platformAdmin()
    {
        return platformAdmin;
    }

    UUID membershipId(UUID account)
    {
        return membershipId(first, account);
    }

    UUID membershipId(TestFixtures.CabinetFixture cabinet, UUID account)
    {
        return jdbc.queryForObject("SELECT id FROM " + platformTable("cabinet_memberships")
            + " WHERE cabinet_id = ? AND user_id = ?", UUID.class, cabinet.cabinetId(), account);
    }

    TestFixtures.CabinetFixture newCabinet(UUID ownerAccount)
    {
        TestFixtures.CabinetFixture cabinet = TestFixtures.createCabinet(jdbc, platform.schema(), ownerAccount,
            resources);
        membership(platform, cabinet, ownerAccount, "OWNER", "DOCTOR");
        return cabinet;
    }

    TestFixtures.CabinetFixture newIncompleteCabinet(UUID ownerAccount)
    {
        TestFixtures.CabinetFixture cabinet = TestSchemaAllocator.allocateSchema(jdbc, platform.schema(), resources,
            ownerAccount, "7").toCabinetFixture(ownerAccount);
        membership(platform, cabinet, ownerAccount, "OWNER", "DOCTOR");
        return cabinet;
    }

    TestFixtures.CabinetFixture newCabinetWithoutAppointments(UUID ownerAccount)
    {
        TestFixtures.CabinetFixture cabinet = newCabinet(ownerAccount);
        jdbc.execute("DROP TABLE " + tenantTable(cabinet, "appointment_events"));
        jdbc.execute("DROP TABLE " + tenantTable(cabinet, "appointments"));
        jdbc.execute("DROP TABLE " + tenantTable(cabinet, "agenda_settings"));
        return cabinet;
    }

    String platformTable(String table)
    {
        return platformSchema() + "." + OwnedTestDatabase.identifier(table);
    }

    void addMembership(TestFixtures.CabinetFixture cabinet, UUID account, String role, String staffType)
    {
        TestFixtures.createMembership(jdbc, platform.schema(), cabinet.cabinetId(), account, role, staffType);
    }

    void grant(TestFixtures.CabinetFixture cabinet, UUID account, String permission)
    {
        jdbc.update("INSERT INTO " + platformTable("membership_permissions")
            + " (id, membership_id, permission_code, granted_at)"
            + " VALUES (?, ?, ?, now())", UUID.randomUUID(), membershipId(cabinet, account), permission);
    }

    Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        if (browser.get("/api/auth/csrf").statusCode() != 204 || browser.login(account).statusCode() != 200
            || browser.get("/api/auth/csrf").statusCode() != 204)
        {
            throw new IllegalStateException("Fictional appointment fixture account could not log in");
        }
        return browser;
    }

    UUID insertPatient(TestFixtures.CabinetFixture cabinet)
    {
        return insertPatient(cabinet, UUID.randomUUID());
    }

    UUID insertPatient(TestFixtures.CabinetFixture cabinet, UUID id)
    {
        jdbc.update("INSERT INTO " + tenantTable(cabinet, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, birth_precision,"
            + " created_at, updated_at) VALUES (?, ?, ?, 'Fictional', 'Appointment', 'UNKNOWN', now(), now())",
            id, cabinet.cabinetId(), "APT-" + id);
        return id;
    }

    String tenantTable(TestFixtures.CabinetFixture cabinet, String table)
    {
        return OwnedTestDatabase.identifier(cabinet.schemaName()) + "." + OwnedTestDatabase.identifier(table);
    }

    private String platformSchema()
    {
        return OwnedTestDatabase.identifier(platform.schema());
    }

    private UUID account(TestFixtures.OwnedPlatform platform, String hash)
    {
        UUID id = TestFixtures.createUser(jdbc, platform.schema());
        jdbc.update("UPDATE " + OwnedTestDatabase.identifier(platform.schema())
            + ".users SET password_hash = ? WHERE id = ?", hash, id);
        return id;
    }

    private void membership(TestFixtures.OwnedPlatform platform, TestFixtures.CabinetFixture cabinet,
                           UUID account, String role, String staffType)
    {
        TestFixtures.createMembership(jdbc, platform.schema(), cabinet.cabinetId(), account, role, staffType);
    }

    private void grant(TestFixtures.OwnedPlatform platform, TestFixtures.CabinetFixture cabinet,
                       UUID account, String permission)
    {
        jdbc.update("INSERT INTO " + OwnedTestDatabase.identifier(platform.schema())
            + ".membership_permissions (id, membership_id, permission_code, granted_at)"
            + " SELECT ?, id, ?, now() FROM " + OwnedTestDatabase.identifier(platform.schema())
            + ".cabinet_memberships WHERE cabinet_id = ? AND user_id = ?",
            UUID.randomUUID(), permission, cabinet.cabinetId(), account);
    }

    @Override
    public void close()
    {
        runtime.close();
        resources.close();
    }

    /** Cookie-backed browser client which traverses real authentication and CSRF filters. */
    static final class Browser
    {
        /** Application's random server port. */
        private final int port;
        /** Stores session and CSRF cookies. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Real JDK HTTP transport. */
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
            String body = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD,
                StandardCharsets.UTF_8);
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> post(String path, String body) throws Exception
        {
            return post(path, body, true);
        }

        HttpResponse<String> post(String path, String body, boolean withCsrf) throws Exception
        {
            return send(jsonRequest(path, body, withCsrf).POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> put(String path, String body) throws Exception
        {
            return put(path, body, true);
        }

        HttpResponse<String> put(String path, String body, boolean withCsrf) throws Exception
        {
            return send(jsonRequest(path, body, withCsrf).PUT(HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> patch(String path, String body) throws Exception
        {
            return patch(path, body, true);
        }

        HttpResponse<String> patch(String path, String body, boolean withCsrf) throws Exception
        {
            return send(jsonRequest(path, body, withCsrf).method("PATCH", HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> delete(String path, String confirmationToken, boolean withCsrf) throws Exception
        {
            HttpRequest.Builder request = request(path);
            if (confirmationToken != null)
            {
                request.header("X-Deletion-Confirmation", confirmationToken);
            }
            return send(withCsrf ? csrf(request).DELETE() : request.DELETE());
        }

        private HttpRequest.Builder jsonRequest(String path, String body, boolean withCsrf)
        {
            HttpRequest.Builder request = request(path).header("Content-Type", "application/json");
            return withCsrf ? csrf(request) : request;
        }

        private HttpRequest.Builder csrf(HttpRequest.Builder request)
        {
            return request.header("X-XSRF-TOKEN", csrf());
        }

        private String csrf()
        {
            return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> "XSRF-TOKEN".equals(cookie.getName())).map(java.net.HttpCookie::getValue)
                .findFirst().orElseThrow();
        }

        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception
        {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }
    }
}
