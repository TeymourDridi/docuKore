package com.docukore.audit;

import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.SQLException;

/** Append-only audit persistence using the existing tenant transaction-bound entity manager. */
@Repository
public class AuditEventRepository
{
    /** Fixed, value-free diagnostic owner; raw provider failures never reach this logger. */
    private static final Logger LOG = LoggerFactory.getLogger(AuditEventRepository.class);

    /** Factory used to obtain the existing tenant transaction-bound entity manager. */
    private final EntityManagerFactory entityManagers;

    public AuditEventRepository(EntityManagerFactory entityManagers)
    {
        this.entityManagers = entityManagers;
    }

    /**
     * Insert, never merge, an audit event and expose mandatory persistence failures immediately.
     *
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
        // The context already validates this trusted identifier; values remain separately parameterized.
        String sql = "INSERT INTO \"" + TenantContext.getSchemaName() + "\".audit_logs "
            + "(id, cabinet_id, entity_type, entity_id, operation, user_id, user_role, timestamp, ip_address, "
            + "user_agent, changed_fields, previous_values, new_values, metadata) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, cast(? as inet), ?, cast(? as jsonb), cast(? as jsonb), "
            + "cast(? as jsonb), cast(? as jsonb))";
        session.doWork(connection ->
        {
            int inserted;
            try
            {
                PreparedStatement statement = connection.prepareStatement(sql);
                Throwable primary = null;
                try
                {
                    Object[] values = {event.id(), cabinet, event.entityType(), event.entityId(), event.operation(),
                                       event.userId(), event.userRole(), event.timestamp(), event.ipAddress(),
                                       event.userAgent(), event.changedFields(), event.previousValues(),
                                       event.newValues(), event.metadata()};
                    for (int index = 0; index < values.length; index++)
                    {
                        statement.setObject(index + 1, values[index]);
                    }
                    inserted = statement.executeUpdate();
                } catch (SQLException | RuntimeException | Error failure)
                {
                    primary = failure;
                    throw failure;
                } finally
                {
                    try
                    {
                        statement.close();
                    } catch (SQLException closeFailure)
                    {
                        // Never attach raw close diagnostics to an unexpected non-SQL primary.
                        if (primary == null)
                        {
                            throw closeFailure;
                        }
                        if (!(primary instanceof SQLException))
                        {
                            rejected(classify(closeFailure));
                        }
                    }
                }
            } catch (SQLException failure)
            {
                // Catch inside JDBC work, before Hibernate can render the driver's rejected row or SQL details.
                throw rejected(classify(failure));
            }
            if (inserted != 1)
            {
                throw rejected(FailureCategory.ROW_COUNT);
            }
        });
        return event;
    }

    /**
     * Map only structured SQLSTATE values to bounded categories; never inspect provider message text.
     *
     * @param failure raw statement failure which is discarded at this boundary
     * @return fixed operational category
     */
    private static FailureCategory classify(SQLException failure)
    {
        String state = failure.getSQLState();
        if ("23505".equals(state))
        {
            return FailureCategory.DUPLICATE;
        }
        if (state != null && state.startsWith("22"))
        {
            return FailureCategory.INVALID_INPUT;
        }
        if (state != null && state.startsWith("23"))
        {
            return FailureCategory.CONSTRAINT;
        }
        if (state != null && (state.startsWith("08") || state.startsWith("40")
            || state.startsWith("53") || state.startsWith("57") || state.startsWith("58")))
        {
            return FailureCategory.UNAVAILABLE;
        }
        return FailureCategory.OTHER;
    }

    /**
     * Emit exactly one fixed diagnostic, preserving correlation already supplied through MDC.
     *
     * @param category allowlisted failure category
     * @return cause-free persistence exception retaining existing HTTP mappings and rollback behavior
     */
    private static DataAccessException rejected(FailureCategory category)
    {
        LOG.error("event=AUDIT_INSERT_FAILED failure={}", category.name());
        return new AuditInsertFailure(category);
    }

    /** Only these fixed tokens may leave the audit statement failure boundary. */
    private enum FailureCategory
    {
        /** Invalid persisted representation, including malformed inet or JSON input. */
        INVALID_INPUT,
        /** An existing immutable audit identity cannot be replaced. */
        DUPLICATE,
        /** A required database integrity rule rejected the insert. */
        CONSTRAINT,
        /** Connection, retryable transaction or resource/storage failure. */
        UNAVAILABLE,
        /** Driver failure outside the explicit allowlist, including absent SQLSTATE. */
        OTHER,
        /** The statement did not insert exactly one immutable event. */
        ROW_COUNT
    }

    /** Deliberately retains neither the driver cause nor any dynamic database diagnostic. */
    private static final class AuditInsertFailure extends DataAccessException
    {
        private AuditInsertFailure(FailureCategory category)
        {
            super("Audit persistence failed: " + category.name());
        }
    }
}
