package com.alexis.payment.adapter.in.web.ratelimit;

import com.alexis.payment.adapter.in.web.security.ConsumerPrincipal;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * One {@link TokenBucket} per registered consumer id ({@code payment.consumers}), built once at startup. The map is
 * read-only afterwards: its size is the number of configured consumers, whatever callers send, and it is only asked
 * for an id that authentication has just produced (never for a header or a path the caller controls). Two entries with
 * the same id (API key rotation) share one bucket.
 */
public class ConsumerRateLimiter {

    private final Map<String, TokenBucket> buckets;

    public ConsumerRateLimiter(ConsumerProperties consumers, RateLimitProperties limits, LongSupplier nanoTime) {
        Map<String, TokenBucket> built = new HashMap<>();
        if (limits.enabled()) {
            for (ConsumerProperties.Consumer consumer : consumers.consumers()) {
                if (consumer.id() == null || consumer.channel() == null) {
                    throw new IllegalStateException("payment.consumers: every consumer needs an id and a channel "
                            + "(validated by ApiKeyAuthenticationProvider)");
                }
                RateLimitProperties.Limit limit = limits.limitFor(consumer.channel());
                built.computeIfAbsent(consumer.id(),
                        id -> new TokenBucket(limit.capacity(), limit.refillPerSecond(), nanoTime));
            }
        }
        this.buckets = Map.copyOf(built);
    }

    /** Takes a token of the consumer's bucket. A consumer without bucket cannot be authenticated: invariant. */
    public TokenBucket.Decision check(ConsumerPrincipal principal) {
        TokenBucket bucket = buckets.get(principal.consumerId());
        if (bucket == null) {
            throw new IllegalStateException("No rate limit bucket for an authenticated consumer");
        }
        return bucket.tryAcquire();
    }
}
