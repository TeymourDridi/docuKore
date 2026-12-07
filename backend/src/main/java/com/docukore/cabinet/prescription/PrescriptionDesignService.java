package com.docukore.cabinet.prescription;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Executes prescription design operations only for an active owner in the resolved cabinet. */
@Service
public class PrescriptionDesignService
{
    /** Current account, including the display name used to seed a new design. */
    private final CurrentAccount currentAccount;
    /** Shared resolver and active-owner check. */
    private final CabinetAuthorizationService authorization;
    /** Trusted cabinet-to-schema gateway. */
    private final AuthorizedCabinetAccess cabinetAccess;
    /** Account-scoped tenant persistence. */
    private final PrescriptionDesignRepository designs;
    /** Shared read snapshot for consultation pair validation and the design lookup. */
    private final TransactionTemplate reads;
    /** Transaction opened after authorization and before an upsert. */
    private final TransactionTemplate writes;

    public PrescriptionDesignService(CurrentAccount currentAccount, CabinetAuthorizationService authorization,
        AuthorizedCabinetAccess cabinetAccess, PrescriptionDesignRepository designs,
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.currentAccount = currentAccount;
        this.authorization = authorization;
        this.cabinetAccess = cabinetAccess;
        this.designs = designs;
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.writes = new TransactionTemplate(transactionManager);
    }

    ScopedDesign getDesign()
    {
        var owner = requireOwner();
        var design = cabinetAccess.execute(owner.cabinet(), () -> reads.execute(status ->
            context(owner.actor(), designs.find(owner.actor().id()))));
        return new ScopedDesign(owner.token(), design);
    }

    PrescriptionDesignContext saveDesign(InputStream body, String expectedContext)
    {
        requireOwner().requireToken(expectedContext);
        PrescriptionLayout layout = PrescriptionLayout.read(body);
        // A client upload can be slow. Resolve ownership and cabinet again before tenant work.
        var owner = requireOwner();
        owner.requireToken(expectedContext);
        return cabinetAccess.execute(owner.cabinet(), () -> writes.execute(status ->
        {
            designs.save(owner.actor().id(), layout);
            return context(owner.actor(), layout);
        }));
    }

    /**
     * Authorize the doctor before checking the saved encounter, and share one trusted tenant read scope.
     *
     * @param requireEncounterAndAudit consultation-side patient/pair check and mandatory value-free VIEW audit
     * @return only the doctor's design context once the encounter check and audit succeed
     */
    public PrescriptionDesignContext consultationContext(Runnable requireEncounterAndAudit)
    {
        var owner = requireOwner();
        return cabinetAccess.execute(owner.cabinet(), () -> reads.execute(status ->
        {
            requireEncounterAndAudit.run();
            return context(owner.actor(), designs.find(owner.actor().id()));
        }));
    }

    private Owner requireOwner()
    {
        var actor = currentAccount.requireProfile();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor.id());
        if (!authorization.isOwner(cabinet, actor.id()))
        {
            throw new AccessDeniedException("Prescriptions require active cabinet ownership");
        }
        return new Owner(actor, cabinet);
    }

    /**
     * Resolved owner and cabinet for a single operation.
     *
     * @param actor authenticated doctor
     * @param cabinet server-resolved cabinet
     */
    private record Owner(CurrentAccount.Profile actor, UUID cabinet)
    {
        String token()
        {
            String scope = "prescription-design:" + actor.id() + ":" + cabinet;
            return UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8)).toString();
        }

        void requireToken(String expected)
        {
            // A stale-editor check only; the supplied value never selects or authorizes a cabinet.
            if (!token().equals(expected))
            {
                throw new ContextChanged();
            }
        }
    }

    /**
     * The GET result with the context precondition kept outside the JSON body.
     *
     * @param token cabinet and account binding for subsequent saves
     * @param design design and display name returned to the doctor
     */
    record ScopedDesign(String token, PrescriptionDesignContext design)
    {
    }

    /** The request did not come from an editor opened in the current scope. */
    static final class ContextChanged extends RuntimeException
    {
    }

    private static PrescriptionDesignContext context(CurrentAccount.Profile actor, PrescriptionLayout layout)
    {
        String fullName = actor.fullName();
        return new PrescriptionDesignContext(layout, fullName == null || fullName.isBlank() ? null : fullName);
    }
}
