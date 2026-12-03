package com.alexis.payment.adapter.in.web.security;

import org.springframework.security.core.AuthenticationException;

/**
 * A bearer token that authenticates nobody. {@code reason} is a bounded code for the WARN log ({@code malformed},
 * {@code unsupported_alg}, {@code invalid_token} (bad signature, unknown key id, unreadable claims), {@code expired}, {@code not_yet_valid}, {@code missing_exp},
 * {@code wrong_issuer}, {@code wrong_audience}, {@code delegated_token}, {@code unknown_client},
 * {@code jwks_unavailable}); the HTTP body says the same thing in every case (no oracle). The message is the reason:
 * never the token, never a claim. {@code clientId} (the {@code azp} / {@code appid} of a token whose signature was
 * verified) is only set for {@code unknown_client}.
 */
public class BearerAuthenticationException extends AuthenticationException {

    private final String reason;
    private final String clientId;

    public BearerAuthenticationException(String reason) {
        this(reason, null);
    }

    public BearerAuthenticationException(String reason, String clientId) {
        super(reason);
        this.reason = reason;
        this.clientId = clientId;
    }

    public String reason() {
        return reason;
    }

    /** Client of a signature-verified token, {@code null} when the token was not (fully) trusted. */
    public String clientId() {
        return clientId;
    }
}
