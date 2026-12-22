package com.docukore.tenant;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Shared tenant persistence access contract using real thread-bound state and no database. */
class TenantPersistenceGuardTest
{
    /** Fictional cabinet identity for trusted schema binding. */
    private static final UUID CABINET = UUID.fromString("33333333-3333-3333-3333-333333333333");
    /** Fictional allocated schema name. */
    private static final String SCHEMA = "fictional_tenant";

    /** Tenant-aware factory, which must never be asked to create an independent entity manager. */
    private final EntityManagerFactory entityManagers = mock(EntityManagerFactory.class);
    /** Transaction-bound entity manager. */
    private final EntityManager entityManager = mock(EntityManager.class);
    /** Hibernate session of the bound entity manager. */
    private final Session session = mock(Session.class);

    @AfterEach
    void releaseThreadState()
    {
        TransactionSynchronizationManager.unbindResourceIfPossible(entityManagers);
        TenantContext.clear();
    }

    @Test
    void requireEntityManagerReturnsJoinedTransactionBoundManager()
    {
        TransactionSynchronizationManager.bindResource(entityManagers, new EntityManagerHolder(entityManager));
        when(entityManager.isJoinedToTransaction()).thenReturn(true);
        assertSame(entityManager, TenantPersistenceGuard.requireEntityManager(entityManagers));
        verifyNoInteractions(entityManagers);
    }

    @Test
    void requireEntityManagerFailsWithoutBoundManager()
    {
        assertThrows(IllegalStateException.class,
            () -> TenantPersistenceGuard.requireEntityManager(entityManagers));
        verifyNoInteractions(entityManagers);
    }

    @Test
    void requireEntityManagerFailsWhenManagerIsNotJoinedToTransaction()
    {
        TransactionSynchronizationManager.bindResource(entityManagers, new EntityManagerHolder(entityManager));
        when(entityManager.isJoinedToTransaction()).thenReturn(false);
        assertThrows(IllegalStateException.class,
            () -> TenantPersistenceGuard.requireEntityManager(entityManagers));
        verifyNoInteractions(entityManagers);
    }

    @Test
    void requireSessionUnwrapsJoinedTransactionBoundManager()
    {
        TransactionSynchronizationManager.bindResource(entityManagers, new EntityManagerHolder(entityManager));
        when(entityManager.isJoinedToTransaction()).thenReturn(true);
        when(entityManager.unwrap(Session.class)).thenReturn(session);
        assertSame(session, TenantPersistenceGuard.requireSession(entityManagers));
        verifyNoInteractions(entityManagers);
    }

    @Test
    void requireJoinedSessionRejectsNullAndUnjoinedManager()
    {
        assertThrows(IllegalStateException.class, () -> TenantPersistenceGuard.requireJoinedSession(null));
        when(entityManager.isJoinedToTransaction()).thenReturn(false);
        assertThrows(IllegalStateException.class,
            () -> TenantPersistenceGuard.requireJoinedSession(entityManager));
        when(entityManager.isJoinedToTransaction()).thenReturn(true);
        when(entityManager.unwrap(Session.class)).thenReturn(session);
        assertSame(session, TenantPersistenceGuard.requireJoinedSession(entityManager));
    }

    @Test
    void quotedSchemaUsesOnlyTrustedTenantContext()
    {
        assertThrows(IllegalStateException.class, TenantPersistenceGuard::quotedSchema);
        try (var ignored = TenantContext.open(CABINET, SCHEMA))
        {
            assertEquals("\"fictional_tenant\"", TenantPersistenceGuard.quotedSchema());
        }
    }
}
