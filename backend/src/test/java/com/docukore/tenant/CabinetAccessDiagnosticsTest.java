package com.docukore.tenant;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.membership.CabinetMembershipRepository;
import com.docukore.cabinet.access.Permission;
import com.docukore.cabinet.access.PermissionManagementReadiness;
import com.docukore.identity.CurrentAccount;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.cabinet.access.AuthorizedCabinetAccess;
import com.docukore.cabinet.access.AuthorizedCabinetAccessWithPermissions;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Exercises the actual access gates and tenant scope, with fictional platform decisions and no live connections. */
@org.junit.jupiter.api.extension.ExtendWith(com.docukore.support.ApplicationLoggingExtension.class)
class CabinetAccessDiagnosticsTest
{
    /** Authenticated account returned by the backend. */
    private static final UUID ACTOR = UUID.fromString("11111111-1111-4111-8111-111111111111");
    /** Backend-confirmed cabinet. */
    private static final UUID CABINET = UUID.fromString("22222222-2222-4222-8222-222222222222");
    /** Candidate that must not be resolved or presented as a trusted cabinet. */
    private static final UUID OTHER = UUID.fromString("33333333-3333-4333-8333-333333333333");
    /** Catalog-confirmed schema, independent of the cabinet UUID. */
    private static final String SCHEMA = "cabinet_fictional_wp2";
    /** Marker for callback, credential or document/provider detail that belongs in neither destination. */
    private static final String EXCLUDED = "fictional-provider-handle-and-session-cookie";
    /** Only the request boundary owns this correlation; the access gates must preserve it. */
    private final String requestId = UUID.randomUUID().toString();
    /** Request correlation inherited by the test thread. */
    private String previousId;
    /** Private parent reached by the configured access and tenant categories. */
    private final Logger internal = (Logger) LoggerFactory.getLogger("com.docukore.diagnostics.internal");
    /** Root appender observes ordinary traffic and detects accidental private propagation. */
    private final Logger ordinary = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** Prior explicit private diagnostic verbosity. */
    private Level previousLevel;
    /** In-memory private events on the test thread. */
    private final ListAppender<ILoggingEvent> details = new ListAppender<>();
    /** In-memory ordinary events on the test thread. */
    private final ListAppender<ILoggingEvent> console = new ListAppender<>();
    /** No actual SQL, network or database infrastructure. */
    private final DataSource source = mock(DataSource.class);
    /** JdbcTemplate over the mock datasource. */
    private final JdbcTemplate jdbc = new JdbcTemplate(source);
    /** Fictional authenticated actor source. */
    private final CurrentAccount accounts = mock(CurrentAccount.class);
    /** Platform association decision, separate from per-operation permissions. */
    private final CabinetMembershipRepository members = mock(CabinetMembershipRepository.class);
    /** Platform permission and cabinet-selection decisions. */
    private final CabinetAuthorizationService grants = mock(CabinetAuthorizationService.class);
    /** Real catalog mapper and opening code use the mock data source. */
    private final CabinetTenantSchemaMapper mapper = new CabinetTenantSchemaMapper(jdbc);
    /** Real gate so failures cannot accidentally be caught by a mocked outer boundary. */
    private final CabinetTenantAccess tenants = new CabinetTenantAccess(jdbc, mapper,
        new PlatformProperties("public"));
    /** Real membership gate and scope cleanup. */
    private final AuthorizedCabinetAccess access = new AuthorizedCabinetAccess(accounts, members, tenants);
    /** Read/write and deletion authority are separate decisions. */
    private final AuthorizedCabinetAccessWithPermissions permissions = new AuthorizedCabinetAccessWithPermissions(
        access, grants, accounts, new TenantDeletionReadiness(jdbc));

    @BeforeEach
    void observeRoutes()
    {
        previousId = MDC.get("requestId");
        MDC.put("requestId", requestId);
        previousLevel = internal.getLevel();
        internal.setLevel(Level.DEBUG);
        details.start();
        console.start();
        internal.addAppender(details);
        ordinary.addAppender(console);
        LoggerFactory.getLogger(getClass()).warn("event=CABINET_TEST_CONTROL");
    }

