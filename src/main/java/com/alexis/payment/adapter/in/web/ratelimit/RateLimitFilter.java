package com.alexis.payment.adapter.in.web.ratelimit;

import com.alexis.payment.adapter.in.web.security.ApiSecurityProblemHandler;
import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerPrincipal;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Rate limit of the two consumer chains, placed after the authorization filter: it only sees requests of a consumer
 * that is authenticated and allowed on this channel. A 401 (no / unknown key) and a 403 (wrong channel) never reach
 * it, so they consume no token and cannot starve a legitimate consumer. Over the limit: 429 {@code rate_limited} +
 * {@code Retry-After} ({@link ApiSecurityProblemHandler}), the controller is not called. Not on the webhook chain
 * (the PSP is not a consumer) nor on the management port.
 *
 * <p>Not a bean (Boot would register a {@code Filter} bean on every chain): built by {@code ApiSecurityConfiguration}.
 *
 * <p>Meter {@value #REQUESTS} ({@code payment_api_rate_limit_requests_total}), tags {@code channel} (ecommerce,
 * merchant_bo) and {@code outcome} (allowed, limited): bounded sets only, never a consumer id.
 */
public final class RateLimitFilter extends OncePerRequestFilter {

    public static final String REQUESTS = "payment.api.rate.limit.requests";

    private final ConsumerRateLimiter limiter;
    private final ApiSecurityProblemHandler problems;
    private final Map<ConsumerChannel, Counter> allowed = new EnumMap<>(ConsumerChannel.class);
    private final Map<ConsumerChannel, Counter> limited = new EnumMap<>(ConsumerChannel.class);

    public RateLimitFilter(ConsumerRateLimiter limiter, ApiSecurityProblemHandler problems, MeterRegistry registry) {
        this.limiter = limiter;
        this.problems = problems;
        for (ConsumerChannel channel : ConsumerChannel.values()) {
            allowed.put(channel, counter(registry, channel, "allowed"));
            limited.put(channel, counter(registry, channel, "limited"));
        }
    }

    private static Counter counter(MeterRegistry registry, ConsumerChannel channel, String outcome) {
        return Counter.builder(REQUESTS)
                .description("API requests of an authenticated consumer, by rate limit outcome")
                .tag("channel", channel.name().toLowerCase(Locale.ROOT))
                .tag("outcome", outcome)
                .register(registry);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext()
                .getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof ConsumerPrincipal principal) {
            TokenBucket.Decision decision = limiter.check(principal);
            if (!decision.allowed()) {
                limited.get(principal.channel()).increment();
                problems.rateLimited(response, principal, decision.retryAfterSeconds(), decision.log(),
                        decision.suppressed());
                return;
            }
            allowed.get(principal.channel()).increment();
        }
        chain.doFilter(request, response);
    }
}
