package com.alexis.payment.adapter.in.web.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** The 401 challenge and body per accepted authentication method (which methods exist depends on the profile). */
class ApiSecurityProblemHandlerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static MockHttpServletResponse commence(ApiSecurityProblemHandler handler, String apiKey,
                                                    AuthenticationException e) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/checkout/payments/1");
        if (apiKey != null) {
            request.addHeader("X-Api-Key", apiKey);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.commence(request, response, e);
        return response;
    }

    @Test
    void api_keys_only_is_the_historical_challenge() throws Exception {
        MockHttpServletResponse response = commence(new ApiSecurityProblemHandler(JSON), null,
                new BadCredentialsException("x"));

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeaders("WWW-Authenticate")).containsExactly(ApiSecurityProblemHandler.WWW_AUTHENTICATE);
        assertThat(response.getContentAsString()).contains("Missing or invalid X-Api-Key");
    }

    @Test
    void bearer_only_never_mentions_api_keys_even_when_one_is_presented() throws Exception {
        ApiSecurityProblemHandler handler = new ApiSecurityProblemHandler(JSON, false, true);

        MockHttpServletResponse response = commence(handler, "some-key", new BadCredentialsException("x"));

        assertThat(response.getHeaders("WWW-Authenticate")).containsExactly("Bearer realm=\"payment-gateway\"");
        assertThat(response.getContentAsString()).contains("Missing or invalid bearer token").doesNotContain("X-Api-Key")
                .doesNotContain("some-key");
    }

    @Test
    void both_methods_give_two_challenges_and_the_bearer_one_carries_the_error_of_a_refused_token() throws Exception {
        ApiSecurityProblemHandler handler = new ApiSecurityProblemHandler(JSON, true, true);

        MockHttpServletResponse none = commence(handler, null, new BadCredentialsException("x"));
        MockHttpServletResponse refused = commence(handler, null, new BearerAuthenticationException("expired"));
        MockHttpServletResponse malformed = commence(handler, null, new OAuth2AuthenticationException("invalid_request"));

        assertThat(none.getHeaders("WWW-Authenticate")).containsExactly(ApiSecurityProblemHandler.WWW_AUTHENTICATE,
                "Bearer realm=\"payment-gateway\"");
        assertThat(refused.getHeaders("WWW-Authenticate")).containsExactly(ApiSecurityProblemHandler.WWW_AUTHENTICATE,
                "Bearer realm=\"payment-gateway\", error=\"invalid_token\"");
        assertThat(malformed.getHeaders("WWW-Authenticate")).last().isEqualTo(
                "Bearer realm=\"payment-gateway\", error=\"invalid_request\"");
        assertThat(refused.getContentAsString()).contains("Missing or invalid credentials").doesNotContain("expired");
    }
}
