package com.alexis.payment.adapter.in.web.ratelimit;

import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Map;

/**
 * {@code payment.rate-limit.*} (documented in application.yml): one token bucket per registered consumer, per replica.
 * Validated at startup when enabled: a bad value fails the boot, not the first request.
 *
 * @param enabled         {@code false}: no limit (no filter, no meter)
 * @param capacity        burst of one consumer: tokens at once (1..{@value TokenBucket#MAX_SETTING})
 * @param refillPerSecond sustained rate of one consumer: tokens added per second (1..{@value TokenBucket#MAX_SETTING})
 * @param channels        optional override per channel ({@code ecommerce}, {@code merchant-bo}): both values required
 */
@ConfigurationProperties(prefix = "payment.rate-limit")
public record RateLimitProperties(@DefaultValue("true") boolean enabled,
                                  @DefaultValue("100") int capacity,
                                  @DefaultValue("50") int refillPerSecond,
                                  Map<ConsumerChannel, Limit> channels) {

    public record Limit(int capacity, int refillPerSecond) {
    }

    public RateLimitProperties {
        // Nulls first: Map.copyOf would throw a bare NullPointerException on an empty entry.
        if (channels != null) {
            channels.forEach((channel, limit) -> {
                if (channel == null || limit == null) {
                    throw new IllegalArgumentException("payment.rate-limit.channels." + channel + " is empty");
                }
            });
        }
        channels = channels == null ? Map.of() : Map.copyOf(channels);
        if (enabled) {
            validate("payment.rate-limit", capacity, refillPerSecond);
            channels.forEach((channel, limit) ->
                    validate("payment.rate-limit.channels." + channel, limit.capacity(), limit.refillPerSecond()));
        }
    }

    /** The limit of a channel: its override when there is one, else the default. */
    public Limit limitFor(ConsumerChannel channel) {
        Limit override = channels.get(channel);
        return override != null ? override : new Limit(capacity, refillPerSecond);
    }

    private static void validate(String prefix, int capacity, int refillPerSecond) {
        if (capacity < 1 || capacity > TokenBucket.MAX_SETTING) {
            throw new IllegalArgumentException(prefix + ".capacity must be in 1.." + TokenBucket.MAX_SETTING);
        }
        if (refillPerSecond < 1 || refillPerSecond > TokenBucket.MAX_SETTING) {
            throw new IllegalArgumentException(prefix + ".refill-per-second must be in 1.." + TokenBucket.MAX_SETTING);
        }
    }
}
