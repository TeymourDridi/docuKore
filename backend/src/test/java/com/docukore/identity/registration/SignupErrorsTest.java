package com.docukore.identity.registration;

import com.docukore.identity.CurrentAccount;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Signup advice keeps fixed public responses without exposing registration or persistence details. */
class SignupErrorsTest
{
    /** Fictional internal failure detail that must never reach a public response. */
    private static final String PRIVATE = "fictional-private-signup-detail";
    /** JSON reader for wire-format assertions. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Mocked signup workflow service. */
    private final SignupService signup = mock(SignupService.class);
    /** Mocked current account accessor. */
    private final CurrentAccount currentAccount = mock(CurrentAccount.class);
    /** MVC boundary with the production signup advice. */
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SignupController(signup, currentAccount))
        .setControllerAdvice(new SignupErrors()).build();

    @Test
    void conflictReturnsFixedRegistrationConflict() throws Exception
    {
        when(signup.register(any())).thenThrow(new SignupService.Conflict());

        assertError(postJson("/api/auth/signup", "{}"), 409, "REGISTRATION_CONFLICT",
            "Registration could not be accepted.");
    }

    @Test
    void invalidProofReturnsFixedVerificationFailure() throws Exception
    {
        when(signup.verifyEmail(any())).thenThrow(new SignupService.InvalidProof());

        assertError(postJson("/api/auth/verify-email", "{\"token\":\"fictional-token\"}"), 400,
            "INVALID_VERIFICATION", "Verification is invalid or expired.");
    }

    @Test
    void deniedRetryReturnsFixedAccessDenied() throws Exception
    {
        when(currentAccount.requireId()).thenReturn(UUID.randomUUID());
        when(signup.retry(any(), any())).thenThrow(new SignupService.RetryDenied());

        assertError(postJson("/api/auth/registration/retry",
            "{\"registrationId\":\"11111111-1111-4111-8111-111111111111\"}"), 403, "ACCESS_DENIED",
            "Request denied.");
    }

    @Test
    void illegalArgumentReturnsFixedInvalidInput() throws Exception
    {
        when(signup.register(any())).thenThrow(new IllegalArgumentException(PRIVATE));

        assertError(postJson("/api/auth/signup", "{}"), 400, "INVALID_INPUT",
            "Check the entered information.");
    }

    @Test
    void persistenceFailureReturnsFixedServiceUnavailable() throws Exception
    {
        when(signup.register(any())).thenThrow(new TransientDataAccessResourceException(PRIVATE));

        assertError(postJson("/api/auth/signup", "{}"), 503, "UNAVAILABLE", "Please try again later.");
    }

    private void assertError(MockHttpServletRequestBuilder request, int status, String code, String message)
        throws Exception
    {
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        var body = JSON.readTree(response.getContentAsByteArray());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message");
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(response.getContentAsString()).doesNotContain(PRIVATE);
    }

    private static MockHttpServletRequestBuilder postJson(String path, String body)
    {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
