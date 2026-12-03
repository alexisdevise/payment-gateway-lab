package com.alexis.payment.config;

import com.alexis.payment.adapter.in.web.ratelimit.ConsumerRateLimiter;
import com.alexis.payment.adapter.in.web.ratelimit.RateLimitFilter;
import com.alexis.payment.adapter.in.web.ratelimit.RateLimitProperties;
import com.alexis.payment.adapter.in.web.security.ApiKeyAuthenticationConverter;
import com.alexis.payment.adapter.in.web.security.ApiKeyAuthenticationProvider;
import com.alexis.payment.adapter.in.web.security.ApiSecurityProblemHandler;
import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerClientRegistry;
import com.alexis.payment.adapter.in.web.security.ConsumerJwtDecoders;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.adapter.in.web.security.JwtConsumerAuthenticationProvider;
import com.alexis.payment.adapter.in.web.security.JwtProperties;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookAuthenticationFilter;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookAuthenticationToken;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookMetrics;
import com.alexis.payment.adapter.in.web.webhook.PspWebhooks;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;
import org.springframework.security.web.authentication.AuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.savedrequest.NullRequestCache;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;

/**
 * Spring Security, one {@link SecurityFilterChain} per consumer channel (roadmap phase 2, ADR-0002), checked in order:
 * <ol>
 *   <li>{@code /api/v1/checkout/**}: authentication, requires {@code ROLE_ECOMMERCE};</li>
 *   <li>{@code /api/v1/merchant/**}: authentication, requires {@code ROLE_MERCHANT_BO}. Both
 *       consumer chains then rate limit the authenticated consumer ({@link RateLimitFilter}, after the authorization
 *       filter: a 401 or a 403 consumes no token), 429 + {@code Retry-After} over the limit;</li>
 *   <li>{@code /api/v1/psp/{pspCode}/webhooks} (docs/adr/0008): no API key (an {@code X-Api-Key} is ignored), the PSP
 *       signs the body ({@link PspWebhookAuthenticationFilter}): 404 for a PSP without enabled webhooks, 401 for a
 *       missing / invalid / stale signature, 413 / 415 before any signature work; POST only, requires
 *       {@code ROLE_PSP_WEBHOOK}, which no consumer has (and the webhook token opens no other chain);</li>
 *   <li>any other {@code /api/**}: authenticated or not, denied (401 without a valid key, 403 {@code wrong_channel}
 *       with one), as the hand-written filter did before;</li>
 *   <li>actuator, matched on the management port only ({@link EndpointRequest} ignores the API port when
 *       {@code management.server.port} differs; Boot registers the same filter chain proxy in the management child
 *       context): health, info, prometheus and metrics are open without authentication, every other actuator path
 *       (links page, any endpoint exposed later by mistake) is denied with a 404. That port is reached by the kubelet probes and Prometheus only: it is not in the K8s Service and
 *       the NetworkPolicy limits who reaches it (deploy/helm/payment-app);</li>
 *   <li>everything else, on either port: 404 {@code not_found} whoever asks (deny by default: a controller added
 *       outside {@code /api/**} stays unreachable until it gets a chain; error dispatches are let through so that an
 *       error raised behind a chain above still gets its body).</li>
 * </ol>
 * Authentication of the consumer chains (docs/adr/0009): an OAuth2 JWT bearer token (client credentials, Entra ID;
 * {@link JwtConsumerAuthenticationProvider}) and, only in profile {@code local}, the {@code X-Api-Key} header. Outside
 * {@code local} the API key filter is not registered at all (an {@code X-Api-Key} is just an unauthenticated request),
 * the JWT settings are mandatory and API key hashes in the consumers are refused: the startup fails.
 *
 * <p>Every chain is STATELESS: no session, no {@code JSESSIONID}, no saved request, no security context stored between
 * requests ({@link NullSecurityContextRepository}); no form login, no HTTP basic, no logout. The default security
 * headers (nosniff, frame DENY, no-store, HSTS on HTTPS) are kept on every chain.
 *
 * <p>Servlet web application only: the migrate-only mode and {@code WebApplicationType.NONE} tests have no filter
 * chain (the {@link ApiKeyAuthenticationProvider} bean, which fails fast without consumers, is declared in
 * {@code PaymentConfiguration} and exists in every mode).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSecurity
class ApiSecurityConfiguration {

    private static final String[] OPEN_ACTUATOR_ENDPOINTS = {"health", "info", "prometheus", "metrics"};

    ApiSecurityConfiguration(Environment environment) {
        requireSeparateManagementPort(environment);
    }

    /**
     * The open actuator endpoints are only safe on their own port: with {@code management.server.port} unset or
     * equal to {@code server.port}, health / prometheus / metrics would be served on the API port, which the ingress
     * exposes (and {@link EndpointRequest} would then match there too). Disabled management ({@code -1}) is refused as
     * well: the K8s probes need it. Checked when the security configuration is created, before the web server
     * starts; tests run on random ports for both (0 / 0 is DIFFERENT), so no test-only escape hatch exists.
     */
    static void requireSeparateManagementPort(Environment environment) {
        ManagementPortType type = ManagementPortType.get(environment);
        if (type != ManagementPortType.DIFFERENT) {
            throw new IllegalStateException("management.server.port must be set and differ from server.port "
                    + "(actuator on its own port, never on the API port): management port type is " + type);
        }
    }

    /** Also the firewall's {@code RequestRejectedHandler} (picked up as a bean by {@code WebSecurity}). */
    @Bean
    ApiSecurityProblemHandler apiSecurityProblemHandler(JsonMapper jsonMapper, ConsumerAuthentication authentication) {
        return new ApiSecurityProblemHandler(jsonMapper, authentication.apiKeys() != null,
                authentication.jwt() != null);
    }

    /**
     * Verifies the bearer tokens, see {@link ConsumerJwtDecoders}. It only fetches
     * the signing keys at the first token (cached, refreshed on an unknown key id): no network at startup. A bean, so
     * that Boot's UserDetailsServiceAutoConfiguration backs off outside profile {@code local} too (no default user,
     * no generated password; in {@code local} the API key provider does it).
     */
    @Bean
    @ConditionalOnProperty(prefix = "payment.security.jwt", name = "jwk-set-uri")
    JwtDecoder consumerJwtDecoder(JwtProperties jwt, Clock clock) {
        return ConsumerJwtDecoders.create(jwt, clock);
    }

    /** The authentication methods of the consumer chains, checked at startup (see the class javadoc). */
    @Bean
    ConsumerAuthentication consumerAuthentication(Environment environment, ConsumerClientRegistry clients,
                                                  JwtProperties jwt, ObjectProvider<ApiKeyAuthenticationProvider> apiKeys,
                                                  ObjectProvider<JwtDecoder> decoder) {
        boolean local = environment.acceptsProfiles(Profiles.of(PaymentConfiguration.LOCAL_PROFILE));
        ApiKeyAuthenticationProvider apiKeyProvider = apiKeys.getIfAvailable();
        if (!jwt.enabled()) {
            if (!local) {
                throw new IllegalStateException("payment.security.jwt.issuer, audience and jwk-set-uri are required "
                        + "outside profile local (API keys are not accepted there)");
            }
            if (!clients.isEmpty()) {
                throw new IllegalStateException("payment.consumers[].client-id is set but payment.security.jwt.* "
                        + "is not configured");
            }
            return new ConsumerAuthentication(apiKeyProvider, null);
        }
        if (clients.isEmpty()) {
            throw new IllegalStateException("payment.security.jwt.* is configured but no consumer has a client-id");
        }
        return new ConsumerAuthentication(apiKeyProvider,
                new JwtConsumerAuthenticationProvider(decoder.getObject(), clients));
    }

    /** What may authenticate a consumer on this instance; {@code null} = not accepted. */
    record ConsumerAuthentication(ApiKeyAuthenticationProvider apiKeys, JwtConsumerAuthenticationProvider jwt) {
    }

    /**
     * One bucket per registered consumer (static configuration), per replica. {@code System::nanoTime}: monotonic,
     * unaffected by clock adjustments.
     */
    @Bean
    ConsumerRateLimiter consumerRateLimiter(ConsumerProperties consumers, RateLimitProperties limits) {
        return new ConsumerRateLimiter(consumers, limits, System::nanoTime);
    }

    @Bean
    @Order(1)
    SecurityFilterChain ecommerceChain(HttpSecurity http, ConsumerAuthentication authentication,
                                       ApiSecurityProblemHandler problems, RateLimitProperties limits,
                                       ConsumerRateLimiter limiter, MeterRegistry meters) throws Exception {
        return channelChain(http, ConsumerChannel.ECOMMERCE, authentication, problems, limits, limiter, meters);
    }

    @Bean
    @Order(2)
    SecurityFilterChain merchantBackOfficeChain(HttpSecurity http, ConsumerAuthentication authentication,
                                                ApiSecurityProblemHandler problems, RateLimitProperties limits,
                                                ConsumerRateLimiter limiter, MeterRegistry meters) throws Exception {
        return channelChain(http, ConsumerChannel.MERCHANT_BO, authentication, problems, limits, limiter, meters);
    }

    /**
     * PSP webhooks: authenticated by the signature of the raw body, never by an API key. Before the "other /api/**"
     * chain, which would answer 401 to every PSP.
     */
    @Bean
    @Order(3)
    SecurityFilterChain pspWebhookChain(HttpSecurity http, PspWebhooks webhooks, PspWebhookMetrics metrics,
                                        ApiSecurityProblemHandler problems) throws Exception {
        statelessDefaults(http.securityMatcher(PspWebhookAuthenticationFilter.PATH), problems.webhookEntryPoint(),
                problems)
                // No cookie, no session, no browser credential: the signature is in an explicit header.
                .csrf(AbstractHttpConfigurer::disable)
                .addFilterBefore(new PspWebhookAuthenticationFilter(webhooks, metrics, problems),
                        AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, PspWebhookAuthenticationFilter.PATH)
                        .hasRole(PspWebhookAuthenticationToken.ROLE)
                        .anyRequest().denyAll());
        return http.build();
    }

    /** {@code /api/**} outside both channels: no consumer may call it, a valid key gets 403 rather than 404. */
    @Bean
    @Order(4)
    SecurityFilterChain otherApiChain(HttpSecurity http, ConsumerAuthentication authentication,
                                      ApiSecurityProblemHandler problems) throws Exception {
        apiDefaults(http.securityMatcher("/api/**"), authentication, problems)
                .authorizeHttpRequests(authorize -> authorize.anyRequest().denyAll());
        return http.build();
    }

    @Bean
    @Order(5)
    SecurityFilterChain managementChain(HttpSecurity http, ApiSecurityProblemHandler problems) throws Exception {
        statelessDefaults(http.securityMatcher(EndpointRequest.toAnyEndpoint()),
                problems.notFound(), problems.notFound())
                // No API key, no cookie, no session here, and only read-only endpoints are open: nothing to forge.
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(EndpointRequest.to(OPEN_ACTUATOR_ENDPOINTS)).permitAll()
                        .anyRequest().denyAll());
        return http.build();
    }

    @Bean
    @Order(6)
    SecurityFilterChain denyByDefaultChain(HttpSecurity http, ApiSecurityProblemHandler problems) throws Exception {
        statelessDefaults(http, problems.notFound(), problems.notFound())
                // Nothing is permitted here (and no session could hold a token): CSRF protection has nothing to guard.
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(authorize -> authorize
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .anyRequest().denyAll());
        return http.build();
    }

    private static SecurityFilterChain channelChain(HttpSecurity http, ConsumerChannel channel,
                                                    ConsumerAuthentication authentication,
                                                    ApiSecurityProblemHandler problems, RateLimitProperties limits,
                                                    ConsumerRateLimiter limiter, MeterRegistry meters)
            throws Exception {
        apiDefaults(http.securityMatcher(channel.pathPattern()), authentication, problems)
                .authorizeHttpRequests(authorize -> authorize.anyRequest().hasRole(channel.role()));
        if (limits.enabled()) {
            // After the authorization filter: only an authenticated consumer on its own channel consumes a token.
            http.addFilterAfter(new RateLimitFilter(limiter, problems, meters), AuthorizationFilter.class);
        }
        return http.build();
    }

    /**
     * API chains: bearer token authentication, then (profile {@code local} only) {@code X-Api-Key} authentication, on
     * every request. CSRF protection is disabled because it defends ambient browser credentials (session cookie, HTTP
     * basic) and these chains have none: the token / key is an explicit header a cross-site page cannot make a browser
     * send, and no session exists. The bearer filter reads {@code Authorization: Bearer} only (no form or query
     * parameter).
     */
    private static HttpSecurity apiDefaults(HttpSecurity http, ConsumerAuthentication authentication,
                                            ApiSecurityProblemHandler problems) throws Exception {
        statelessDefaults(http, problems, problems).csrf(AbstractHttpConfigurer::disable);
        if (authentication.jwt() != null) {
            BearerTokenAuthenticationFilter bearerFilter = new BearerTokenAuthenticationFilter(
                    new ProviderManager(authentication.jwt()));
            bearerFilter.setAuthenticationEntryPoint(problems);
            bearerFilter.setAuthenticationFailureHandler(new AuthenticationEntryPointFailureHandler(problems));
            bearerFilter.setSecurityContextRepository(new NullSecurityContextRepository());
            http.addFilterBefore(bearerFilter, AnonymousAuthenticationFilter.class);
        }
        if (authentication.apiKeys() != null) {
            AuthenticationManager authenticationManager = new ProviderManager(authentication.apiKeys());
            AuthenticationFilter apiKeyFilter = new AuthenticationFilter(authenticationManager,
                    new ApiKeyAuthenticationConverter());
            // Default success handler = saved-request redirect: here, just go on down the chain.
            apiKeyFilter.setSuccessHandler((request, response, authenticated) -> { });
            apiKeyFilter.setFailureHandler(new AuthenticationEntryPointFailureHandler(problems));
            apiKeyFilter.setSecurityContextRepository(new NullSecurityContextRepository());
            http.addFilterBefore(apiKeyFilter, AnonymousAuthenticationFilter.class);
        }
        return http;
    }

    private static HttpSecurity statelessDefaults(HttpSecurity http, AuthenticationEntryPoint entryPoint,
                                                  AccessDeniedHandler accessDeniedHandler) throws Exception {
        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .securityContext(context -> context.securityContextRepository(new NullSecurityContextRepository()))
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .headers(Customizer.withDefaults())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
    }
}
