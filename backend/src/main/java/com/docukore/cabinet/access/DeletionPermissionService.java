package com.docukore.cabinet.access;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService.DeletionCapabilities;
import com.docukore.cabinet.membership.MembershipPermissionRepository;
import com.docukore.cabinet.membership.MembershipPermissionRepository.DeletionTarget;
import com.docukore.cabinet.membership.MembershipPermissionRepository.TeamMember;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccess;
import com.docukore.tenant.TenantContext;
import com.docukore.tenant.TenantDeletionReadiness;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Owner roster and coordinated management of the independent Write and deletion grants. */
@Service
public class DeletionPermissionService
{
    /** Fresh authenticated account on each request. */
    private final CurrentAccount currentAccount;
    /** Sole-cabinet discovery and active membership authorization. */
    private final CabinetAuthorizationService authorization;
    /** Opens the trusted tenant scope before starting a transaction. */
    private final AuthorizedCabinetAccess access;
    /** Clinical deletion catalog checks under the trusted tenant scope. */
    private final TenantDeletionReadiness readiness;
    /** Independent platform grant-view checks. */
    private final PermissionManagementReadiness management;
    /** Least-privilege access to grants and their target membership state. */
    private final MembershipPermissionRepository permissions;
    /** Required audit record for an effective change. */
    private final AuditService audit;
    /** Entity manager factory for the joined tenant persistence connection. */
    private final EntityManagerFactory entityManagers;
    /** Single transaction for the schema-qualified platform grant write and tenant audit. */
    private final TransactionTemplate writes;

    public DeletionPermissionService(CurrentAccount currentAccount, CabinetAuthorizationService authorization,
        AuthorizedCabinetAccess access, TenantDeletionReadiness readiness, PermissionManagementReadiness management,
        MembershipPermissionRepository permissions, AuditService audit, EntityManagerFactory entityManagers,
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.currentAccount = currentAccount;
        this.authorization = authorization;
        this.access = access;
        this.readiness = readiness;
        this.management = management;
        this.permissions = permissions;
        this.audit = audit;
        this.entityManagers = entityManagers;
        this.writes = new TransactionTemplate(transactionManager);
        this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public DeletionCapabilities capabilities()
    {
        UUID actor = currentAccount.requireId();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        var capabilities = authorization.deletionCapabilities(cabinet, actor);
        if (!capabilities.canDeleteRecords())
        {
            return capabilities;
        }
        return access.execute(cabinet, () ->
        {
            boolean clinicalReady = readiness.isReady();
            return new DeletionCapabilities(clinicalReady,
                clinicalReady && capabilities.canManageDeletionPermission() && management.isDeletePermissionReady());
        });
    }

    public List<DeletionTarget> list()
    {
        return executeAsOwner(() ->
        {
            if (!readiness.isReady() || !management.isDeletePermissionReady())
            {
                throw new TenantDeletionReadiness.Unavailable();
            }
            return permissions.listDeletionTargets();
        });
    }

    public List<TeamAccessMember> listTeamMembers()
    {
        return executeAsOwner(() ->
        {
            boolean clinicalReady = readiness.isReady();
            boolean writeReady = management.isWritePermissionReady();
            boolean deletionReady = clinicalReady && management.isDeletePermissionReady();
            return permissions.listTeamMembers().stream()
                .map(member -> toRosterEntry(member, clinicalReady, writeReady, deletionReady)).toList();
        });
    }

    public void setGrant(UUID membershipId, boolean granted)
    {
        changeGrant(membershipId, granted, true);
    }

    public void setReadWriteGrant(UUID membershipId, boolean granted)
    {
        changeGrant(membershipId, granted, false);
    }

    private void changeGrant(UUID membershipId, boolean granted, boolean deletion)
    {
        executeAsOwner(() ->
        {
            writes.executeWithoutResult(status -> persistGrant(membershipId, granted, deletion));
            return null;
        });
    }

    private <T> T executeAsOwner(Supplier<T> operation)
    {
        UUID actor = currentAccount.requireId();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        requireOwner(cabinet, actor);
        return access.execute(cabinet, operation);
    }

    private void persistGrant(UUID membershipId, boolean granted, boolean deletion)
    {
        UUID cabinet = TenantContext.requireCabinetId();
        EntityManager manager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (manager == null || !manager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Permission grants require a tenant transaction");
        }
        permissions.lockGrants(manager, membershipId);
        UUID actor = currentAccount.requireId();
        if (!authorization.requireSoleAvailableCabinet(actor).equals(cabinet))
        {
            throw new AccessDeniedException("Cabinet access is denied");
        }
        requireOwner(cabinet, actor);
        requireManagementReady(manager, deletion);
        requireEligibleTarget(manager, membershipId, deletion && granted);
        boolean changed = deletion ? permissions.setDeletionGrant(manager, membershipId, actor, granted)
            : permissions.setReadWriteGrant(manager, membershipId, actor, granted);
        if (changed)
        {
            audit.recordEvent(cabinet, "membership", membershipId, "UPDATE", null);
        } else
        {
            // A no-op is valid only while the target still qualifies for the requested action.
            requireEligibleTarget(manager, membershipId, deletion && granted);
        }
    }

    private void requireManagementReady(EntityManager manager, boolean deletion)
    {
        if (deletion && (!readiness.isReady() || !management.isDeletePermissionReady(manager)))
        {
            throw new TenantDeletionReadiness.Unavailable();
        }
        if (!deletion && !management.isWritePermissionReady(manager))
        {
            throw new ReadWriteManagementUnavailable();
        }
    }

    private void requireEligibleTarget(EntityManager manager, UUID membershipId, boolean requiresWriteGrant)
    {
        boolean writeGranted = permissions.findMemberWriteGrant(manager, membershipId)
            .orElseThrow(MembershipNotFound::new);
        if (requiresWriteGrant && !writeGranted)
        {
            throw new NotGrantable();
        }
    }

    private static TeamAccessMember toRosterEntry(TeamMember member, boolean clinicalReady, boolean writeReady,
        boolean deletionReady)
    {
        boolean owner = "OWNER".equals(member.role());
        boolean write = owner || member.writeGranted();
        Permission effective = write ? Permission.READ_WRITE : member.readGranted() ? Permission.READ : Permission.NONE;
        boolean deletionGranted = member.deletionGranted();
        String name = member.fullName();
        return new TeamAccessMember(member.membershipId(), member.membershipId().toString(),
            name == null || name.isBlank() ? null : name, member.role(), effective, deletionGranted,
            clinicalReady && (owner || write && deletionGranted), writeReady && !owner && !write,
            writeReady && !owner && write, deletionReady && !owner && write && !deletionGranted,
            deletionReady && !owner && deletionGranted, writeReady, deletionReady);
    }

    private void requireOwner(UUID cabinet, UUID actor)
    {
        if (!authorization.isOwner(cabinet, actor))
        {
            throw new AccessDeniedException("Only owners may manage cabinet permissions");
        }
    }

    /** Unknown, foreign, inactive and owner targets intentionally share the same response. */
    static final class MembershipNotFound extends RuntimeException
    {
    }

    /** An active member without READ_WRITE cannot receive a deletion grant. */
    static final class NotGrantable extends RuntimeException
    {
    }

    /** The runtime role cannot manage grants through the Read/Write view. */
    static final class ReadWriteManagementUnavailable extends RuntimeException
    {
    }
}
