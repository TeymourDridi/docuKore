package com.docukore.infrastructure.web;

import com.docukore.cabinet.patient.PatientController;
import com.docukore.cabinet.patient.PatientCreationService;
import com.docukore.cabinet.patient.PatientDeletionService;
import com.docukore.cabinet.patient.PatientDetailService;
import com.docukore.cabinet.patient.PatientErrors;
import com.docukore.cabinet.patient.PatientListingService;
import com.docukore.cabinet.patient.PatientUpdateService;
import com.docukore.identity.AccountRepository;
import com.docukore.identity.AuthenticationConfiguration;
import com.docukore.identity.AuthenticationController;
import com.docukore.identity.AuthenticationErrors;
import com.docukore.identity.LocalSetupService;
import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.diagnostics.DeveloperFailureDetails;
import com.docukore.infrastructure.diagnostics.RequestDiagnosticsFilter;
import jakarta.persistence.PersistenceException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.web.ErrorProperties;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.error.DefaultErrorAttributes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** Hosted HTTP contracts with the real servlet filters, controllers and JSON converters, without a database. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiErrorResponsesTest
{
    /** A plausible but untrusted client-supplied value. */
    private static final String FORGED = "11111111-1111-4111-8111-111111111111";
    /** Fictional rejected value that must never be in the public envelope. */
    private static final String PRIVATE = "fictional-private-rejection";
    /** JSON reader for wire-format assertions. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Narrow web context without Boot startup, session storage or database auto-configuration. */
    private final AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
    /** MVC boundary isolated from authentication for feature exception-handler tests. */
    private MockMvc mvc;
    /** Same MVC boundary with the production Spring Security chain installed. */
    private MockMvc secured;

    @BeforeAll
    void open()
    {
        context.setServletContext(new MockServletContext());
        context.getEnvironment().setActiveProfiles("hosted");
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "docukore.deployment.mode=hosted",
            "docukore.diagnostics.fictional-data=true");
        context.register(HttpFixture.class);
        context.refresh();
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new RequestDiagnosticsFilter()).build();
        secured = MockMvcBuilders.webAppContextSetup(context)
            .addFilters(new RequestDiagnosticsFilter(), context.getBean("springSecurityFilterChain", Filter.class))
            .build();
    }

    @AfterAll
    void close()
    {
        context.close();
    }

    @Test
    void patientValidationRetainsPublicFieldsAndRejectsSpoofedIds() throws Exception
    {
        var response = mvc.perform(spoof(post("/api/patients")).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"firstName":"","familyName":"Fictional","phone":"","initialNote":"%s"}
                """.formatted(PRIVATE))).andReturn().getResponse();

        var body = correlated(response, 400);
        assertThat(body.get("code").asString()).isEqualTo("INVALID_INPUT");
        assertThat(body.get("message").asString()).isEqualTo("Check the entered information.");
        assertThat(body.get("fieldErrors").propertyNames()).containsExactlyInAnyOrder("firstName", "phone");
        assertThat(body.get("fieldErrors").get("firstName").asString())
            .isEqualTo("Enter a required name of at most 255 characters.");
        assertThat(body.get("fieldErrors").get("phone").asString())
            .isEqualTo("Enter a supported local or international phone of at most 255 characters.");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void sharedAdviceMapsMvcAuthorizationAndAuthenticationFailures() throws Exception
    {
        var denied = mvc.perform(spoof(get("/api/test/shared/denied"))).andReturn().getResponse();
        var unauthenticated = mvc.perform(spoof(get("/api/test/shared/authentication"))).andReturn().getResponse();

        assertSharedError(denied, 403, "ACCESS_DENIED", "Request denied.");
        assertSharedError(unauthenticated, 401, "AUTHENTICATION_FAILED", "Authentication failed.");
    }

    @Test
    void sharedAdviceMapsMalformedAndInvalidRequests() throws Exception
    {
        var malformed = mvc.perform(spoof(post("/api/test/shared/body"))
            .contentType(MediaType.APPLICATION_JSON).content("{\"broken\":")).andReturn().getResponse();
        var typeMismatch = mvc.perform(spoof(get("/api/test/shared/typed").param("count", "not-a-number")))
            .andReturn().getResponse();
        var invalidQuery = mvc.perform(spoof(get("/api/test/shared/invalid-query"))).andReturn().getResponse();

        assertSharedError(malformed, 400, "INVALID_INPUT", "Check the entered information.");
        assertSharedError(typeMismatch, 400, "INVALID_INPUT", "Check the entered information.");
        assertSharedError(invalidQuery, 400, "INVALID_INPUT", "Check the entered information.");
    }

    @Test
    void sharedAdviceMapsPersistenceFailuresWithoutInternalDetails() throws Exception
    {
        for (String path : new String[]{"/api/test/shared/database", "/api/test/shared/persistence",
            "/api/test/shared/transaction"})
        {
            var response = mvc.perform(spoof(get(path))).andReturn().getResponse();
            assertSharedError(response, 500, "UNAVAILABLE", "Please try again later.");
        }
    }

    private static void assertSharedError(MockHttpServletResponse response, int status, String code, String message)
        throws Exception
    {
        var body = correlated(response, status);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "requestId", "correlationId");
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void securityEntryPointAndCsrfFailuresEachHaveTheirOwnServerId() throws Exception
    {
        var first = secured.perform(spoof(get("/api/auth/me"))).andReturn().getResponse();
        var denied = secured.perform(spoof(post("/api/auth/login"))).andReturn().getResponse();

        var unauthenticated = correlated(first, 401);
        var forbidden = correlated(denied, 403);
        assertThat(unauthenticated.get("code").asString()).isEqualTo("AUTHENTICATION_FAILED");
        assertThat(unauthenticated.get("message").asString()).isEqualTo("Authentication failed.");
        assertThat(forbidden.get("code").asString()).isEqualTo("ACCESS_DENIED");
        assertThat(forbidden.get("message").asString()).isEqualTo("Request denied.");
        assertThat(first.getHeader("X-Request-ID")).isNotEqualTo(denied.getHeader("X-Request-ID"));
        assertThat(denied.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void firewallRejectionBeforeMvcKeepsItsStatusAndHasOneServerId() throws Exception
    {
        var result = secured.perform(spoof(request(HttpMethod.TRACE, "/api/auth/me"))).andReturn();
        var body = correlated(result.getResponse(), 400);
        assertThat(body.get("status").asInt()).isEqualTo(400);
        assertThat(body.get("error").asString()).isEqualTo("Bad Request");
        assertThat(body.get("path").asString()).isEqualTo("/api/auth/me");
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/html", "application/octet-stream"})
    void errorRedispatchKeepsOriginalIdAndOnlyPublicFrameworkFields(String accept) throws Exception
    {
        String path = "/clinic/api/missing";
        var original = spoof(get(path)).contextPath("/clinic").accept(accept).buildRequest(context.getServletContext());
        var first = new MockHttpServletResponse();
        new RequestDiagnosticsFilter().doFilter(original, first, (input, output) -> first.sendError(500));
        String originalId = first.getHeader("X-Request-ID");
        original.setDispatcherType(DispatcherType.ERROR);
        original.setRequestURI("/clinic/error");
        original.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, path);
        original.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
        original.setAttribute(RequestDispatcher.ERROR_MESSAGE, PRIVATE);
        original.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException(PRIVATE));

        var response = mvc.perform(servletContext -> original).andReturn().getResponse();
        var body = correlated(response, 500);
        assertThat(response.getHeader("X-Request-ID")).isEqualTo(originalId);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("timestamp", "status", "error", "path",
            "requestId", "correlationId");
        assertThat(body.get("status").asInt()).isEqualTo(500);
        assertThat(body.get("error").asString()).isEqualTo("Internal Server Error");
        assertThat(body.get("path").asString()).isEqualTo(path);
    }

    @Test
    void successfulResponseKeepsItsContractAndHeaderOnly() throws Exception
    {
        var response = secured.perform(spoof(get("/api/auth/setup"))).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(response.getContentAsByteArray()).propertyNames())
            .containsExactlyInAnyOrder("available", "deploymentMode");
        assertThat(UUID.fromString(response.getHeader("X-Request-ID")).toString()).isNotEqualTo(FORGED);
    }

    private static MockHttpServletRequestBuilder spoof(MockHttpServletRequestBuilder request)
    {
        return request.header("X-Request-ID", FORGED).header("X-Correlation-ID", FORGED);
    }

    private static JsonNode correlated(MockHttpServletResponse response, int status) throws Exception
    {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getContentType()).startsWith("application/json");
        String id = response.getHeader("X-Request-ID");
        assertThat(id).isNotNull().isNotEqualTo(FORGED);
        assertThat(UUID.fromString(id).toString()).isEqualTo(id);
        var body = JSON.readTree(response.getContentAsByteArray());
        assertThat(body.get("requestId").asString()).isEqualTo(id);
        assertThat(body.get("correlationId").asString()).isEqualTo(id);
        assertThat(body.has("diagnostics")).isFalse();
        assertThat(response.getContentAsString()).doesNotContain(FORGED, PRIVATE);
        return body;
    }

    /** Real application HTTP boundaries only; no component scan or external infrastructure. */
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({AuthenticationConfiguration.class, AuthenticationErrors.class, PatientErrors.class,
             ApiErrorResponses.class, ApiErrorController.class, DeveloperFailureDetails.class,
             SharedApiErrors.class})
    static class HttpFixture
    {
        @Bean
        JsonMapper jsonMapper()
        {
            return JSON;
        }

        @Bean
        DefaultErrorAttributes errorAttributes()
        {
            return new DefaultErrorAttributes();
        }

        @Bean
        WebProperties webProperties()
        {
            var properties = new WebProperties();
            properties.getError().setIncludeException(true);
            properties.getError().setIncludeStacktrace(ErrorProperties.IncludeAttribute.ALWAYS);
            properties.getError().setIncludeMessage(ErrorProperties.IncludeAttribute.ALWAYS);
            return properties;
        }

        @Bean
        AccountRepository accounts()
        {
            return mock(AccountRepository.class);
        }

        @Bean
        AuthenticationController auth(AccountRepository accounts, DeploymentProperties deployment)
        {
            return new AuthenticationController(mock(LocalSetupService.class), accounts, deployment);
        }

        @Bean
        PatientController patients()
        {
            return new PatientController(mock(PatientCreationService.class), mock(PatientListingService.class),
                mock(PatientDetailService.class), mock(PatientUpdateService.class), mock(PatientDeletionService.class));
        }

        @Bean
        SharedErrorProbe sharedErrorProbe()
        {
            return new SharedErrorProbe();
        }
    }

    /** Synthetic controller exposing shared cross-cutting failures without touching feature services. */
    @RestController
    @RequestMapping("/api/test/shared")
    static class SharedErrorProbe
    {
        @GetMapping("/denied")
        void denied()
        {
            throw new AccessDeniedException(PRIVATE);
        }

        @GetMapping("/authentication")
        void authentication()
        {
            throw new InsufficientAuthenticationException(PRIVATE);
        }

        @PostMapping("/body")
        Map<String, Object> body(@RequestBody Map<String, Object> body)
        {
            return body;
        }

        @GetMapping("/typed")
        int typed(@RequestParam int count)
        {
            return count;
        }

        @GetMapping("/invalid-query")
        void invalidQuery()
        {
            throw new InvalidQuery();
        }

        @GetMapping("/database")
        void database()
        {
            throw new TransientDataAccessResourceException(PRIVATE);
        }

        @GetMapping("/persistence")
        void persistence()
        {
            throw new PersistenceException(PRIVATE);
        }

        @GetMapping("/transaction")
        void transaction()
        {
            throw new TransactionSystemException(PRIVATE);
        }
    }
}
