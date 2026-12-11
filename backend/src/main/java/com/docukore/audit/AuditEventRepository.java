package com.docukore.audit;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.SQLException;

/** Append-only audit persistence using the existing tenant transaction-bound entity manager. */
@Repository
public class AuditEventRepository
{
    /** Factory used to obtain the existing tenant transaction-bound entity manager. */
    private final EntityManagerFactory entityManagers;

    public AuditEventRepository(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    /**
     * Insert, never merge, an audit event and expose mandatory persistence failures immediately.
     * @param event the validated event
     * @return the inserted event
     */
    public AuditEvent save(AuditEvent event)
    {
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        if (entityManager == null || !entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Audit persistence requires a tenant transaction");
        }
        var cabinet = TenantContext.requireCabinetId();
        Session session = entityManager.unwrap(Session.class);
        if (!cabinet.equals(event.cabinetId()) || !cabinet.equals(session.getTenantIdentifierValue()))
        {
            throw new IllegalStateException("Audit persistence tenant differs from trusted context");
        }
        String schema = TenantContext.getSchemaName();
        String sql = "INSERT INTO \"" + schema + "\".audit_logs "
            + "(id, cabinet_id, entity_type, entity_id, operation, user_id, user_role, timestamp, ip_address, "
            + "user_agent, changed_fields, previous_values, new_values, metadata) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, cast(? as inet), ?, cast(? as jsonb), cast(? as jsonb), "
            + "cast(? as jsonb), cast(? as jsonb))";
        session.doWork(connection ->
        {
            String stage = "PREPARE";
            int inserted;
            try (PreparedStatement statement = connection.prepareStatement(sql))
            {
                stage = "BIND";
                Object[] values = {event.id(), cabinet, event.entityType(), event.entityId(), event.operation(),
                                   event.userId(), event.userRole(), event.timestamp(), event.ipAddress(),
                                   event.userAgent(), event.changedFields(), event.previousValues(),
                                   event.newValues(), event.metadata()};
                for (int index = 0; index < values.length; index++)
                {
                    statement.setObject(index + 1, values[index]);
                }
                stage = "EXECUTE";
                inserted = statement.executeUpdate();
                stage = "CLOSE";
            } catch (SQLException failure)
            {
                // Preserve the driver object before Hibernate can translate and independently log the same error.
                throw AuditInsertDiagnostics.rejected(session, event, schema, sql, stage, "JDBC failure", failure);
            }
            if (inserted != 1)
            {
                throw AuditInsertDiagnostics.rejected(session, event, schema, sql, "ROW_COUNT",
                    "expected=1 actual=" + inserted, null);
            }
        });
        return event;
    }
}
