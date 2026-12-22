package com.docukore.infrastructure.persistence;

import com.docukore.infrastructure.configuration.PlatformProperties;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.session.jdbc.config.annotation.SpringSessionTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * Shared persistence infrastructure for tenant JPA and platform JDBC transactions.
 *
 * <p>Tenant templates use the primary tenant JPA manager and are opened only after cabinet
 * authorization has established the tenant context. Platform templates use the separate
 * platform JDBC manager and never participate in tenant persistence.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PlatformProperties.class)
public class PersistenceConfiguration
{

    @Bean
    @SpringSessionTransactionManager
    JdbcTransactionManager platformTransactionManager(DataSource dataSource)
    {
        return new JdbcTransactionManager(dataSource);
    }

    // Adding a JDBC manager disables Boot's default JPA manager; retain tenant JPA explicitly.
    @Bean(name = "transactionManager")
    @Primary
    JpaTransactionManager tenantTransactionManager(EntityManagerFactory entityManagers)
    {
        return new JpaTransactionManager(entityManagers);
    }

    /**
     * Tenant JPA read snapshot: REQUIRED, read-only, REPEATABLE_READ, no timeout.
     *
     * <p>Keeps multi-query reads consistent without participating in writes.
     *
     * @param transactionManager primary tenant JPA transaction manager
     * @return configured tenant read-only template
     */
    @Bean
    TransactionTemplate tenantReadTransactions(
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return template;
    }

    /**
     * Tenant JPA ordinary write: REQUIRED, writable, database default isolation, no timeout.
     *
     * <p>Joins an existing tenant transaction when one is active.
     *
     * @param transactionManager primary tenant JPA transaction manager
     * @return configured tenant write template
     */
    @Bean
    TransactionTemplate tenantWriteTransactions(
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        return new TransactionTemplate(transactionManager);
    }

    /**
     * Tenant JPA post-lock write: REQUIRED, writable, explicit READ_COMMITTED, no timeout.
     *
     * <p>Ensures fresh statement snapshots after waiting for an exclusive row lock.
     *
     * @param transactionManager primary tenant JPA transaction manager
     * @return configured tenant post-lock write template
     */
    @Bean
    TransactionTemplate tenantReadCommittedWriteTransactions(
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    /**
     * Tenant JPA after-commit audit write: REQUIRES_NEW, writable, database default isolation, no timeout.
     *
     * <p>Records a VIEW audit only after the completed read-only transaction commits.
     *
     * @param transactionManager primary tenant JPA transaction manager
     * @return configured tenant audit after-commit template
     */
    @Bean
    TransactionTemplate tenantAuditAfterCommitTransactions(
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    /**
     * Platform JDBC ordinary write: REQUIRED, writable, database default isolation, no timeout.
     *
     * <p>Uses the separate platform manager for platform metadata only.
     *
     * @param platformTransactionManager separate platform JDBC transaction manager
     * @return configured platform write template
     */
    @Bean
    TransactionTemplate platformWriteTransactions(
        @Qualifier("platformTransactionManager") PlatformTransactionManager platformTransactionManager)
    {
        return new TransactionTemplate(platformTransactionManager);
    }

    /**
     * Platform JDBC permanent allocation: REQUIRES_NEW, writable, database default isolation, no timeout.
     *
     * <p>Commits permanent platform allocation before any caller's recoverable provisioning transaction.
     *
     * @param platformTransactionManager separate platform JDBC transaction manager
     * @return configured platform REQUIRES_NEW template
     */
    @Bean
    TransactionTemplate platformRequiresNewTransactions(
        @Qualifier("platformTransactionManager") PlatformTransactionManager platformTransactionManager)
    {
        TransactionTemplate template = new TransactionTemplate(platformTransactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
}
