package com.alexis.payment.adapter.in.web.ratelimit;

import com.alexis.payment.adapter.in.web.security.ApiSecurityProblemHandler;
import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerPrincipal;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.domain.model.MerchantId;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** The filter alone, without Spring context: what it lets through, what it answers, what it counts. */
class RateLimitFilterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AtomicLong now = new AtomicLong();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RateLimitFilter filter;

    RateLimitFilterTest() {
        ConsumerProperties consumers = new ConsumerProperties(List.of(
                new ConsumerProperties.Consumer("shop", ConsumerChannel.ECOMMERCE, "m1", "00"),
                new ConsumerProperties.Consumer("backoffice", ConsumerChannel.MERCHANT_BO, "m1", "01")));
        ConsumerRateLimiter limiter = new ConsumerRateLimiter(consumers,
                new RateLimitProperties(true, 2, 1, null), now::get);
        filter = new RateLimitFilter(limiter, new ApiSecurityProblemHandler(JSON), registry);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void lets_the_burst_through_then_answers_429_without_calling_the_rest_of_the_chain() throws Exception {
        authenticate("shop", ConsumerChannel.ECOMMERCE);

        assertThat(call().chainCalled).isTrue();
        assertThat(call().chainCalled).isTrue();
        Result limited = call();

        assertThat(limited.chainCalled).as("the controller is never reached").isFalse();
        assertThat(limited.response.getStatus()).isEqualTo(429);
        assertThat(limited.response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(limited.response.getContentType()).startsWith("application/problem+json");
        JsonNode body = JSON.readTree(limited.response.getContentAsString());
        assertThat(body.get("status").asInt()).isEqualTo(429);
        // The plain mapper of this test nests the extension properties (the application's mapper unwraps them).
        assertThat(body.path("properties").path("code").asString()).isEqualTo("rate_limited");
        assertThat(body.get("type").asString()).isEqualTo("urn:payment-gateway:problem:rate_limited");
        assertThat(limited.response.getContentAsString()).doesNotContain("shop");
    }

    @Test
    void a_request_with_no_consumer_authentication_passes_through_and_consumes_nothing() throws Exception {
        // No authentication at all, then an anonymous one: the authorization filter, not this one, answers 401.
        for (int i = 0; i < 10; i++) {
            assertThat(call().chainCalled).isTrue();
        }
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken("key", "anonymous",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        for (int i = 0; i < 10; i++) {
            assertThat(call().chainCalled).isTrue();
        }

        authenticate("shop", ConsumerChannel.ECOMMERCE);
        assertThat(call().chainCalled).as("the bucket of shop is untouched").isTrue();
        assertThat(call().chainCalled).isTrue();
        assertThat(call().chainCalled).isFalse();
    }

    @Test
    void each_consumer_has_its_own_bucket() throws Exception {
        authenticate("shop", ConsumerChannel.ECOMMERCE);
        call();
        call();
        assertThat(call().chainCalled).isFalse();

        authenticate("backoffice", ConsumerChannel.MERCHANT_BO);
        assertThat(call().chainCalled).isTrue();
    }

    @Test
    void the_limit_lifts_after_the_refill() throws Exception {
        authenticate("shop", ConsumerChannel.ECOMMERCE);
        call();
        call();
        assertThat(call().chainCalled).isFalse();

        now.addAndGet(1_000_000_000L);
        assertThat(call().chainCalled).isTrue();
    }

    @Test
    void counts_requests_by_channel_and_outcome_without_any_consumer_label() throws Exception {
        authenticate("shop", ConsumerChannel.ECOMMERCE);
        call();
        call();
        call();
        authenticate("backoffice", ConsumerChannel.MERCHANT_BO);
        call();

        assertThat(count("ecommerce", "allowed")).isEqualTo(2);
        assertThat(count("ecommerce", "limited")).isEqualTo(1);
        assertThat(count("merchant_bo", "allowed")).isEqualTo(1);
        assertThat(count("merchant_bo", "limited")).isZero();
        assertThat(registry.getMeters()).allSatisfy(meter -> assertThat(meter.getId().getTags())
                .extracting(tag -> tag.getKey()).containsExactlyInAnyOrder("channel", "outcome"));
    }

    private double count(String channel, String outcome) {
        return registry.get(RateLimitFilter.REQUESTS).tag("channel", channel).tag("outcome", outcome).counter()
                .count();
    }

    private static void authenticate(String consumerId, ConsumerChannel channel) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new ConsumerPrincipal(consumerId, channel, new MerchantId("m1")), null,
                AuthorityUtils.createAuthorityList(channel.authority())));
    }

    private Result call() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/checkout/payments");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return new Result(response, chain.getRequest() != null);
    }

    private record Result(MockHttpServletResponse response, boolean chainCalled) {
    }
}
