package com.docukore.infrastructure.persistence;

import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Verifies shared tenant and platform transaction policy configuration. */
class PersistenceConfigurationTest
{
    /** Configuration under test. */
    private final PersistenceConfiguration configuration = new PersistenceConfiguration();
    /** Fictional platform data source. */
    private final DataSource dataSource = mock(DataSource.class);
    /** Fictional tenant entity manager factory. */
    private final EntityManagerFactory entityManagers = mock(EntityManagerFactory.class);

    @Test
    void tenantReadTransactionsUseReadOnlyRepeatableReadSnapshot()
    {
        JpaTransactionManager tenant = configuration.tenantTransactionManager(entityManagers);
        TransactionTemplate reads = configuration.tenantReadTransactions(tenant);

        assertSame(tenant, reads.getTransactionManager());
        assertTrue(reads.isReadOnly());
        assertEquals(TransactionDefinition.ISOLATION_REPEATABLE_READ, reads.getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRED, reads.getPropagationBehavior());
        assertEquals(TransactionDefinition.TIMEOUT_DEFAULT, reads.getTimeout());
    }

    @Test
    void tenantWriteTransactionsUseWritableDefaultIsolation()
    {
        JpaTransactionManager tenant = configuration.tenantTransactionManager(entityManagers);
        TransactionTemplate writes = configuration.tenantWriteTransactions(tenant);

        assertSame(tenant, writes.getTransactionManager());
        assertFalse(writes.isReadOnly());
        assertEquals(TransactionDefinition.ISOLATION_DEFAULT, writes.getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRED, writes.getPropagationBehavior());
        assertEquals(TransactionDefinition.TIMEOUT_DEFAULT, writes.getTimeout());
    }

    @Test
    void tenantReadCommittedWriteTransactionsUseExplicitReadCommitted()
    {
        JpaTransactionManager tenant = configuration.tenantTransactionManager(entityManagers);
        TransactionTemplate writes = configuration.tenantReadCommittedWriteTransactions(tenant);

        assertSame(tenant, writes.getTransactionManager());
        assertFalse(writes.isReadOnly());
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, writes.getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRED, writes.getPropagationBehavior());
        assertEquals(TransactionDefinition.TIMEOUT_DEFAULT, writes.getTimeout());
    }

    @Test
    void tenantAuditAfterCommitTransactionsRequireNewTransaction()
    {
        JpaTransactionManager tenant = configuration.tenantTransactionManager(entityManagers);
        TransactionTemplate audit = configuration.tenantAuditAfterCommitTransactions(tenant);

        assertSame(tenant, audit.getTransactionManager());
        assertFalse(audit.isReadOnly());
        assertEquals(TransactionDefinition.ISOLATION_DEFAULT, audit.getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, audit.getPropagationBehavior());
        assertEquals(TransactionDefinition.TIMEOUT_DEFAULT, audit.getTimeout());
    }

    @Test
    void platformTransactionsUseSeparatePlatformManager()
    {
        JdbcTransactionManager platform = configuration.platformTransactionManager(dataSource);
        JpaTransactionManager tenant = configuration.tenantTransactionManager(entityManagers);
        TransactionTemplate writes = configuration.platformWriteTransactions(platform);
        TransactionTemplate requiresNew = configuration.platformRequiresNewTransactions(platform);

        assertSame(dataSource, platform.getDataSource());
        assertNotSame(tenant, platform);
        assertSame(platform, writes.getTransactionManager());
        assertFalse(writes.isReadOnly());
        assertEquals(TransactionDefinition.ISOLATION_DEFAULT, writes.getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRED, writes.getPropagationBehavior());
        assertEquals(TransactionDefinition.TIMEOUT_DEFAULT, writes.getTimeout());
        assertSame(platform, requiresNew.getTransactionManager());
        assertFalse(requiresNew.isReadOnly());
        assertEquals(TransactionDefinition.ISOLATION_DEFAULT, requiresNew.getIsolationLevel());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, requiresNew.getPropagationBehavior());
        assertEquals(TransactionDefinition.TIMEOUT_DEFAULT, requiresNew.getTimeout());
    }
}
