package com.docukore.cabinet.patient;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** Reads persisted patient detail only after server-side cabinet discovery and READ authorization. */
@Service
public class PatientDetailService
{
    /** Centralized server-side cabinet selection and authorization. */
    private final CabinetAuthorizationService authorization;
    /** Existing READ permission and trusted tenant gateway. */
    private final AuthorizedCabinetAccessWithPermissions cabinetAccess;
    /** Authenticated account, never accepted as request input. */
    private final CurrentAccount currentAccount;
    /** Existing patient repository with scalar detail queries. */
    private final PatientRepository patients;
    /** Read-only snapshot opened only after cabinet authorization. */
    private final TransactionTemplate reads;

    public PatientDetailService(CabinetAuthorizationService authorization,
                                AuthorizedCabinetAccessWithPermissions cabinetAccess,
                                CurrentAccount currentAccount, PatientRepository patients,
                                @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.authorization = authorization;
        this.cabinetAccess = cabinetAccess;
        this.currentAccount = currentAccount;
        this.patients = patients;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /**
     * Reuse sole-cabinet discovery and authorize READ before querying patient detail.
     *
     * @param patientId the requested patient UUID, never used to select a cabinet or schema
     * @return the persisted public detail in the authorized cabinet
     */
    public PatientDetailResponse get(UUID patientId)
    {
        return cabinetAccess.executeRead(authorization.requireSoleAvailableCabinet(currentAccount.requireId()),
            () -> reads.execute(status -> patients.findDetail(patientId).orElseThrow(NotFound::new)));
    }

    /** Indistinguishable missing/foreign patient failure without retaining the supplied identifier. */
    static final class NotFound extends RuntimeException
    {
    }
}
