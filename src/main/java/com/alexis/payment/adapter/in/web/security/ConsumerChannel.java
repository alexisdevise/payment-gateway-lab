package com.alexis.payment.adapter.in.web.security;

/**
 * The two kinds of consumer applications, each restricted to its own URL space. The restriction itself is enforced by
 * one Spring Security filter chain per channel ({@code config.ApiSecurityConfiguration}): a consumer authenticated
 * with this channel holds the {@link #authority()} that its chain requires.
 */
public enum ConsumerChannel {
    /** Checkout front/back: may only authorize and read payments. */
    ECOMMERCE("/api/v1/checkout/**"),
    /** Merchant back-office: may only capture, void, refund and read payments. */
    MERCHANT_BO("/api/v1/merchant/**");

    private final String pathPattern;

    ConsumerChannel(String pathPattern) {
        this.pathPattern = pathPattern;
    }

    /** URL space of the channel (Spring {@code PathPattern} syntax), the {@code securityMatcher} of its chain. */
    public String pathPattern() {
        return pathPattern;
    }

    /** Granted authority of the consumers of this channel: {@code ROLE_ECOMMERCE}, {@code ROLE_MERCHANT_BO}. */
    public String authority() {
        return "ROLE_" + role();
    }

    /** Role name as {@code hasRole(..)} expects it (without the {@code ROLE_} prefix). */
    public String role() {
        return name();
    }
}
