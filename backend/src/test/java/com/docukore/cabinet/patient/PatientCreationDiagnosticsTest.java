package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.cabinet.access.AuthorizedCabinetAccessWithPermissions;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.Query;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Inject a non-audit persistence failure without a database; HTTP tests cover real transaction outcomes. */
class PatientCreationDiagnosticsTest
{
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void rejectedPatientFlushRetainsOriginalAndReportsTrustedContextBeforePublicTranslation(boolean numberConflict)
    {
        UUID cabinet = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var account = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        var gateway = mock(AuthorizedCabinetAccessWithPermissions.class);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(gateway.executeWrite(eq(cabinet), any(Supplier.class)))
            .thenAnswer(call -> ((Supplier<?>) call.getArgument(1)).get());
        var transactions = mock(PlatformTransactionManager.class);
        var status = new SimpleTransactionStatus();
        when(transactions.getTransaction(any())).thenReturn(status);
        var factory = mock(EntityManagerFactory.class);
        var manager = mock(EntityManager.class);
        var sequence = mock(Query.class, RETURNS_SELF);
        when(manager.isJoinedToTransaction()).thenReturn(true);
        when(manager.createNativeQuery(anyString())).thenReturn(sequence);
        when(sequence.getSingleResult()).thenReturn(23L);
        var patients = mock(PatientRepository.class);
        when(patients.save(any(Patient.class))).thenAnswer(call -> call.getArgument(0));
        var audit = mock(AuditService.class);
        var service = new PatientCreationService(authorization, gateway, account, patients, audit, factory,
            new TransactionTemplate(transactions), Clock.systemUTC());
        String state = numberConflict ? "23505" : "23514";
        var driver = new SQLException("Fictional rejected patient tuple", state, 17);
        PersistenceException original = numberConflict
            ? new ConstraintViolationException("Fictional number conflict", driver, "unique_patient_number")
            : new PersistenceException("Fictional flush rejection", driver);
        doThrow(original).when(manager).flush();
        var request = new CreatePatientRequest("Fictional", "Patient", "20 123 456", "1990-02-28",
            "Fictional note for a rejected flush");

        TransactionSynchronizationManager.bindResource(factory, new EntityManagerHolder(manager));
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn("synthetic_patient");
            tenant.when(TenantContext::isPresent).thenReturn(true);
            if (numberConflict)
            {
                var conflict = assertThrows(NumberConflict.class, () -> service.create(request));
                assertSame(original, conflict.getCause());
            } else
            {
                assertSame(original, assertThrows(PersistenceException.class, () -> service.create(request)));
            }
            var saved = ArgumentCaptor.forClass(Patient.class);
            verify(patients).save(saved.capture());
            var failed = logs.event(null, "PATIENT_CREATE_FAILED", "stage=PATIENT_INSERT", "cabinetId=" + cabinet,
                "schema=synthetic_patient", "actorId=" + actor, "entityId=" + saved.getValue().getId(),
                "patientNumber=PAT-000023", "initialNote=" + request.initialNote(), "sqlState=" + state,
                "vendorCode=17", "constraint=" + (numberConflict ? "unique_patient_number" : "null"));
            var stack = failed.getThrowableProxy();
            assertNotNull(stack);
            assertEquals(original.getClass().getName(), stack.getClassName());
            assertNotNull(stack.getCause());
            assertEquals(driver.getMessage(), stack.getCause().getMessage());
            assertTrue(stack.getCause().getStackTraceElementProxyArray().length > 0);
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
        verify(transactions).rollback(status);
        verifyNoInteractions(audit);
    }
}
