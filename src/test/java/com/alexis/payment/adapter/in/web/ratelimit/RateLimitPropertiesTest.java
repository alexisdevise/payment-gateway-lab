package com.alexis.payment.adapter.in.web.ratelimit;

import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerPrincipal;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimitPropertiesTest {

    private static final int MAX = TokenBucket.MAX_SETTING;

    @Test
    void defaults_are_valid_and_enabled() {
        RateLimitProperties props = bind(Map.of());

        assertThat(props.enabled()).isTrue();
        assertThat(props.capacity()).isEqualTo(100);
        assertThat(props.refillPerSecond()).isEqualTo(50);
        assertThat(props.channels()).isEmpty();
    }

    @Test
    void rejects_out_of_range_values_when_enabled() {
        assertInvalid(0, 1, null, "payment.rate-limit.capacity");
        assertInvalid(MAX + 1, 1, null, "payment.rate-limit.capacity");
        assertInvalid(1, 0, null, "payment.rate-limit.refill-per-second");
        assertInvalid(1, MAX + 1, null, "payment.rate-limit.refill-per-second");
        assertInvalid(1, 1, Map.of(ConsumerChannel.MERCHANT_BO, new RateLimitProperties.Limit(0, 1)),
                "channels.MERCHANT_BO.capacity");
        assertInvalid(1, 1, Map.of(ConsumerChannel.ECOMMERCE, new RateLimitProperties.Limit(5, 0)),
                "channels.ECOMMERCE.refill-per-second");
    }

    @Test
    void a_startup_binding_with_a_bad_value_fails() {
        assertThatThrownBy(() -> bind(Map.of("payment.rate-limit.capacity", "0")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause().hasMessageContaining("payment.rate-limit.capacity");
    }

    @Test
    void an_incomplete_channel_override_fails_the_binding() {
        // Only capacity given: refill-per-second binds to 0, refused (both values are required).
        assertThatThrownBy(() -> bind(Map.of("payment.rate-limit.channels.merchant-bo.capacity", "5")))
                .rootCause().hasMessageContaining("channels.MERCHANT_BO.refill-per-second");
    }

    @Test
    void an_empty_channel_entry_is_a_clear_error_not_a_null_pointer() {
        Map<ConsumerChannel, RateLimitProperties.Limit> channels = new java.util.HashMap<>();
        channels.put(ConsumerChannel.MERCHANT_BO, null);

        assertThatThrownBy(() -> new RateLimitProperties(true, 1, 1, channels))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("payment.rate-limit.channels.MERCHANT_BO is empty");
    }

    @Test
    void a_consumer_without_channel_fails_with_a_clear_message() {
        ConsumerProperties consumers = new ConsumerProperties(List.of(
                new ConsumerProperties.Consumer("shop", null, "m1", "00")));

        assertThatThrownBy(() -> new ConsumerRateLimiter(consumers, new RateLimitProperties(true, 1, 1, null),
                () -> 0L)).isInstanceOf(IllegalStateException.class).hasMessageContaining("id and a channel");
    }

    @Test
    void not_validated_when_disabled() {
        assertThatCode(() -> new RateLimitProperties(false, 0, 0, null)).doesNotThrowAnyException();
    }

    @Test
    void a_channel_override_binds_from_the_kebab_case_name_and_wins_over_the_default() {
        RateLimitProperties props = bind(Map.of(
                "payment.rate-limit.capacity", "30",
                "payment.rate-limit.refill-per-second", "7",
                "payment.rate-limit.channels.merchant-bo.capacity", "5",
                "payment.rate-limit.channels.merchant-bo.refill-per-second", "2"));

        assertThat(props.limitFor(ConsumerChannel.MERCHANT_BO)).isEqualTo(new RateLimitProperties.Limit(5, 2));
        assertThat(props.limitFor(ConsumerChannel.ECOMMERCE)).isEqualTo(new RateLimitProperties.Limit(30, 7));
    }

    @Test
    void the_limiter_has_one_bucket_per_registered_consumer_and_applies_the_channel_override() {
        AtomicLong now = new AtomicLong();
        ConsumerProperties consumers = new ConsumerProperties(List.of(
                new ConsumerProperties.Consumer("shop", ConsumerChannel.ECOMMERCE, "m1", "00"),
                new ConsumerProperties.Consumer("backoffice", ConsumerChannel.MERCHANT_BO, "m1", "01"),
                new ConsumerProperties.Consumer("shop", ConsumerChannel.ECOMMERCE, "m1", "02")));   // rotation: same id
        RateLimitProperties limits = new RateLimitProperties(true, 3, 1,
                Map.of(ConsumerChannel.MERCHANT_BO, new RateLimitProperties.Limit(1, 1)));
        ConsumerRateLimiter limiter = new ConsumerRateLimiter(consumers, limits, now::get);

        ConsumerPrincipal shop = principal("shop", ConsumerChannel.ECOMMERCE);
        ConsumerPrincipal backoffice = principal("backoffice", ConsumerChannel.MERCHANT_BO);
        assertThat(limiter.check(backoffice).allowed()).isTrue();
        assertThat(limiter.check(backoffice).allowed()).as("override capacity 1").isFalse();
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.check(shop).allowed()).as("default capacity 3, independent bucket").isTrue();
        }
        assertThat(limiter.check(shop).allowed()).isFalse();
        assertThatThrownBy(() -> limiter.check(principal("stranger", ConsumerChannel.ECOMMERCE)))
                .isInstanceOf(IllegalStateException.class);
    }

    private static ConsumerPrincipal principal(String id, ConsumerChannel channel) {
        return new ConsumerPrincipal(id, channel, new MerchantId("m1"));
    }

    private static RateLimitProperties bind(Map<String, String> source) {
        return new Binder(new MapConfigurationPropertySource(source))
                .bindOrCreate("payment.rate-limit", RateLimitProperties.class);
    }

    private static void assertInvalid(int capacity, int refill, Map<ConsumerChannel, RateLimitProperties.Limit> channels,
                                      String expected) {
        assertThatThrownBy(() -> new RateLimitProperties(true, capacity, refill, channels))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(expected);
    }
}
