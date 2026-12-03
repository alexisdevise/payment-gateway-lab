package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsumerClientRegistryTest {

    private static final String HASH = "0".repeat(64);

    private static ConsumerProperties.Consumer consumer(String id, ConsumerChannel channel, String merchant,
                                                        String hash, String clientId) {
        return new ConsumerProperties.Consumer(id, channel, merchant, hash, clientId);
    }

    private static ConsumerProperties props(ConsumerProperties.Consumer... consumers) {
        return new ConsumerProperties(List.of(consumers));
    }

    @Test
    void a_client_id_maps_to_its_consumer_with_the_merchant_of_the_entry() {
        ConsumerClientRegistry registry = ConsumerClientRegistry.of(props(
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", null, "client-1"),
                consumer("backoffice", ConsumerChannel.MERCHANT_BO, "merchant-b", null, "client-2")), false);

        assertThat(registry.find("client-2")).contains(
                new ConsumerPrincipal("backoffice", ConsumerChannel.MERCHANT_BO, new MerchantId("merchant-b")));
        assertThat(registry.find("client-1")).hasValueSatisfying(p -> assertThat(p.merchantId().value()).isEqualTo("merchant-a"));
    }

    @Test
    void lookup_is_exact_and_null_safe() {
        ConsumerClientRegistry registry = ConsumerClientRegistry.of(props(
                consumer("c", ConsumerChannel.ECOMMERCE, "m", null, "Client-1")), false);

        assertThat(registry.find("client-1")).as("case-sensitive").isEmpty();
        assertThat(registry.find("Client-1 ")).isEmpty();
        assertThat(registry.find("")).isEmpty();
        assertThat(registry.find(null)).isEmpty();
    }

    @Test
    void outside_local_api_key_hashes_are_refused_and_the_message_does_not_show_the_hash() {
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "m", HASH, "client-1")), false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("payment.consumers[0] (checkout-web)")
                .hasMessageContaining("api-key-sha256 is only accepted in profile local")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(HASH));
    }

    @Test
    void outside_local_every_consumer_needs_a_client_id() {
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "m", null, null)), false))
                .hasMessageContaining("payment.consumers[0] (checkout-web): client-id is required");
    }

    @Test
    void in_local_the_client_id_is_optional_and_hashes_are_fine() {
        ConsumerClientRegistry registry = ConsumerClientRegistry.of(props(
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "m", HASH, null),
                consumer("backoffice", ConsumerChannel.MERCHANT_BO, "m", HASH, "client-2")), true);

        assertThat(registry.isEmpty()).isFalse();
        assertThat(registry.find("client-2")).isPresent();
    }

    @Test
    void a_registry_without_client_ids_is_empty() {
        assertThat(ConsumerClientRegistry.of(props(
                consumer("checkout-web", ConsumerChannel.ECOMMERCE, "m", HASH, null)), true).isEmpty()).isTrue();
    }

    @Test
    void a_client_id_cannot_serve_two_consumers_nor_an_id_two_entries() {
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("a", ConsumerChannel.ECOMMERCE, "m", null, "client-1"),
                consumer("b", ConsumerChannel.MERCHANT_BO, "m", null, "client-1")), false))
                .hasMessageContaining("payment.consumers[1] (b): client-id already used");
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("a", ConsumerChannel.ECOMMERCE, "m", null, "client-1"),
                consumer("a", ConsumerChannel.ECOMMERCE, "m", null, "client-2")), false))
                .hasMessageContaining("payment.consumers[1] (a): same id as an earlier entry");
    }

    @Test
    void incomplete_entries_fail_the_startup() {
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(), false))
                .hasMessageContaining("at least one consumer");
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer(" ", ConsumerChannel.ECOMMERCE, "m", null, "c")), false)).hasMessageContaining("id is required");
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("a", null, "m", null, "c")), false)).hasMessageContaining("channel is required");
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("a", ConsumerChannel.ECOMMERCE, "", null, "c")), false)).hasMessageContaining("merchant-id is required");
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("a", ConsumerChannel.ECOMMERCE, "m", null, " ")), true)).hasMessageContaining("client-id must not be blank");
        assertThatThrownBy(() -> ConsumerClientRegistry.of(props(
                consumer("a", ConsumerChannel.ECOMMERCE, "m", null, " c")), true)).hasMessageContaining("client-id must not be blank");
    }
}
