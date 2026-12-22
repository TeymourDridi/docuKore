package com.docukore.infrastructure.diagnostics;

import com.docukore.infrastructure.web.ApiErrorResponses;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.error.DefaultErrorAttributes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.json.JsonMapper;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Exercise the actual MVC error rendering and Boot original-exception lookup without starting any infrastructure. */
class DeveloperFailureDetailsTest
{
    @ParameterizedTest
    @CsvSource({"local,true,true", "test,true,true", "local,false,false", "test,false,false", "hosted,true,false"})
    void detailsRequireExplicitFictionalDebuggingAndNeverReachHosted(String profile, boolean optIn,
        boolean detailExpected) throws Exception
    {
        try (var context = new AnnotationConfigWebApplicationContext())
        {
            context.setServletContext(new MockServletContext());
            var env = context.getEnvironment();
            env.setActiveProfiles(profile);
            env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("debug-test",
                Map.of("docukore.diagnostics.fictional-data", optIn)));
            context.register(Fixture.class);
            context.refresh();
            var response = MockMvcBuilders.webAppContextSetup(context).addFilters(new RequestDiagnosticsFilter())
                .build().perform(get("/api/example")).andReturn().getResponse();
            assertEquals(503, response.getStatus());
            var body = context.getBean(JsonMapper.class).readTree(response.getContentAsString());
            var requestId = UUID.fromString(response.getHeader("X-Request-ID")).toString();
            assertEquals(requestId, body.path("requestId").asString());
            assertEquals(requestId, body.path("correlationId").asString());
            assertEquals("UNAVAILABLE", body.path("code").asString());
            assertEquals(detailExpected, body.has("diagnostics"));
            assertFalse(response.getContentAsString().contains("fictional-password-value"));
            if (detailExpected)
            {
                var details = body.path("diagnostics");
                assertEquals("java.lang.IllegalStateException", details.path("exceptionType").asString());
                assertEquals("fictional write failed", details.path("message").asString());
                String stack = details.path("stackTrace").asString();
                assertTrue(stack.contains("Caused by: java.sql.SQLException: fictional persistence failure"));
                assertTrue(stack.contains("DeveloperFailureDetailsTest$Endpoint.fail"));
                assertTrue(stack.contains("Suppressed: java.lang.IllegalStateException"));
                assertEquals("no-store", response.getHeader("Cache-Control"));
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ApiErrorResponses.class, DeveloperFailureDetails.class, Endpoint.class})
    static class Fixture
    {
        @Bean
        DefaultErrorAttributes errorAttributes()
        {
            return new DefaultErrorAttributes();
        }

        @Bean
        JsonMapper jsonMapper()
        {
            return JsonMapper.builder().build();
        }
    }

    @org.springframework.boot.test.context.TestComponent
    @RestController
    static class Endpoint
    {
        @GetMapping("/api/example")
        void fail()
        {
            var original = new SQLException("fictional persistence failure", "40001");
            original.addSuppressed(new IllegalStateException("password=fictional-password-value"));
            throw new IllegalStateException("fictional write failed", original);
        }

        @ExceptionHandler(IllegalStateException.class)
        ResponseEntity<Map<String, String>> error()
        {
            return ResponseEntity.status(503).body(Map.of("code", "UNAVAILABLE", "message", "Try again."));
        }
    }
}