    @AfterEach
    void checkIsolationAndRestore()
    {
        try
        {
            assertEquals(requestId, MDC.get("requestId"));
            assertTrue(console.list.stream().anyMatch(e -> e.getMessage().equals("event=CABINET_TEST_CONTROL")));
            assertFalse(console.list.stream().anyMatch(e -> e.getLoggerName().startsWith(internal.getName())
                || contains(e, ACTOR.toString(), CABINET.toString(), OTHER.toString(), SCHEMA, EXCLUDED)));
            assertFalse(details.list.stream().anyMatch(e -> contains(e, OTHER.toString(), EXCLUDED)));
        } finally
        {
            internal.detachAppender(details);
            ordinary.detachAppender(console);
            details.stop();
            console.stop();
            internal.setLevel(previousLevel);
            TenantContext.clear();
            if (previousId == null)
            {
                MDC.remove("requestId");
            } else
            {
                MDC.put("requestId", previousId);
            }
        }
    }

    @Test
    void unauthenticatedAccessDoesNotSelectACabinetOrExposeAuthenticationDetail()
    {
        var error = new org.springframework.security.authentication.AuthenticationCredentialsNotFoundException(
            EXCLUDED);
        when(accounts.requireId()).thenThrow(error);
        assertSame(error, assertThrows(error.getClass(), () -> access.execute(OTHER, () -> fail("No actor"))));
        event("CABINET_ACCESS_REJECTED", "stage=ACTOR", "reason=AUTHENTICATION_REQUIRED");
        verifyNoInteractions(members, grants, source);
    }

    @Test
    void hibernateBindingMismatchDoesNotRunADiagnosticLookup()
    {
        try (var scope = TenantContext.open(CABINET, SCHEMA))
        {
            assertThrows(IllegalStateException.class, () -> mapper.schemaName(OTHER));
            event("TENANT_SCHEMA_RESOLUTION_FAILED", "stage=BOUND_SCHEMA", "reason=MISMATCH", "schema=" + SCHEMA);
        }
        verifyNoInteractions(source);
    }

