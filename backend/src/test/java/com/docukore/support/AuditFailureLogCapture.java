package com.docukore.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Scoped diagnostic capture which never includes captured content in assertion failure output. */
public final class AuditFailureLogCapture implements AutoCloseable
{
    /** Class-local production diagnostic owner. */
    private static final String REPOSITORY = "com.docukore.audit.AuditEventRepository";
    /** Root capture includes provider and propagated application paths without changing logger levels. */
    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    /** Thread-safe snapshots retain request correlation before the request thread restores MDC. */
    private final SnapshotAppender appender = new SnapshotAppender();

    private AuditFailureLogCapture()
    {
        appender.setContext(root.getLoggerContext());
        appender.start();
        root.addAppender(appender);
    }

    /** @return a capture which must be closed with try-with-resources */
    public static AuditFailureLogCapture open()
    {
        return new AuditFailureLogCapture();
    }

    /**
     * Verify fixed audit diagnostics and absence of confidential values without printing captured data.
     *
     * @param category expected allowlisted failure category
     * @param requestId expected opaque server correlation, or null when absent
     * @param forbidden synthetic values which must not occur anywhere in diagnostics
     */
    public void assertSafe(String category, String requestId, String... forbidden)
    {
        List<ILoggingEvent> events = appender.snapshot();
        List<ILoggingEvent> failures = events.stream()
            .filter(event -> REPOSITORY.equals(event.getLoggerName())).toList();
        assertEquals(1, failures.size(), "Exactly one audit failure diagnostic is required");
        ILoggingEvent failure = failures.getFirst();
        assertTrue(failure.getLevel() == Level.ERROR, "Audit failure must be actionable ERROR");
        assertTrue(("event=AUDIT_INSERT_FAILED failure=" + category).equals(failure.getFormattedMessage()),
            "Audit failure must contain only a fixed event and allowlisted category");
        assertTrue(java.util.Objects.equals(requestId, failure.getMDCPropertyMap().get("requestId")),
            "Audit diagnostic must retain the current request correlation");
        for (ILoggingEvent event : events)
        {
            assertTrue(event.getThrowableProxy() == null, "Captured diagnostics must not attach a throwable");
            String message = event.getFormattedMessage();
            String lower = message.toLowerCase(Locale.ROOT);
            for (String marker : List.of("failing row contains", "sqlstate", "insert into", "select ",
                "constraint \"", "org.postgresql", "synthetic-secret", "bind parameter"))
            {
                assertFalse(lower.contains(marker), "Captured diagnostics contain a forbidden database marker");
            }
            for (String value : forbidden)
            {
                if (value != null && !value.isEmpty())
                {
                    assertFalse(message.contains(value), "Captured diagnostics contain a forbidden synthetic value");
                    Object[] arguments = event.getArgumentArray();
                    if (arguments != null)
                    {
                        for (Object argument : arguments)
                        {
                            assertFalse(String.valueOf(argument).contains(value),
                                "Captured diagnostic arguments contain a forbidden synthetic value");
                        }
                    }
                }
            }
            assertFalse(event.getLoggerName().startsWith("org.hibernate.orm.jdbc.error"),
                "Audit rejection must be intercepted before Hibernate JDBC error logging");
        }
    }

    @Override
    public void close()
    {
        root.detachAppender(appender);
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
