package com.docukore.cabinet.patient;

import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.tenant.TenantRequestFilter;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.jpa.repository.support.JpaEntityInformationSupport;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Exercises Spring Data's assigned-ID lifecycle against the existing tenant PostgreSQL infrastructure. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PatientRepositoryIntegrationTest extends SharedSpringBootTest
{
    /** Owns both the test platform and its allocated tenant. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("patient_repository");
    /** Runtime pool retired before owned-schema cleanup. */
    private final HikariDataSource dataSource;
    /** Sets up the trusted tenant scope before opening the transaction. */
    private final TenantRequestFilter tenantFilter;
    /** Factory for the transaction-bound tenant entity manager. */
    private final EntityManagerFactory entityManagers;
    /** Tenant JPA transaction boundary. */
    private final TransactionTemplate writes;
    /** Real Spring Data repository proxy. */
    private final PatientRepository patients;

    PatientRepositoryIntegrationTest(HikariDataSource dataSource, TenantRequestFilter tenantFilter,
                                     EntityManagerFactory entityManagers,
                                     @Qualifier("transactionManager") PlatformTransactionManager transactionManager,
                                     PatientRepository patients)
    {
        this.dataSource = dataSource;
        this.tenantFilter = tenantFilter;
        this.entityManagers = entityManagers;
        this.writes = new TransactionTemplate(transactionManager);
        this.patients = patients;
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @Test
    void savePersistsTheOriginalAssignedIdPatientAndReloadsItAsExisting() throws Exception
    {
        var cabinet = TestFixtures.createCabinetWithOwner(PLATFORM.jdbc());
        UUID patientId = UUID.randomUUID();
        var patient = new Patient(patientId, cabinet.cabinetId(), "PAT-000001", "Fictional", "Patient",
            cabinet.ownerId(), Clock.systemUTC());
        var request = new MockHttpServletRequest();
        request.setAttribute(TenantRequestFilter.TRUSTED_CABINET_ATTRIBUTE, cabinet.cabinetId());

        tenantFilter.doFilter(request, new MockHttpServletResponse(), (req, res) ->
            writes.executeWithoutResult(status ->
            {
                var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
                assertNotNull(entityManager);
                var entityInformation = JpaEntityInformationSupport.getEntityInformation(Patient.class, entityManager);

                assertSame(patient, patients.save(patient), "save should persist the supplied instance, not merge it");
                entityManager.flush();
                assertFalse(entityInformation.isNew(patient), "The inserted instance should no longer be new");

                entityManager.clear();
                Patient reloaded = patients.findById(patientId).orElseThrow();
                assertEquals("Fictional", reloaded.getLegalGivenName());
                assertFalse(entityInformation.isNew(reloaded), "A loaded patient should not be considered new");
            }));
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        dataSource.close();
        PLATFORM.close();
    }
}
