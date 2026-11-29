package com.alexis.payment.adapter.in.web.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.web.authentication.AuthenticationConverter;

/**
 * {@code X-Api-Key} header -> unauthenticated {@link ApiKeyAuthenticationToken}, for Spring Security's
 * {@code AuthenticationFilter}. No header: {@code null}, the request goes on anonymous and its chain answers 401
 * {@code missing_api_key}. A present but empty or unknown key is a failed authentication (401 {@code invalid_api_key}).
 */
public class ApiKeyAuthenticationConverter implements AuthenticationConverter {

    public static final String HEADER = "X-Api-Key";

    @Override
    public ApiKeyAuthenticationToken convert(HttpServletRequest request) {
        String apiKey = request.getHeader(HEADER);
        return apiKey == null ? null : ApiKeyAuthenticationToken.unauthenticated(apiKey);
    }
}
