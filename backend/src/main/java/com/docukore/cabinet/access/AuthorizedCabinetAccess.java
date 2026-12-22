package com.docukore.cabinet.access;

import com.docukore.cabinet.membership.CabinetMembershipRepository;
import com.docukore.identity.CurrentAccount;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.tenant.CabinetTenantAccess;
import com.docukore.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;
import java.util.function.Supplier;

/** Cabinet association only; operation permissions and entitlements remain separate. */
@Component
public final class AuthorizedCabinetAccess
{

    /**
     * Logger for this class.
     */
    private static final Logger LOG = LoggerFactory.getLogger(AuthorizedCabinetAccess.class);

    /** Trusted access details never go to the class logger. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("access");

    /** Current account provider. */
    private final CurrentAccount currentAccount;

    /** Repository for cabinet membership checks. */
    private final CabinetMembershipRepository memberships;

    /** Tenant access manager. */
    private final CabinetTenantAccess tenantAccess;

    public AuthorizedCabinetAccess(CurrentAccount currentAccount, CabinetMembershipRepository memberships,
            CabinetTenantAccess tenantAccess)
    {
        this.currentAccount = currentAccount;
        this.memberships = memberships;
        this.tenantAccess = tenantAccess;
    }

    /**
     * Execute a cabinet-scoped operation with tenant context and authorization.
     *
     * @param cabinetId the cabinet UUID to authorize and open tenant context for
     * @param operation the operation to execute within the authorized tenant context
     * @param <T>       the result type of the operation
     * @return the result of the operation
     * @throws IllegalStateException     if tenant context is already present or a transaction is active
     * @throws IllegalArgumentException  if cabinetId or operation is null
     * @throws AccessDeniedException     if the current user has no active membership in the cabinet
     */
    public <T> T execute(UUID cabinetId, Supplier<T> operation)
    {
        if (TenantContext.isPresent() || TransactionSynchronizationManager.isActualTransactionActive())
        {
            INTERNAL.error("event=CABINET_ACCESS_REJECTED stage=PRECONDITION contextPresent={} transactionActive={}",
                TenantContext.isPresent(), TransactionSynchronizationManager.isActualTransactionActive());
            throw new IllegalStateException("Authorize cabinet before starting tenant persistence");
        }
        if (cabinetId == null || cabinetId.equals(new UUID(0, 0)) || operation == null)
        {
            String reason = cabinetId == null ? "MISSING_CABINET"
                : cabinetId.equals(new UUID(0, 0)) ? "INVALID_CABINET" : "MISSING_OPERATION";
            INTERNAL.warn("event=CABINET_ACCESS_REJECTED stage=INPUT reason={}", reason);
            throw new IllegalArgumentException("A valid cabinet UUID and operation are required");
        }
        UUID actor = requireActor();
        boolean member;
        try
        {
            member = memberships.hasActiveMembership(cabinetId, actor);
        } catch (DataAccessException failure)
        {
            INTERNAL.error("event=CABINET_ACCESS_FAILED stage=MEMBERSHIP reason=DATABASE actorId={} exceptionClass={}",
                actor, failure.getClass().getName());
            throw failure;
        }
        if (!member)
        {
            // The candidate has not been authorized. Do not label it as a tenant or look up its schema.
            INTERNAL.warn("event=CABINET_ACCESS_DENIED stage=MEMBERSHIP actorId={}", actor);
            LOG.warn("event=CABINET_ACCESS_DENIED stage=MEMBERSHIP");
            throw new AccessDeniedException("Cabinet access is denied");
        }

        try (var ignored = tenantAccess.open(cabinetId))
        {
            String schema = TenantContext.getSchemaName();
            try
            {
                return operation.get();
            } catch (AccessDeniedException failure)
            {
                // A downstream authorization failure may carry document/provider detail. Never render that exception.
                INTERNAL.warn("event=CABINET_OPERATION_DENIED stage=DOWNSTREAM actorId={} cabinetId={} schema={}",
                    actor, cabinetId, schema);
                throw failure;
            }
        }
    }

    private UUID requireActor()
    {
        try
        {
            return currentAccount.requireId();
        } catch (AuthenticationException failure)
        {
            INTERNAL.warn("event=CABINET_ACCESS_REJECTED stage=ACTOR reason=AUTHENTICATION_REQUIRED");
            throw failure;
        } catch (DataAccessException failure)
        {
            INTERNAL.error("event=CABINET_ACCESS_FAILED stage=ACTOR reason=DATABASE exceptionClass={}",
                failure.getClass().getName());
            throw failure;
        }
    }
}