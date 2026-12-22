package com.docukore.infrastructure.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.web.error.ErrorAttributeOptions;
import org.springframework.boot.webmvc.autoconfigure.error.BasicErrorController;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorViewResolver;
import org.springframework.boot.webmvc.error.ErrorAttributes;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.servlet.ModelAndView;

import java.util.List;
import java.util.Map;

/** Keeps Boot's error dispatch and public fields; API failures use JSON even when an HTML view was negotiated. */
@Controller
final class ApiErrorController extends BasicErrorController
{
    /** Shared JSON boundary for a failure that would otherwise be rendered as an HTML view. */
    private final ApiErrorResponses responses;

    ApiErrorController(ErrorAttributes attributes, WebProperties properties, List<ErrorViewResolver> views,
        ApiErrorResponses responses)
    {
        super(attributes, properties.getError(), views);
        this.responses = responses;
    }

    @Override
    public ResponseEntity<Map<String, Object>> error(HttpServletRequest request)
    {
        var error = super.error(request);
        if (!error.getStatusCode().isError() || !ApiErrorResponses.isApiRequest(request))
        {
            return error;
        }
        // A caller requesting an unsupported representation must not lose the public API error envelope.
        return ResponseEntity.status(error.getStatusCode()).headers(error.getHeaders())
            .contentType(MediaType.APPLICATION_JSON).body(error.getBody());
    }

    @Override
    public ModelAndView errorHtml(HttpServletRequest request, HttpServletResponse response)
    {
        if (!ApiErrorResponses.isApiRequest(request) || !getStatus(request).isError())
        {
            return super.errorHtml(request, response);
        }
        var error = error(request);
        return new ModelAndView((model, input, output) ->
            responses.writeFrameworkError(input, output, error.getStatusCode().value(), error.getBody()));
    }

    @Override
    protected ErrorAttributeOptions getErrorAttributeOptions(HttpServletRequest request, MediaType mediaType)
    {
        var options = super.getErrorAttributeOptions(request, mediaType);
        if (ApiErrorResponses.isApiRequest(request))
        {
            // Boot's optional exception, trace, message and binding fields can contain rejected or private values.
            return options.excluding(ErrorAttributeOptions.Include.EXCEPTION, ErrorAttributeOptions.Include.STACK_TRACE,
                ErrorAttributeOptions.Include.MESSAGE, ErrorAttributeOptions.Include.BINDING_ERRORS);
        }
        return options;
    }
}
