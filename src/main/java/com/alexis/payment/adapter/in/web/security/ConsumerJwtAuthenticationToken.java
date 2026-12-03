package com.alexis.payment.adapter.in.web.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * Result of a validated JWT bearer token: the principal is the {@link ConsumerPrincipal} configured for the token's
 * client (same type as an API key consumer, so controllers, BOLA checks and the rate limiter do not change). The
 * channel authority is granted only when the token holds the channel's app role
 * ({@link ConsumerChannel#appRole()}); without it the token is authenticated but holds no authority, so every chain
 * answers 403. Built by {@link JwtConsumerAuthenticationProvider} only; the token itself is not kept.
 */
public final class ConsumerJwtAuthenticationToken extends AbstractAuthenticationToken {

    private final ConsumerPrincipal principal;
    private final boolean roleGranted;

    ConsumerJwtAuthenticationToken(ConsumerPrincipal principal, boolean roleGranted) {
        super(roleGranted ? List.of(new SimpleGrantedAuthority(principal.channel().authority())) : List.of());
        this.principal = principal;
        this.roleGranted = roleGranted;
        super.setAuthenticated(true);
    }

    /** Whether the token carried the app role of the consumer's channel. */
    public boolean roleGranted() {
        return roleGranted;
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public ConsumerPrincipal getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.consumerId();
    }

    @Override
    public void setAuthenticated(boolean authenticated) {
        if (authenticated) {
            throw new IllegalArgumentException("Authenticated by the provider only");
        }
        super.setAuthenticated(false);
    }

    @Override
    public boolean equals(Object other) {
        return this == other;
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }

    @Override
    public String toString() {
        return "ConsumerJwtAuthenticationToken[consumer=" + principal.consumerId() + ", channel="
                + principal.channel() + ", role=" + roleGranted + "]";
    }
}
