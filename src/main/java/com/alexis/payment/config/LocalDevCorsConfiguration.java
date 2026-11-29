package com.alexis.payment.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

/**
 * DEV ONLY: lets the demo pages of {@code tools/demo/} (served on another localhost port) call the API from a browser.
 * Explicit origins, never {@code *}. Not active outside the {@code local} profile: real consumers are server-side apps.
 *
 * <p>A servlet filter ordered before Spring Security's filter chain proxy (order -100, {@code ApiSecurityConfiguration}):
 * a browser preflight carries no {@code X-Api-Key}, so it must be answered here (the API chains would reject it with a
 * 401), and the CORS headers must already be on a 401/403 so the page can read the ProblemDetail. The security
 * chains contain no CORS filter of their own. Tested: preflight answered and CORS headers on a 401 in profile
 * {@code local} ({@code ApiSecurityIntegrationTest}); no CORS header at all and no CORS filter in any chain without
 * it ({@code ApiSecurityDefaultProfileTest}).
 */
@Configuration
@Profile("local")
class LocalDevCorsConfiguration {

    @Bean
    FilterRegistrationBean<CorsFilter> localDevCorsFilter(
            @Value("${payment.dev-cors.allowed-origins:}") List<String> allowedOrigins) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(allowedOrigins.stream().filter(o -> !o.isBlank() && !o.contains("*")).toList());
        cors.setAllowedMethods(List.of("GET", "POST"));
        cors.setAllowedHeaders(List.of("Content-Type", "X-Api-Key", "Idempotency-Key"));
        cors.setExposedHeaders(List.of("Location", "Idempotent-Replayed", "Retry-After"));
        cors.setAllowCredentials(false);
        cors.setMaxAge(600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", cors);

        var registration = new FilterRegistrationBean<>(new CorsFilter(source));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 100);
        return registration;
    }
}
