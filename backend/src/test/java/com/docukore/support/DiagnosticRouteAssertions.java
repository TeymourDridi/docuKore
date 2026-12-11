package com.docukore.support;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compare what both appenders wrote with the original event, without dumping rows into assertion messages. */
public final class DiagnosticRouteAssertions
{
    private DiagnosticRouteAssertions()
    {
    }

    public static void assertPostgresFailure(String console, Path file, String requestId, ILoggingEvent event,
        ILoggingEvent context, ILoggingEvent completion) throws Exception
    {
        assertTrue(Files.isRegularFile(file), "Dedicated diagnostic file not created");
        var original = assertInstanceOf(ThrowableProxy.class, event.getThrowableProxy()).getThrowable();
        assertTrue(original instanceof java.sql.SQLException driver && "23514".equals(driver.getSQLState()));
        var stack = new StringWriter();
        original.printStackTrace(new PrintWriter(stack));
        String expected = normalize(event.getFormattedMessage() + "\n" + stack);
        for (String text : new String[]{console, Files.readString(file)})
        {
            String output = normalize(text);
            assertTrue(output.contains("requestId=" + requestId + " " + expected),
                "Missing correlated audit event, original PostgreSQL message, or complete stack");
            assertTrue(output.contains("requestId=" + requestId + " " + normalize(context.getFormattedMessage())),
                "Missing correlated appointment write context");
            assertTrue(output.contains("requestId=" + requestId + " " + completion.getFormattedMessage()),
                "Missing observed transaction completion");
        }
    }

    private static String normalize(String text)
    {
        return text.replace("\r\n", "\n");
    }
}
