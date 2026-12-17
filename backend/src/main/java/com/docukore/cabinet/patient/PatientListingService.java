package com.docukore.cabinet.patient;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reads only a bounded directory page inside an authorized cabinet snapshot. */
@Service
public class PatientListingService
{
    /** Centralized server-side cabinet selection and authorization. */
    private final CabinetAuthorizationService authorization;
    /** Existing READ permission and trusted tenant gateway. */
    private final AuthorizedCabinetAccessWithPermissions cabinetAccess;
    /** Authenticated account, never accepted as request input. */
    private final CurrentAccount currentAccount;
    /** Existing patient repository with directory queries. */
    private final PatientRepository patients;
    /** Read-only snapshot opened only after cabinet authorization. */
    private final TransactionTemplate reads;

    public PatientListingService(CabinetAuthorizationService authorization,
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
     * Validate pagination, reuse sole-cabinet discovery and authorize READ before persistence.
     *
     * @param page the zero-based requested page
     * @param size the requested page size, from 1 through 100
     * @param search the optional literal search text
     * @return the cabinet's matching directory page and exact totals
     */
    public PatientPageResponse list(int page, int size, String search)
    {
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE)
        {
            throw new InvalidQuery();
        }
        String term = search == null ? "" : search.strip();
        if (term.length() > 512)
        {
            throw new InvalidQuery();
        }
        return cabinetAccess.executeRead(authorization.requireSoleAvailableCabinet(currentAccount.requireId()),
            () -> reads.execute(status -> patients.findPage(page, size, term)));
    }

    /** Safe pagination/search failure without retaining or echoing the supplied query. */
    static final class InvalidQuery extends RuntimeException
    {
    }
}
