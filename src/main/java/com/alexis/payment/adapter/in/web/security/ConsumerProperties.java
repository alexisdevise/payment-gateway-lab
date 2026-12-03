package com.alexis.payment.adapter.in.web.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.List;

/**
 * Registered consumer applications. Who they are (id, channel, merchant) is plain configuration, and so is the
 * optional {@code client-id}: the OAuth2 client (Entra ID app registration) whose JWT bearer tokens authenticate as
 * this consumer, matched on the {@code azp} / {@code appid} claim (see {@link JwtConsumerAuthenticationProvider}: the
 * merchant always comes from this entry, never from a claim). Only the SHA-256 of each API key is configured
 * ({@code local} profile only, K8s Secret in real deployments), so a config leak does not leak usable keys.
 */
@ConfigurationProperties(prefix = "payment")
public record ConsumerProperties(List<Consumer> consumers) {

    public ConsumerProperties {
        consumers = consumers == null ? List.of() : List.copyOf(consumers);
    }

    /** {@code clientId}: OAuth2 client of the JWT chains (optional); {@code apiKeySha256}: profile {@code local} only. */
    public record Consumer(String id, ConsumerChannel channel, String merchantId, String apiKeySha256,
                           String clientId) {

        /** The constructor Boot binds (a record with a second constructor needs it named). */
        @ConstructorBinding
        public Consumer {
        }

        /** API key consumer without OAuth2 client. */
        public Consumer(String id, ConsumerChannel channel, String merchantId, String apiKeySha256) {
            this(id, channel, merchantId, apiKeySha256, null);
        }
    }
}
