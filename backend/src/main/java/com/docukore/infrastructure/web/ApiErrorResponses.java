package com.docukore.infrastructure.web;

import com.docukore.infrastructure.diagnostics.DeveloperFailureDetails;
import com.docukore.infrastructure.diagnostics.RequestDiagnosticsFilter;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.MethodParameter;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.security.web.firewall.HttpStatusRequestRejectedHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Instant;

/** Adds the server request reference to public MVC and pre-MVC API failures, never to successful bodies. */
@RestControllerAdvice
public final class ApiErrorResponses implements ResponseBodyAdvice<Object>
{
    private final JsonMapper json;
    private final DeveloperFailureDetails details;

    public ApiErrorResponses(JsonMapper json, DeveloperFailureDetails details)
    {
        this.json = json;
        this.details = details;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType)
    {
        return JacksonJsonHttpMessageConverter.class.isAssignableFrom(converterType);
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
        Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response)
    {
        if (!(request instanceof ServletServerHttpRequest input)
            || !(response instanceof ServletServerHttpResponse out))
        {
            return body;
        }
        HttpServletRequest servletRequest = input.getServletRequest();
        HttpServletResponse servletResponse = out.getServletResponse();
        if (servletResponse.isCommitted() && servletRequest.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) != null
            && isApiRequest(servletRequest))
        {
            // Containers can include /error before aborting a committed transfer. No second body is legal here.
            return null;
        }
        int status = servletResponse.getStatus();
        if (status < 400 || status > 599 || body == null || !isApiRequest(servletRequest))
        {
            return body;
        }
        JsonNode publicBody = json.valueToTree(body);
        if (!(publicBody instanceof ObjectNode object))
        {
            return body;
        }
        return correlate(servletRequest, servletResponse, object, null) ? new DeveloperBody(object) : object;
    }

    /**
     * Write the same public security contract even when a denial never reaches an MVC controller.
     * @param request current servlet request
     * @param response current servlet response
     * @param status existing public HTTP status
     * @param code stable public failure code
     * @param message fixed public explanation
     * @param failure original denial, if one exists
     * @throws IOException if the servlet cannot write the response
     */
    public void writeSecurityError(HttpServletRequest request, HttpServletResponse response, int status,
        String code, String message, Throwable failure) throws IOException
    {
        var body = json.createObjectNode().put("code", code).put("message", message);
        write(request, response, status, body, failure);
    }

    /**
     * Preserve the firewall's 400 response without echoing its rejection reason or redispatching a rejected URI.
     * @return a handler that retains the default behavior outside the API
     */
    public RequestRejectedHandler firewallRejections()
    {
        var fallback = new HttpStatusRequestRejectedHandler();
        return (request, response, failure) ->
        {
            if (isApiRequest(request))
            {
                var body = json.createObjectNode().put("timestamp", Instant.now().toString())
                    .put("status", HttpStatus.BAD_REQUEST.value())
                    .put("error", HttpStatus.BAD_REQUEST.getReasonPhrase())
                    .put("path", request.getRequestURI());
                write(request, response, HttpStatus.BAD_REQUEST.value(), body, failure);
            } else
            {
                fallback.handle(request, response, failure);
            }
        };
    }

    void writeFrameworkError(HttpServletRequest request, HttpServletResponse response, int status, Object publicFields)
        throws IOException
    {
        write(request, response, status, json.valueToTree(publicFields), null);
    }

    private void write(HttpServletRequest request, HttpServletResponse response, int status, ObjectNode body,
        Throwable failure) throws IOException
    {
        if (response.isCommitted())
        {
            return;
        }
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        if (isApiRequest(request))
        {
            correlate(request, response, body, failure);
        }
        response.getWriter().write(json.writeValueAsString(body));
    }

    private boolean correlate(HttpServletRequest request, HttpServletResponse response, ObjectNode body,
        Throwable failure)
    {
        String id = RequestDiagnosticsFilter.bindRequestId(request, response);
        body.put("requestId", id).put("correlationId", id);
        if (!details.append(request, body, failure))
        {
            return false;
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        return true;
    }

    static boolean isApiRequest(HttpServletRequest request)
    {
        String path = apiPath(request);
        return path.equals("/api") || path.startsWith("/api/");
    }

    static String apiPath(HttpServletRequest request)
    {
        Object original = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        String uri = original instanceof String path ? path : request.getRequestURI();
        String context = request.getContextPath();
        return uri != null && uri.startsWith(context) ? uri.substring(context.length()) : "";
    }

    /** Jackson serializes the JSON value; MVC's response-body debug logger only sees the fixed description.
     * @param value approved response for this explicitly enabled request
     */
    private record DeveloperBody(@JsonValue ObjectNode value)
    {
        @Override
        public String toString()
        {
            return "API error with developer diagnostics";
        }
    }
}
