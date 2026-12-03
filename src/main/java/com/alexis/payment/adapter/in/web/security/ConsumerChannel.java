package com.alexis.payment.adapter.in.web.security;

/**
 * The two kinds of consumer applications, each restricted to its own URL space. The restriction itself is enforced by
 * one Spring Security filter chain per channel ({@code config.ApiSecurityConfiguration}): a consumer authenticated
 * with this channel holds the {@link #authority()} that its chain requires.
 */
public enum ConsumerChannel {
    /** Checkout front/back: may only authorize and read payments. */
    ECOMMERCE("/api/v1/checkout/**", "payments.authorize"),
    /** Merchant back-office: may only capture, void, refund and read payments. */
    MERCHANT_BO("/api/v1/merchant/**", "payments.manage");

    private final String pathPattern;
    private final String appRole;

    ConsumerChannel(String pathPattern, String appRole) {
        this.pathPattern = pathPattern;
        this.appRole = appRole;
    }

    /**
     * Entra ID app role (value of the {@code roles} claim of a client-credentials token) that a consumer of this
     * channel must hold: {@code payments.authorize} for ECOMMERCE, {@code payments.manage} for MERCHANT_BO.
     */
    public String appRole() {
        return appRole;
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