    @Test
    void invalidCabinetAndMissingOperationAreDistinctAndDoNotFormatTheCallback()
    {
        Supplier<String> operation = new Supplier<>()
        {
            @Override
            public String get()
            {
                return fail("Invalid access must not execute its callback");
            }

            @Override
            public String toString()
            {
                return EXCLUDED;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> access.execute(new UUID(0, 0), operation));
        assertThrows(IllegalArgumentException.class, () -> access.execute(OTHER, null));
        event("CABINET_ACCESS_REJECTED", "reason=INVALID_CABINET");
        event("CABINET_ACCESS_REJECTED", "reason=MISSING_OPERATION");
        verifyNoInteractions(accounts, members, source);
    }

    @Test
    void activeTransactionRejectsOpeningBeforeResolution()
    {
        boolean active = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try
        {
            assertThrows(IllegalStateException.class, () -> tenants.open(CABINET));
            event("TENANT_CONTEXT_OPEN_FAILED", "stage=PRECONDITION", "transactionActive=true");
            absent("TENANT_SCHEMA_RESOLVED");
            absent("TENANT_CONTEXT_OPENED");
            verifyNoInteractions(source);
        } finally
        {
            TransactionSynchronizationManager.setActualTransactionActive(active);
        }
    }

    @Test
    void inactiveMembershipDoesNotResolveOrReportTheUntrustedCandidate()
    {
        when(accounts.requireId()).thenReturn(ACTOR);
        assertThrows(AccessDeniedException.class,
            () -> access.execute(OTHER, () -> fail("Denied membership")));
        event("CABINET_ACCESS_DENIED", "stage=MEMBERSHIP", "actorId=" + ACTOR);
        absent("CABINET_OPERATION_DENIED");
        verifyNoInteractions(source, grants);
    }

    @Test
    void downstreamDenialIsNotAMembershipFailureAndCannotForwardAProviderCause() throws SQLException
    {
        rows(SCHEMA, true);
        when(accounts.requireId()).thenReturn(ACTOR);
        when(members.hasActiveMembership(CABINET, ACTOR)).thenReturn(true);
        RuntimeException denial = new AccessDeniedException(EXCLUDED);
        denial.initCause(new IllegalStateException(EXCLUDED));
        var actual = assertThrows(RuntimeException.class, () -> access.execute(CABINET, () ->
        {
            assertEquals(SCHEMA, TenantContext.getSchemaName());
            throw denial;
        }));
        assertSame(denial, actual);
        assertFalse(TenantContext.isPresent());
        event("TENANT_SCHEMA_RESOLVED", "cabinetId=" + CABINET, "schema=" + SCHEMA);
        event("TENANT_CONTEXT_OPENED", "cabinetId=" + CABINET, "schema=" + SCHEMA);
        var downstream = event("CABINET_OPERATION_DENIED", "stage=DOWNSTREAM", "actorId=" + ACTOR, "schema=" + SCHEMA);
        assertNull(downstream.getThrowableProxy());
        absent("CABINET_ACCESS_DENIED");
    }

    @Test
    void noIdentityEvidenceDoesNotReportAResolvedSchemaOrAnOpenContext() throws SQLException
    {
        rows(null, true);
        assertThrows(IllegalStateException.class, () -> tenants.open(CABINET));
        event("TENANT_SCHEMA_RESOLUTION_FAILED", "reason=EVIDENCE_COUNT", "matches=0");
        absent("TENANT_SCHEMA_RESOLVED");
        absent("TENANT_CONTEXT_OPENED");
        assertFalse(TenantContext.isPresent());
    }

    @Test
    void resolvedButUnavailableCabinetIsNotAnOpenContext() throws SQLException
    {
        rows(SCHEMA, false);
        assertThrows(IllegalStateException.class, () -> tenants.open(CABINET));
        event("TENANT_SCHEMA_RESOLVED", "schema=" + SCHEMA);
        event("TENANT_CONTEXT_OPEN_FAILED", "stage=AVAILABILITY", "reason=NOT_READY", "schema=" + SCHEMA);
        absent("TENANT_CONTEXT_OPENED");
        assertFalse(TenantContext.isPresent());
    }

    @Test
    void failedBindingAfterPositiveAvailabilityDoesNotReportOpenSuccess() throws SQLException
    {
        rows("fictional-invalid-identifier", true);
        assertThrows(IllegalArgumentException.class, () -> tenants.open(CABINET));
        event("TENANT_CONTEXT_OPEN_FAILED", "stage=BINDING");
        absent("TENANT_CONTEXT_OPENED");
        assertFalse(TenantContext.isPresent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCatalogQueriesRetainTheDriverAndHaveOneDiagnosticStack(boolean availability) throws SQLException
    {
        var query = rows(SCHEMA, true);
        var driver = new SQLSyntaxErrorException("Fictional catalog lookup failed", "42P01");
        when(query[availability ? 1 : 0].executeQuery()).thenThrow(driver);
        var failure = assertThrows(DataAccessException.class, () -> tenants.open(CABINET));
        assertSame(driver, failure.getMostSpecificCause());
        var error = event(availability ? "TENANT_CONTEXT_OPEN_FAILED" : "TENANT_SCHEMA_RESOLUTION_FAILED",
            availability ? "stage=AVAILABILITY" : "stage=IDENTITY", "reason=DATABASE", "cabinetId=" + CABINET);
        assertNotNull(error.getThrowableProxy());
        assertEquals(1L, details.list.stream().filter(e -> e.getThrowableProxy() != null).count());
        absent("TENANT_CONTEXT_OPENED");
        if (!availability)
        {
            absent("TENANT_SCHEMA_RESOLVED");
        }
    }

    @Test
    void connectionFailureRetainsItsCauseButDoesNotDumpConnectionCredentials() throws SQLException
    {
        var driver = new SQLException("password=" + EXCLUDED, "08001");
        when(source.getConnection()).thenThrow(driver);
        var failure = assertThrows(DataAccessException.class, () -> tenants.open(CABINET));
        assertSame(driver, failure.getMostSpecificCause());
        var error = event("TENANT_SCHEMA_RESOLUTION_FAILED", "stage=IDENTITY", "reason=DATABASE", "sqlState=08001");
        assertNull(error.getThrowableProxy());
        absent("TENANT_SCHEMA_RESOLVED");
        absent("TENANT_CONTEXT_OPENED");
    }

    @Test
    void deniedWriteReportsRequiredAndActualGrantWithoutSelectingACabinet()
    {
        when(accounts.requireId()).thenReturn(ACTOR);
        when(grants.resolvePermission(OTHER, ACTOR)).thenReturn(Permission.READ);
        assertThrows(AccessDeniedException.class, () -> permissions.executeWrite(OTHER, () -> fail("Denied write")));
        event("CABINET_PERMISSION_DENIED", "stage=PERMISSION", "required=READ_WRITE", "actual=READ",
            "actorId=" + ACTOR);
        verify(grants, never()).requireSoleAvailableCabinet(any());
        verifyNoInteractions(source, members);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedPermissionCheckAndFailedDenialDetailLookupAreDistinguished(boolean detail)
    {
        when(accounts.requireId()).thenReturn(ACTOR);
        var error = new DataAccessResourceFailureException("Fictional permission lookup failed");
        if (detail)
        {
            when(grants.resolvePermission(OTHER, ACTOR)).thenThrow(error);
        } else
        {
            when(grants.hasPermission(OTHER, ACTOR, Permission.READ)).thenThrow(error);
        }
        assertSame(error, assertThrows(DataAccessException.class,
            () -> permissions.executeRead(OTHER, () -> fail("Failed permission lookup"))));
        event("CABINET_PERMISSION_FAILED", detail ? "stage=DENIAL_DETAIL" : "stage=PERMISSION_CHECK", "required=READ");
        absent("CABINET_PERMISSION_DENIED");
        verifyNoInteractions(source, members);
    }

    @Test
    void deleteSelectionMismatchDoesNotResolveTheCandidateOrCheckItsCapabilities()
    {
        when(accounts.requireId()).thenReturn(ACTOR);
        when(grants.requireSoleAvailableCabinet(ACTOR)).thenReturn(CABINET);
        assertThrows(AccessDeniedException.class, () -> permissions.executeDelete(OTHER, () -> fail("Wrong cabinet")));
        event("CABINET_PERMISSION_DENIED", "stage=DELETE_SELECTION", "reason=CABINET_MISMATCH", "cabinetId=" + CABINET);
        verify(grants, never()).deletionCapabilities(any(), any());
        verifyNoInteractions(source, members);
    }

    @Test
    void deleteRecheckRejectsWrongBindingBeforeResolvingAnActor()
    {
        try (var scope = TenantContext.open(CABINET, SCHEMA))
        {
            assertThrows(IllegalStateException.class, () -> permissions.requireDelete(OTHER));
            event("CABINET_PERMISSION_FAILED", "stage=DELETE_BINDING", "cabinetId=" + CABINET, "schema=" + SCHEMA);
            assertEquals(CABINET, TenantContext.requireCabinetId());
        }
        verifyNoInteractions(accounts, grants, members, source);
    }

    @Test
    void missingDeleteCapabilityIsNotAReadinessFailure()
    {
        when(accounts.requireId()).thenReturn(ACTOR);
        when(grants.requireSoleAvailableCabinet(ACTOR)).thenReturn(CABINET);
        when(grants.deletionCapabilities(CABINET, ACTOR))
            .thenReturn(new CabinetAuthorizationService.DeletionCapabilities(false, false));
        assertThrows(AccessDeniedException.class,
            () -> permissions.executeDelete(CABINET, () -> fail("Delete not granted")));
        event("CABINET_PERMISSION_DENIED", "stage=DELETE_CAPABILITY", "actorId=" + ACTOR, "cabinetId=" + CABINET);
        verifyNoInteractions(source, members);
    }

    @Test
    void deleteReadinessUsesOnlyTheBoundSchemaAndKeepsItsUnavailableOutcome() throws SQLException
    {
        var query = rows(null, false)[1];
        try (var scope = TenantContext.open(CABINET, SCHEMA))
        {
            assertThrows(TenantDeletionReadiness.Unavailable.class, () -> new TenantDeletionReadiness(jdbc)
                .requireReady());
            verify(query).setString(1, SCHEMA);
            event("TENANT_DELETION_NOT_READY", "cabinetId=" + CABINET, "schema=" + SCHEMA);
        }
        absent("CABINET_PERMISSION_DENIED");
    }

    @Test
    void platformPermissionReadinessRetainsItsTranslatedExceptionAndDriver() throws SQLException
    {
        var driver = new SQLSyntaxErrorException("Fictional missing grant catalog", "42P01", 23);
        when(rows(null, false)[1].executeQuery()).thenThrow(driver);
        var readiness = new PermissionManagementReadiness(jdbc, new PlatformProperties("public"));
        var failure = assertThrows(DataAccessException.class, readiness::isDeletePermissionReady);
        assertSame(driver, failure.getMostSpecificCause());
        var error = event("PERMISSION_MANAGEMENT_READINESS_FAILED", "stage=CATALOG_QUERY", "reason=DATABASE",
            "view=record_deletion_permissions", "schema=public", "sqlState=42P01", "vendorCode=23");
        assertEquals(driver.getMessage(), error.getThrowableProxy().getMessage());
    }

    @Test
    void transactionalPermissionReadinessKeepsItsPublicExceptionAndOriginalSqlCause() throws SQLException
    {
        var manager = mock(EntityManager.class);
        var session = mock(Session.class);
        var connection = mock(Connection.class);
        var driver = new SQLException("Fictional grant catalog error", "42501");
        when(manager.isJoinedToTransaction()).thenReturn(true);
        when(manager.unwrap(Session.class)).thenReturn(session);
        when(session.doReturningWork(any())).thenAnswer(call -> call.<ReturningWork<?>>getArgument(0)
            .execute(connection));
        when(connection.prepareStatement(anyString())).thenThrow(driver);
        var readiness = new PermissionManagementReadiness(jdbc, new PlatformProperties("public"));
        var failure = assertThrows(PersistenceException.class, () -> readiness.isWritePermissionReady(manager));
        assertSame(driver, failure.getCause());
        var error = event("PERMISSION_MANAGEMENT_READINESS_FAILED", "stage=TRANSACTION_CATALOG_QUERY",
            "reason=DATABASE", "view=read_write_permissions", "schema=public", "sqlState=42501", "vendorCode=0");
        assertNotNull(error.getThrowableProxy());
        assertEquals(driver.getMessage(), error.getThrowableProxy().getMessage());
        verifyNoInteractions(source);
    }

    /**
     * Supply catalog evidence and one scalar answer; JdbcTemplate still calls the selected statements.
     * @param schema resolved schema name, or null for no identity evidence
     * @param ready result of the scalar availability or readiness query
     * @return the identity and scalar statements, in that order, for failure injection and verification
     */
    private PreparedStatement[] rows(String schema, boolean ready) throws SQLException
    {
        var connection = mock(Connection.class);
        var identity = mock(PreparedStatement.class);
        var check = mock(PreparedStatement.class);
        var names = mock(ResultSet.class);
        var scalar = mock(ResultSet.class);
        var metadata = mock(ResultSetMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenAnswer(call ->
            call.<String>getArgument(0).contains("cabinet_schema_allocations") ? identity : check);
        when(identity.executeQuery()).thenReturn(names);
        when(names.next()).thenReturn(schema != null, false);
        when(names.getString("schema_name")).thenReturn(schema);
        when(check.executeQuery()).thenReturn(scalar);
        when(scalar.next()).thenReturn(true, false);
        when(scalar.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(scalar.getBoolean(1)).thenReturn(ready);
        return new PreparedStatement[]{identity, check};
    }

    private ILoggingEvent event(String code, String... fields)
    {
        var events = details.list.stream().filter(e -> e.getFormattedMessage().startsWith("event=" + code + " "))
            .filter(e -> java.util.Arrays.stream(fields).allMatch(e.getFormattedMessage()::contains)).toList();
        assertEquals(1, events.size(), "Expected one private " + code);
        var result = events.getFirst();
        assertEquals(requestId, result.getMDCPropertyMap().get("requestId"));
        return result;
    }

    private void absent(String code)
    {
        assertFalse(details.list.stream().anyMatch(e -> e.getFormattedMessage().startsWith("event=" + code + " ")),
            () -> "Unexpected private " + code);
    }

    private static boolean contains(ILoggingEvent event, String... markers)
    {
        for (String marker : markers)
        {
            if (event.getFormattedMessage().contains(marker))
            {
                return true;
            }
            for (var cause = event.getThrowableProxy(); cause != null; cause = cause.getCause())
            {
                if (cause.getMessage() != null && cause.getMessage().contains(marker))
                {
                    return true;
                }
            }
        }
        return false;
    }
}
