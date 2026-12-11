package com.docukore.infrastructure.diagnostics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Feature diagnostics share a logger hierarchy with explicitly configured destinations. */
public final class PrivateDiagnostics
{
    private PrivateDiagnostics()
    {
    }

    public static Logger logger(String feature)
    {
        return LoggerFactory.getLogger("com.docukore.diagnostics.internal." + feature);
    }
}
