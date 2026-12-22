package com.docukore.infrastructure.diagnostics;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.webmvc.error.ErrorAttributes;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.ServletWebRequest;
import tools.jackson.databind.node.ObjectNode;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Optional fictional-data developer responses. The deployment, not the caller, controls this boundary. */
@Component
public final class DeveloperFailureDetails
{
    private final boolean enabled;
    private final ErrorAttributes errors;

    public DeveloperFailureDetails(Environment environment, ErrorAttributes errors)
    {
        this.errors = errors;
        enabled = environment.matchesProfiles("(local | test) & !hosted")
            && !"hosted".equalsIgnoreCase(environment.getProperty("docukore.deployment.mode"))
            && environment.getProperty("docukore.diagnostics.fictional-data", Boolean.class, false);
    }

    /**
     * Append optional fictional-data developer diagnostics to an API error body when explicitly enabled.
     *
     * @param request current servlet request
     * @param body JSON error body being returned
     * @param direct pre-MVC failure, or {@code null} to resolve from Boot error attributes
     * @return {@code true} when developer diagnostics were appended
     */
    public boolean append(HttpServletRequest request, ObjectNode body, Throwable direct)
    {
        if (!enabled)
        {
            return false;
        }
        // Boot captures MVC exceptions before @ExceptionHandler resolves them, including on /error redispatch.
        Throwable failure = direct != null ? direct : errors.getError(new ServletWebRequest(request));
        if (failure == null)
        {
            return false;
        }
        String path = apiPath(request);
        boolean protectedValues = direct != null || path.startsWith("/api/auth/") || path.contains("/documents")
            || failure instanceof org.springframework.security.core.AuthenticationException
            || failure instanceof org.springframework.security.access.AccessDeniedException;
        var details = body.putObject("diagnostics").put("exceptionType", failure.getClass().getName());
        if (protectedValues)
        {
            // Security exceptions can contain a submitted token; provider/driver originals have a private graph.
            details.put("stackTrace", SafeFailureProjection.render(failure));
        } else
        {
            if (failure.getMessage() != null)
            {
                details.put("message", DiagnosticEncoder.withoutCredentials(failure.getMessage()));
            }
            var stack = new StringWriter();
            failure.printStackTrace(new PrintWriter(stack));
            details.put("stackTrace", DiagnosticEncoder.withoutCredentials(stack.toString()));
        }
        return true;
    }

    private static String apiPath(HttpServletRequest request)
    {
        Object original = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        String uri = original instanceof String path ? path : request.getRequestURI();
        String context = request.getContextPath();
        return uri != null && uri.startsWith(context) ? uri.substring(context.length()) : "";
    }
}
