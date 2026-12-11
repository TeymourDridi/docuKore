package com.docukore.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Request-thread snapshots from the internal diagnostic sink; assertion output never dumps captured rows. */
public final class AuditFailureLogCapture implements AutoCloseable
{
    /** Includes audit, tenant and business events without relying on propagation to the root console. */
    private final Logger internal = (Logger) LoggerFactory.getLogger("com.docukore.diagnostics.internal");
    /** Thread-safe snapshots retain request correlation before the request thread restores MDC. */
    private final SnapshotAppender appender = new SnapshotAppender();
    /** Failure entity is allocated by the server even when its row subsequently rolls back. */
    private static final Pattern ENTITY = Pattern.compile("\\bentityId=([0-9a-f-]{36})\\b");

    private AuditFailureLogCapture()
    {
        appender.setContext(internal.getLoggerContext());
        appender.start();
        internal.addAppender(appender);
    }

    /** @return a capture which must be closed with try-with-resources */
    public static AuditFailureLogCapture open()
    {
        return new AuditFailureLogCapture();
    }

    /**
     * Find one correlated event, checking useful fields without printing the entire message on mismatch.
     * @param requestId server-generated request correlation, null for non-request work
     * @param name fixed event name
     * @param fields required diagnostic information
     * @return captured event including its throwable and MDC
     */
    public ILoggingEvent event(String requestId, String name, String... fields)
    {
        var matches = appender.snapshot().stream()
            .filter(e -> Objects.equals(requestId, e.getMDCPropertyMap().get("requestId")))
            .filter(e -> e.getFormattedMessage().startsWith("event=" + name + " ")).toList();
        assertEquals(1, matches.size(), "Expected exactly one correlated " + name);
        var result = matches.getFirst();
        for (String field : fields)
        {
            assertTrue(result.getFormattedMessage().contains(field), () -> "Missing " + name
                + " diagnostic field: " + field.split("=", 2)[0]);
        }
        return result;
    }

    /** Counts warnings about one fictional attempt without exposing diagnostic payloads on assertion failure.
     * @param attempt journal identity
     * @return warnings or errors identifying this attempt
     */
    public long warningsForAttempt(UUID attempt)
    {
        return appender.snapshot().stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN))
            .filter(e -> e.getFormattedMessage().contains("attemptId=" + attempt)).count();
    }

    /**
     * Assert a real PostgreSQL rejection, its full original throwable and the subsequent completion callback.
     * @param requestId server correlation
     * @param state PostgreSQL SQLSTATE
     * @param fields expected context for this particular failure
     * @return server-allocated ID of the rejected subject, for correlation with other stages
     */
    public UUID assertRolledBack(String requestId, String state, String... fields)
    {
        var failure = event(requestId, "AUDIT_INSERT_FAILED", fields);
        assertEquals(Level.ERROR, failure.getLevel());
        String message = failure.getFormattedMessage();
        assertTrue(message.contains("sqlState=" + state) && message.contains("vendorCode=0"));
        assertTrue(message.contains("rollbackOnly=true") && message.contains("transactionActive=true"));
        assertTrue(message.contains("INSERT INTO") && message.contains("audit_logs"));
        var original = failure.getThrowableProxy();
        while (original != null && !"org.postgresql.util.PSQLException".equals(original.getClassName()))
        {
            original = original.getCause();
        }
        assertNotNull(original, "Expected the original PostgreSQL exception on the diagnostic");
        assertTrue(original.getStackTraceElementProxyArray().length > 0);
        assertTrue(original.getMessage() != null && !original.getMessage().isBlank());
        var entity = ENTITY.matcher(message);
        assertTrue(entity.find(), "Audit failure must identify the uncommitted entity");
        UUID entityId = UUID.fromString(entity.group(1));
        event(requestId, "AUDIT_TRANSACTION_COMPLETED", "outcome=ROLLED_BACK", "entityId=" + entityId);
        return entityId;
    }

    @Override
    public void close()
    {
        internal.detachAppender(appender);
        appender.stop();
    }

    /** Snapshot event state while still on the request thread and synchronize cross-thread reads. */
    private static final class SnapshotAppender extends ListAppender<ILoggingEvent>
    {
        @Override
        protected synchronized void append(ILoggingEvent event)
        {
            event.prepareForDeferredProcessing();
            super.append(event);
        }

        /** @return a stable copy of the captured events */
        private synchronized List<ILoggingEvent> snapshot()
        {
            return List.copyOf(list);
        }
    }
}
