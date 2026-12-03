package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Minimal service-to-service authentication: {@code X-Api-Key} -> consumer -> channel role + merchant scope.
 * Deliberately simple for a lab, and profile {@code local} only: everywhere else consumers authenticate with OAuth2
 * client credentials ({@link JwtConsumerAuthenticationProvider}, docs/adr/0009) and this bean does not exist.
 *
 * <p>Only the SHA-256 of each key is configured ({@link ConsumerProperties}); the presented key is hashed and compared
 * to every registered hash in constant time, without early exit, so neither the match position nor a common prefix
 * leaks through timing. A failure is a {@link BadCredentialsException} whose message never contains the key.
 *
 * <p>The registry is checked at startup (fails the boot): at least one consumer, each with an id, a channel, a
 * merchant and either a 32-byte hash or an OAuth2 {@code client-id} (an entry with only a client id is skipped here:
 * it uses the bearer token chain), and no hash shared by two entries.
 *
 * <p>Registered as a bean: that alone makes Boot's {@code UserDetailsServiceAutoConfiguration} back off (no in-memory
 * user, no generated password in the log), see {@code ApiSecurityIntegrationTest}.
 */
public class ApiKeyAuthenticationProvider implements AuthenticationProvider {

    private static final int SHA256_BYTES = 32;

    private final List<RegisteredConsumer> consumers;

    public ApiKeyAuthenticationProvider(ConsumerProperties properties) {
        // Fail fast: without any registered consumer every call would be rejected, which looks like an outage.
        if (properties.consumers().isEmpty()) {
            throw new IllegalStateException("payment.consumers must define at least one consumer");
        }
        List<RegisteredConsumer> registered = new ArrayList<>();
        Set<String> hashes = new HashSet<>();
        Map<String, ConsumerPrincipal> byId = new HashMap<>();
        for (int i = 0; i < properties.consumers().size(); i++) {
            ConsumerProperties.Consumer c = properties.consumers().get(i);
            RegisteredConsumer consumer = validated(i, c);
            if (consumer == null) {
                continue;   // an OAuth2 client without API key (JWT only): nothing to register here
            }
            // One key = one consumer: a shared hash would authenticate as whichever entry comes last. The same id
            // may appear twice (old + new key during a rotation), the same key may not.
            if (!hashes.add(HexFormat.of().formatHex(consumer.keyHash()))) {
                throw new IllegalStateException("payment.consumers[" + i + "] (" + c.id()
                        + "): api-key-sha256 already used by another consumer entry");
            }
            // Rotation entries of one id must agree: the rate limit bucket and the audit logs are keyed by the id.
            ConsumerPrincipal known = byId.putIfAbsent(c.id(), consumer.principal());
            if (known != null && !known.equals(consumer.principal())) {
                throw new IllegalStateException("payment.consumers[" + i + "] (" + c.id()
                        + "): same id as an earlier entry with a different channel or merchant-id");
            }
            registered.add(consumer);
        }
        this.consumers = List.copyOf(registered);
    }

    /** Messages name the entry and the consumer id, never the hash value. */
    private static RegisteredConsumer validated(int index, ConsumerProperties.Consumer c) {
        String entry = "payment.consumers[" + index + "]";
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
        if ((c.apiKeySha256() == null || c.apiKeySha256().isBlank()) && c.clientId() != null) {
            return null;   // authenticates with its OAuth2 client only (ConsumerClientRegistry)
        }
        byte[] hash;
        try {
            hash = c.apiKeySha256() == null ? null : HexFormat.of().parseHex(c.apiKeySha256());
        } catch (IllegalArgumentException e) {
            hash = null;
        }
        if (hash == null || hash.length != SHA256_BYTES) {
            throw new IllegalStateException(entry + ": api-key-sha256 must be a SHA-256 in hex (64 hex characters)");
        }
        return new RegisteredConsumer(hash, new ConsumerPrincipal(c.id(), c.channel(), new MerchantId(c.merchantId())));
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        String apiKey = ((ApiKeyAuthenticationToken) authentication).getCredentials();
        if (apiKey == null) {
            throw new BadCredentialsException("Invalid API key");
        }
        byte[] presented = sha256(apiKey);
        ConsumerPrincipal match = null;
        for (RegisteredConsumer consumer : consumers) {
            // Constant-time comparison, and no early exit, to avoid timing oracles.
            if (MessageDigest.isEqual(consumer.keyHash(), presented)) {
                match = consumer.principal();
            }
        }
        if (match == null) {
            throw new BadCredentialsException("Invalid API key");
        }
        return ApiKeyAuthenticationToken.authenticated(match);
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return ApiKeyAuthenticationToken.class.isAssignableFrom(authentication);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record RegisteredConsumer(byte[] keyHash, ConsumerPrincipal principal) {
    }
}
