package com.docukore.cabinet.membership;

import com.docukore.platform.PlatformProperties;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import org.hibernate.Session;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Reads platform grants and writes through restricted views in a joined tenant transaction. */
@Repository
public class MembershipPermissionRepository
{
    /** JDBC access to the shared platform datasource. */
    private final JdbcTemplate jdbc;
    /** Schema-qualified selection of active grants. */
    private final String activeGrants;
    /** Schema-qualified check for any active grant. */
    private final String activeGrantExists;
    /** Single snapshot check for both independent grants needed by a non-owner. */
    private final String activeDeletionPermissions;
    /** Active memberships and their independent grants, read in a single statement. */
    private final String roster;
    /** Active member target and current Write state, rechecked after locking. */
    private final String memberWriteGrant;
    /** Deletion-only DML, with no base table write privileges. */
    private final String grantDeletion;
    /** Revokes deletion even without a current READ_WRITE grant. */
    private final String revokeDeletion;
    /** Read/Write-only DML, leaving other permission codes untouched. */
    private final String grantReadWrite;
    /** Revokes only active Read/Write grants, preserving their history. */
    private final String revokeReadWrite;

    public MembershipPermissionRepository(DataSource dataSource, PlatformProperties platform)
    {
        this.jdbc = new JdbcTemplate(dataSource);
        String schema = '"' + platform.schema() + '"';
        String table = schema + ".membership_permissions";
        this.activeGrants = "SELECT id, membership_id, permission_code, granted_at, granted_by FROM " + table
            + " WHERE membership_id = ? AND revoked_at IS NULL";
        this.activeGrantExists = "SELECT EXISTS (SELECT 1 FROM " + table
            + " WHERE membership_id = ? AND revoked_at IS NULL)";
        this.activeDeletionPermissions = """
            SELECT count(*) = 2 FROM %s WHERE membership_id = ? AND revoked_at IS NULL
                AND permission_code IN ('READ_WRITE', 'DELETE_RECORDS')
            """.formatted(table);
        this.roster = """
            SELECT m.id AS membership_id, u.full_name, m.membership_role,
                EXISTS (SELECT 1 FROM %1$s.membership_permissions p WHERE p.membership_id = m.id
                    AND p.permission_code = 'READ' AND p.revoked_at IS NULL) AS read_granted,
                EXISTS (SELECT 1 FROM %1$s.membership_permissions p WHERE p.membership_id = m.id
                    AND p.permission_code = 'READ_WRITE' AND p.revoked_at IS NULL) AS write_granted,
                EXISTS (SELECT 1 FROM %1$s.membership_permissions p WHERE p.membership_id = m.id
                    AND p.permission_code = 'DELETE_RECORDS' AND p.revoked_at IS NULL) AS deletion_granted
            FROM %1$s.cabinet_memberships m JOIN %1$s.users u ON u.id = m.user_id
            WHERE m.cabinet_id = ? AND m.status = 'ACTIVE' AND m.revoked_at IS NULL
            """.formatted(schema);
        String eligibleTarget = """
            FROM %s.cabinet_memberships m WHERE m.id = :member AND m.cabinet_id = :cabinet
                AND m.membership_role = 'MEMBER' AND m.status = 'ACTIVE' AND m.revoked_at IS NULL
            """.formatted(schema);
        String writeGrant = """
            EXISTS (SELECT 1 FROM %s
                WHERE membership_id = :member AND permission_code = 'READ_WRITE' AND revoked_at IS NULL)
            """.formatted(table);
        this.memberWriteGrant = "SELECT " + writeGrant + eligibleTarget;
        // The transaction may have started before a preceding grant committed under the same lock.
        String grant = """
            INSERT INTO %s (id, membership_id, permission_code, granted_at, granted_by)
            SELECT :id, :member, '%s', pg_catalog.statement_timestamp(), :actor
            WHERE EXISTS (SELECT 1 %s) %s
            ON CONFLICT DO NOTHING
            """;
        String revoke = """
            UPDATE %s SET revoked_at = pg_catalog.statement_timestamp()
            WHERE membership_id = :member AND revoked_at IS NULL AND EXISTS (SELECT 1 %s)
            """;
        String deletionView = schema + ".record_deletion_permissions";
        String readWriteView = schema + ".read_write_permissions";
        this.grantDeletion = grant.formatted(deletionView, "DELETE_RECORDS", eligibleTarget, "AND " + writeGrant);
        this.revokeDeletion = revoke.formatted(deletionView, eligibleTarget);
        this.grantReadWrite = grant.formatted(readWriteView, "READ_WRITE", eligibleTarget, "");
        this.revokeReadWrite = revoke.formatted(readWriteView, eligibleTarget);
    }

    public List<MembershipPermission> findActivePermissions(UUID membershipId)
    {
        return jdbc.query(activeGrants, (row, index) -> new MembershipPermission(
            row.getObject("id", UUID.class), row.getObject("membership_id", UUID.class),
            row.getString("permission_code"), row.getObject("granted_at", OffsetDateTime.class),
            row.getObject("granted_by", UUID.class)), membershipId);
    }

