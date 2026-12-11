package com.docukore.tenant;

import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import com.docukore.cabinet.access.AccessDeniedException;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.access.Permission;
import com.docukore.identity.CurrentAccount;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;

/**
 * Cabinet access with granular permission enforcement.
 *
 * Extends the base AuthorizedCabinetAccess with per-operation permission checks.
 * Verifies that the current user has the required permission level before executing
 * operations within a cabinet context.
 *
 * Authorization flow:
 * 1. Resolve the authenticated user from SecurityContext
 * 2. Query the user's active membership in the cabinet
 * 3. Query the user's active permissions for that membership
 * 4. Check if the required permission level is satisfied
 * 5. If authorized, open tenant context and execute operation
 * 6. If not authorized, throw AccessDeniedException (not Spring's)
 *
 * Tenant isolation is mandatory: permission enforcement respects tenant boundaries.
 */
@Component
public class AuthorizedCabinetAccessWithPermissions
{

    /** Private access decisions carry the authenticated actor, never a client-selected schema. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("access");

    /** Opens the authorized cabinet's isolated tenant context. */
    private final AuthorizedCabinetAccess baseAccess;

    /** Enforces the required cabinet permission level. */
    private final CabinetAuthorizationService authorizationService;

    /** Resolves the authenticated account. */
    private final CurrentAccount currentAccount;

    /** Fails closed when the cabinet schema does not support deletion. */
    private final TenantDeletionReadiness deletionReadiness;

    public AuthorizedCabinetAccessWithPermissions(AuthorizedCabinetAccess baseAccess,
            CabinetAuthorizationService authorizationService, CurrentAccount currentAccount,
            TenantDeletionReadiness deletionReadiness)
    {
        this.baseAccess = baseAccess;
        this.authorizationService = authorizationService;
        this.currentAccount = currentAccount;
        this.deletionReadiness = deletionReadiness;
    }

    /**
     * Execute an operation within a cabinet context with permission verification.
     *
     * - Resolves the authenticated user
     * - Verifies active membership in the cabinet
     * - Checks the required permission level
     * - Opens tenant context (tenant isolation enforced by baseAccess)
     * - Executes the operation
     *
     * @param cabinetId the cabinet UUID
     * @param requiredPermission the minimum permission level required
     * @param operation the operation to execute
     * @param <T> the result type
     * @return the operation's result
     * @throws com.docukore.cabinet.access.AccessDeniedException if permission check fails
     * @throws IllegalStateException if tenant context is already present
     */
    public <T> T execute(UUID cabinetId, Permission requiredPermission, Supplier<T> operation)
    {
        UUID userId = currentAccount.requireId();

        String stage = "PERMISSION_CHECK";
        try
        {
            if (!authorizationService.hasPermission(cabinetId, userId, requiredPermission))
            {
                stage = "DENIAL_DETAIL";
                Permission actual = authorizationService.resolvePermission(cabinetId, userId);
                INTERNAL.warn("event=CABINET_PERMISSION_DENIED stage=PERMISSION actorId={} required={} actual={}",
                    userId, requiredPermission, actual);
                throw new AccessDeniedException("User has " + actual + " but requires "
                    + requiredPermission + " in cabinet");
            }
        } catch (DataAccessException failure)
        {
            INTERNAL.error("event=CABINET_PERMISSION_FAILED stage={} reason=DATABASE actorId={} required={}",
                stage, userId, requiredPermission, failure);
            throw failure;
        }

        // Execute within tenant context (baseAccess handles cabinet association + isolation)
        return baseAccess.execute(cabinetId, operation);
    }

    /**
     * Execute a READ operation (minimum READ permission required).
     *
     * @param cabinetId the cabinet UUID
     * @param operation the operation to execute
     * @param <T> the result type
     * @return the operation's result
     */
    public <T> T executeRead(UUID cabinetId, Supplier<T> operation)
    {
        return execute(cabinetId, Permission.READ, operation);
    }

    /**
     * Execute a WRITE operation (minimum READ_WRITE permission required).
     *
     * @param cabinetId the cabinet UUID
     * @param operation the operation to execute
     * @param <T> the result type
     * @return the operation's result
     */
    public <T> T executeWrite(UUID cabinetId, Supplier<T> operation)
    {
        return execute(cabinetId, Permission.READ_WRITE, operation);
    }

    /**
     * Authorize deletion in the sole available cabinet, then check readiness under its trusted tenant context.
     *
     * @param cabinetId the cabinet resolved by the backend
     * @param operation the authorized operation
     * @param <T> the result type
     * @return the operation's result
     */
    public <T> T executeDelete(UUID cabinetId, Supplier<T> operation)
    {
        requireDeletionAuthority(cabinetId);
        return baseAccess.execute(cabinetId, () ->
        {
            deletionReadiness.requireReady();
            return operation.get();
        });
    }

    /**
     * Recheck fresh deletion authority and schema readiness after locking the record in the existing tenant.
     *
     * @param cabinetId the cabinet resolved by the backend
     */
    public void requireDelete(UUID cabinetId)
    {
        try
        {
            TenantContext.requireMatches(cabinetId);
        } catch (IllegalStateException failure)
        {
            boolean bound = TenantContext.isPresent();
            INTERNAL.warn("event=CABINET_PERMISSION_FAILED stage=DELETE_BINDING cabinetId={} schema={}",
                bound ? TenantContext.requireCabinetId() : null, bound ? TenantContext.getSchemaName() : null);
            throw failure;
        }
        requireDeletionAuthority(cabinetId);
        deletionReadiness.requireReady();
    }

    private void requireDeletionAuthority(UUID cabinetId)
    {
        UUID actor = currentAccount.requireId();
        UUID selected = authorizationService.requireSoleAvailableCabinet(actor);
        if (!selected.equals(cabinetId))
        {
            INTERNAL.warn("event=CABINET_PERMISSION_DENIED stage=DELETE_SELECTION reason=CABINET_MISMATCH "
                + "actorId={} cabinetId={}", actor, selected);
            throw new AccessDeniedException("Record deletion is denied");
        }
        if (!authorizationService.deletionCapabilities(cabinetId, actor).canDeleteRecords())
        {
            INTERNAL.warn("event=CABINET_PERMISSION_DENIED stage=DELETE_CAPABILITY actorId={} cabinetId={}",
                actor, selected);
            throw new AccessDeniedException("Record deletion is denied");
        }
    }
}
