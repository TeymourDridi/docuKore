package com.docukore.infrastructure.diagnostics;

import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Keep explicit credential assignments out of rendered messages and exception trees, not the rest of the trace. */
public final class DiagnosticEncoder extends PatternLayoutEncoder
{
    /** Credential and HTTP auth fields can occur in driver messages, including a suppressed exception. */
    private static final Pattern CREDENTIAL = Pattern.compile("(?im)(\\b(?:password|passwd|pwd|secret|"
        + "client[_-]?secret|"
        + "(?:access|refresh|id|session|csrf|xsrf)[_-]?token|token|(?:api|secret|access)[_-]?key(?:[_-]?id)?|"
        + "session(?:id)?|authorization|proxy-authorization|cookie|set-cookie)\\b[\\\"']?\\h*[:=]\\h*)[^\\r\\n]+"
        + "|\\b(?:Bearer|Basic)\\h+[A-Za-z0-9._~+/=-]+");
    /** URL userinfo can occur in nested network exceptions, even without an explicit password field. */
    private static final Pattern USER_INFO = Pattern.compile("(://)[^\\s/?#@]+:[^\\s/?#@]*@");

    @Override
    public byte[] encode(ILoggingEvent event)
    {
        String text = getLayout().doLayout(event);
        return withoutCredentials(text).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Protect explicit credentials in both diagnostic appenders and authorized fictional-data HTTP traces.
     * @param text diagnostic text, already classified for the destination
     * @return text with credential assignments removed
     */
    public static String withoutCredentials(String text)
    {
        return USER_INFO.matcher(CREDENTIAL.matcher(text).replaceAll("$1[credential omitted]"))
            .replaceAll("$1[credential omitted]@");
    }
}
