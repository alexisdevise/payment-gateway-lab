package com.alexis.payment.adapter.in.web.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * {@code X-Api-Key} authentication, in two states:
 * <ul>
 *   <li>{@link #unauthenticated(String)}: the presented key, built by the filter, never authenticated;</li>
 *   <li>{@link #authenticated(ConsumerPrincipal)}: built by {@link ApiKeyAuthenticationProvider} only, principal =
 *       the {@link ConsumerPrincipal}, single authority = its channel role, no credentials kept.</li>
 * </ul>
 * The key never appears in {@link #toString()} nor {@link #getName()} (logs, debug traces, exception messages).
 */
public final class ApiKeyAuthenticationToken extends AbstractAuthenticationToken {

    private final ConsumerPrincipal principal;
    private String apiKey;

    private ApiKeyAuthenticationToken(String apiKey) {
        super(List.of());
        this.principal = null;
        this.apiKey = apiKey;
        setAuthenticated(false);
    }

    private ApiKeyAuthenticationToken(ConsumerPrincipal principal) {
        super(List.of(new SimpleGrantedAuthority(principal.channel().authority())));
        this.principal = principal;
        this.apiKey = null;
        super.setAuthenticated(true);
    }

    public static ApiKeyAuthenticationToken unauthenticated(String apiKey) {
        return new ApiKeyAuthenticationToken(apiKey);
    }

    static ApiKeyAuthenticationToken authenticated(ConsumerPrincipal principal) {
        return new ApiKeyAuthenticationToken(principal);
    }

    /** The presented key (unauthenticated token only), {@code null} once erased or on an authenticated token. */
    @Override
    public String getCredentials() {
        return apiKey;
    }

    /** {@code null} until authenticated. */
    @Override
    public ConsumerPrincipal getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal == null ? "" : principal.consumerId();
    }

    /** Only the provider may authenticate a token: no way to flip a presented key to "authenticated". */
    @Override
    public void setAuthenticated(boolean authenticated) {
        if (authenticated) {
            throw new IllegalArgumentException("Use ApiKeyAuthenticationToken.authenticated(ConsumerPrincipal)");
        }
        super.setAuthenticated(false);
    }

    @Override
    public void eraseCredentials() {
        super.eraseCredentials();
        apiKey = null;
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
        return principal == null ? "ApiKeyAuthenticationToken[unauthenticated]"
                : "ApiKeyAuthenticationToken[consumer=" + principal.consumerId() + ", channel=" + principal.channel() + "]";
    }
}
