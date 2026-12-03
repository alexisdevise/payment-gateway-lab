package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyAuthenticationProviderTest {

    private static final String CHECKOUT_KEY = "unit-checkout-key";
    private static final String BACKOFFICE_KEY = "unit-backoffice-key";

    private final ApiKeyAuthenticationProvider provider = new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of(
            new ConsumerProperties.Consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", sha256(CHECKOUT_KEY)),
            new ConsumerProperties.Consumer("backoffice", ConsumerChannel.MERCHANT_BO, "merchant-b", sha256(BACKOFFICE_KEY)))));

    @Test
    void a_registered_key_gives_its_consumer_and_its_channel_role_only() {
        Authentication result = provider.authenticate(ApiKeyAuthenticationToken.unauthenticated(BACKOFFICE_KEY));

        assertThat(result.isAuthenticated()).isTrue();
        assertThat(result.getPrincipal()).isEqualTo(
                new ConsumerPrincipal("backoffice", ConsumerChannel.MERCHANT_BO, new MerchantId("merchant-b")));
        assertThat(result.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_MERCHANT_BO");
        assertThat(result.getCredentials()).as("the key is not kept once authenticated").isNull();
    }

    @Test
    void an_unknown_or_empty_key_is_bad_credentials_without_the_key_in_the_message() {
        for (String key : new String[]{"unit-unknown-key", "", CHECKOUT_KEY + " "}) {
            assertThatThrownBy(() -> provider.authenticate(ApiKeyAuthenticationToken.unauthenticated(key)))
                    .isInstanceOf(BadCredentialsException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(CHECKOUT_KEY).doesNotContain("unit-unknown"));
        }
    }

    @Test
    void a_presented_key_never_shows_and_cannot_be_flipped_to_authenticated() {
        ApiKeyAuthenticationToken presented = ApiKeyAuthenticationToken.unauthenticated(CHECKOUT_KEY);

        assertThat(presented.isAuthenticated()).isFalse();
        assertThat(presented.toString()).doesNotContain(CHECKOUT_KEY);
        assertThat(presented.getName()).doesNotContain(CHECKOUT_KEY);
        assertThatThrownBy(() -> presented.setAuthenticated(true)).isInstanceOf(IllegalArgumentException.class);
        presented.eraseCredentials();
        assertThat(presented.getCredentials()).isNull();
    }

    @Test
    void no_consumer_fails_fast() {
        assertThatThrownBy(() -> new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of())))
                .hasMessage("payment.consumers must define at least one consumer");
    }

    @Test
    void the_same_id_may_hold_two_keys_during_a_rotation() {
        ApiKeyAuthenticationProvider rotating = new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of(
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", sha256("old-key")),
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", sha256("new-key")))));

        for (String key : new String[]{"old-key", "new-key"}) {
            assertThat(((ConsumerPrincipal) rotating.authenticate(ApiKeyAuthenticationToken.unauthenticated(key))
                    .getPrincipal()).consumerId()).isEqualTo("checkout-web");
        }
    }

    @Test
    void the_same_id_with_another_channel_or_merchant_fails_fast_without_the_hash() {
        String hash = sha256("some-key");
        for (ConsumerProperties.Consumer second : List.of(
                consumer("checkout-web", ConsumerChannel.MERCHANT_BO, "merchant-a", sha256("k2")),
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-b", sha256("k2")))) {
            assertThatThrownBy(() -> new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of(
                    consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", hash), second))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("payment.consumers[1] (checkout-web)")
                    .hasMessageContaining("different channel or merchant-id")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(hash).doesNotContain(sha256("k2")));
        }
    }

    @Test
    void two_entries_sharing_a_key_hash_fail_fast_without_the_hash_in_the_message() {
        String shared = sha256(CHECKOUT_KEY);
        for (String secondId : new String[]{"backoffice", "checkout-web"}) {
            assertThatThrownBy(() -> new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of(
                    consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", shared),
                    // upper case: the same hash spelled differently is still the same key
                    consumer(secondId, ConsumerChannel.MERCHANT_BO, "merchant-b", shared.toUpperCase())))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("payment.consumers[1] (" + secondId + ")")
                    .hasMessageContaining("already used")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContainIgnoringCase(shared));
        }
    }

    @Test
    void a_malformed_hash_fails_fast_without_the_value_in_the_message() {
        String full = sha256(CHECKOUT_KEY);
        for (String hash : new String[]{full.substring(0, 62), full + "00", "zz" + full.substring(2), "", null}) {
            assertThatThrownBy(() -> new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of(
                    consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", hash)))))
                    .as(String.valueOf(hash))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("payment.consumers[0] (checkout-web): api-key-sha256 must be a SHA-256 in hex "
                            + "(64 hex characters)");
        }
    }

    @Test
    void missing_id_channel_or_merchant_fails_fast() {
        String hash = sha256(CHECKOUT_KEY);
        assertThatThrownBy(() -> provider(consumer(null, ConsumerChannel.ECOMMERCE, "merchant-a", hash)))
                .hasMessage("payment.consumers[0]: id is required");
        assertThatThrownBy(() -> provider(consumer(" ", ConsumerChannel.ECOMMERCE, "merchant-a", hash)))
                .hasMessage("payment.consumers[0]: id is required");
        assertThatThrownBy(() -> provider(consumer("c", null, "merchant-a", hash)))
                .hasMessage("payment.consumers[0] (c): channel is required (ECOMMERCE or MERCHANT_BO)");
        assertThatThrownBy(() -> provider(consumer("c", ConsumerChannel.ECOMMERCE, null, hash)))
                .hasMessage("payment.consumers[0] (c): merchant-id is required");
        assertThatThrownBy(() -> provider(consumer("c", ConsumerChannel.ECOMMERCE, "", hash)))
                .hasMessage("payment.consumers[0] (c): merchant-id is required");
    }

    private static ApiKeyAuthenticationProvider provider(ConsumerProperties.Consumer consumer) {
        return new ApiKeyAuthenticationProvider(new ConsumerProperties(List.of(consumer)));
    }

    private static ConsumerProperties.Consumer consumer(String id, ConsumerChannel channel, String merchant, String hash) {
        return new ConsumerProperties.Consumer(id, channel, merchant, hash);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
