package com.alexis.payment.adapter.in.web.webhook;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * A webhook delivery whose signature was verified for one PSP. Single authority {@value #AUTHORITY}: no consumer
 * channel role, so it opens nothing but the webhook endpoint (the other chains authenticate with their own filter and
 * never see this token: no security context is kept between requests).
 */
public final class PspWebhookAuthenticationToken extends AbstractAuthenticationToken {

    public static final String ROLE = "PSP_WEBHOOK";
    public static final String AUTHORITY = "ROLE_" + ROLE;

    private final String pspCode;

    private PspWebhookAuthenticationToken(String pspCode) {
        super(List.of(new SimpleGrantedAuthority(AUTHORITY)));
        this.pspCode = pspCode;
        super.setAuthenticated(true);
    }

    /** Only the webhook filter builds it, after the signature check. */
    static PspWebhookAuthenticationToken verified(String pspCode) {
        return new PspWebhookAuthenticationToken(pspCode);
    }

    @Override
    public Object getCredentials() {
        return null; // the signature is never kept
    }

    @Override
    public String getPrincipal() {
        return pspCode;
    }

    @Override
    public void setAuthenticated(boolean authenticated) {
        if (authenticated) {
            throw new IllegalArgumentException("Built authenticated by the webhook filter only");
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
        return "PspWebhookAuthenticationToken[psp=" + pspCode + "]";
    }
}
