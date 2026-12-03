package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * OAuth2 client id ({@code azp} / {@code appid} of a token) -> consumer, built from the {@code client-id} of
 * {@code payment.consumers} and checked at startup: each entry has an id, a channel and a merchant, a client id is
 * used by one entry only (two entries would make the mapping ambiguous), and a consumer id is not shared by two
 * entries (the rate limit bucket and the audit logs are keyed by it; API key rotation, which repeats an id, does not
 * exist in this mode). The merchant is the entry's, never a claim.
 *
 * <p>Outside profile {@code local} ({@code apiKeysAllowed} false) every entry must have a {@code client-id} (an entry
 * without could never authenticate: a mistake, not a feature) and none may carry an {@code api-key-sha256}: API keys are
 * not accepted there, so a configured hash is a leftover that must be removed, not silently ignored.
 */
public final class ConsumerClientRegistry {

    private final Map<String, ConsumerPrincipal> byClientId;

    private ConsumerClientRegistry(Map<String, ConsumerPrincipal> byClientId) {
        this.byClientId = Map.copyOf(byClientId);
    }

    public static ConsumerClientRegistry of(ConsumerProperties properties, boolean apiKeysAllowed) {
        if (properties.consumers().isEmpty()) {
            throw new IllegalStateException("payment.consumers must define at least one consumer");
        }
        Map<String, ConsumerPrincipal> byClientId = new HashMap<>();
        Set<String> consumerIds = new HashSet<>();
        for (int i = 0; i < properties.consumers().size(); i++) {
            ConsumerProperties.Consumer c = properties.consumers().get(i);
            String entry = "payment.consumers[" + i + "]";
            if (c.id() == null || c.id().isBlank()) {
                throw new IllegalStateException(entry + ": id is required");
            }
            entry += " (" + c.id() + ")";
            if (c.channel() == null) {
                throw new IllegalStateException(entry + ": channel is required (ECOMMERCE or MERCHANT_BO)");
            }
            if (c.merchantId() == null || c.merchantId().isBlank()) {
                throw new IllegalStateException(entry + ": merchant-id is required");
            }
            if (!apiKeysAllowed) {
                if (c.apiKeySha256() != null && !c.apiKeySha256().isBlank()) {
                    throw new IllegalStateException(entry + ": api-key-sha256 is only accepted in profile local "
                            + "(API keys are refused elsewhere: remove it and authenticate with an OAuth2 client)");
                }
                if (!consumerIds.add(c.id())) {
                    throw new IllegalStateException(entry + ": same id as an earlier entry");
                }
            }
            if (c.clientId() == null) {
                if (!apiKeysAllowed) {
                    throw new IllegalStateException(entry + ": client-id is required (the OAuth2 client, "
                            + "azp claim, that authenticates as this consumer)");
                }
                continue;
            }
            if (c.clientId().isBlank() || !c.clientId().equals(c.clientId().strip())) {
                throw new IllegalStateException(entry + ": client-id must not be blank nor padded with spaces");
            }
            ConsumerPrincipal principal = new ConsumerPrincipal(c.id(), c.channel(), new MerchantId(c.merchantId()));
            if (byClientId.putIfAbsent(c.clientId(), principal) != null) {
                throw new IllegalStateException(entry + ": client-id already used by another consumer entry");
            }
        }
        return new ConsumerClientRegistry(byClientId);
    }

    /** The consumer of an OAuth2 client, exact match (case-sensitive, as Entra ID issues the claim). */
    public Optional<ConsumerPrincipal> find(String clientId) {
        return clientId == null ? Optional.empty() : Optional.ofNullable(byClientId.get(clientId));
    }

    public boolean isEmpty() {
        return byClientId.isEmpty();
    }
}