    public Optional<MembershipPermission> findActivePermission(UUID membershipId, String permissionCode)
    {
        return jdbc.query(activeGrants + " AND permission_code = ?", (row, index) -> new MembershipPermission(
            row.getObject("id", UUID.class), row.getObject("membership_id", UUID.class),
            row.getString("permission_code"), row.getObject("granted_at", OffsetDateTime.class),
            row.getObject("granted_by", UUID.class)), membershipId, permissionCode).stream().findFirst();
    }

    public boolean hasActivePermissions(UUID membershipId)
    {
        return Boolean.TRUE.equals(jdbc.queryForObject(activeGrantExists, Boolean.class, membershipId));
    }

    public boolean hasActiveDeletionPermissions(UUID membershipId)
    {
        return Boolean.TRUE.equals(jdbc.queryForObject(activeDeletionPermissions, Boolean.class, membershipId));
    }

    public List<TeamMember> listTeamMembers()
    {
        return jdbc.query(roster + " ORDER BY u.full_name, m.id", (row, index) -> new TeamMember(
            row.getObject("membership_id", UUID.class), row.getString("full_name"), row.getString("membership_role"),
            row.getBoolean("read_granted"), row.getBoolean("write_granted"), row.getBoolean("deletion_granted")),
            TenantContext.requireCabinetId());
    }

    public List<DeletionTarget> listDeletionTargets()
    {
        return jdbc.query(roster + " AND m.membership_role = 'MEMBER' ORDER BY u.full_name, m.id",
            (row, index) -> new DeletionTarget(row.getObject("membership_id", UUID.class), row.getString("full_name"),
                row.getBoolean("write_granted"), row.getBoolean("deletion_granted")), TenantContext.requireCabinetId());
    }

    /**
     * Serializes both permission writers without granting UPDATE on cabinet_memberships.
     *
     * @param entityManager the joined tenant persistence context
     * @param membershipId the target membership identifier
     */
    public void lockGrants(EntityManager entityManager, UUID membershipId)
    {
        String key = "cabinet-member-permissions:" + TenantContext.requireCabinetId() + ":" + membershipId;
        joinedSession(entityManager).doWork(connection ->
        {
            try (var statement = connection.prepareStatement(
                "SELECT pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(?, 0))"))
            {
                statement.setString(1, key);
                statement.execute();
            } catch (SQLException failure)
            {
                throw new PersistenceException("Permission lock failed");
            }
        });
    }

    public Optional<Boolean> findMemberWriteGrant(EntityManager entityManager, UUID membershipId)
    {
        return joinedSession(entityManager).createNativeQuery(memberWriteGrant, Boolean.class)
            .setParameter("member", membershipId).setParameter("cabinet", TenantContext.requireCabinetId())
            .uniqueResultOptional();
    }

    public boolean setDeletionGrant(EntityManager entityManager, UUID membershipId, UUID actor, boolean granted)
    {
        return setGrant(entityManager, membershipId, actor, granted, granted ? grantDeletion : revokeDeletion);
    }

    public boolean setReadWriteGrant(EntityManager entityManager, UUID membershipId, UUID actor, boolean granted)
    {
        return setGrant(entityManager, membershipId, actor, granted, granted ? grantReadWrite : revokeReadWrite);
    }

    private boolean setGrant(EntityManager entityManager, UUID membershipId, UUID actor, boolean granted, String sql)
    {
        var query = joinedSession(entityManager).createNativeMutationQuery(sql)
            .setParameter("member", membershipId).setParameter("cabinet", TenantContext.requireCabinetId());
        if (granted)
        {
            query.setParameter("id", UUID.randomUUID()).setParameter("actor", actor);
        }
        return query.executeUpdate() != 0;
    }

    private static Session joinedSession(EntityManager entityManager)
    {
        if (!entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Permission mutations require a joined tenant transaction");
        }
        return entityManager.unwrap(Session.class);
    }

    /**
     * Active membership and its three independently stored grants.
     *
     * @param membershipId the membership identifier
     * @param fullName the member's nullable display name
     * @param role the cabinet membership role
     * @param readGranted whether a separate READ grant is active
     * @param writeGranted whether a READ_WRITE grant is active
     * @param deletionGranted whether a DELETE_RECORDS grant is active
     */
    public record TeamMember(UUID membershipId, String fullName, String role, boolean readGranted,
                             boolean writeGranted, boolean deletionGranted)
    {
    }

    /**
     * Owner-visible permission state; no account identifier, staff details, or grant history.
     *
     * @param membershipId the existing cabinet membership
     * @param fullName the member's display name
     * @param canGrant whether the active member has the required READ_WRITE grant
     * @param granted whether an unrevoked deletion grant exists, even if READ_WRITE was subsequently removed
     */
    public record DeletionTarget(UUID membershipId, String fullName, boolean canGrant, boolean granted)
    {
    }
}
