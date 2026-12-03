package com.alexis.payment.adapter.in.web.security;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Claims of an access token, after the signature is verified (the algorithm is pinned to RS256 by
 * {@link JwtConsumerAuthenticationProvider}). Stops at the first failure and reports it as a bounded reason code (the
 * {@code description} of the {@link OAuth2Error}, logged and never sent to the caller):
 * <ul>
 *   <li>{@code wrong_issuer}: {@code iss} is not exactly {@link JwtProperties#issuer()} (no prefix, no case folding);</li>
 *   <li>{@code wrong_audience}: {@code aud} (string or list) does not contain {@link JwtProperties#audience()};</li>
 *   <li>{@code missing_exp} / {@code expired}: {@code exp} is required (a token that never expires is refused), valid
 *       until {@code exp} + clock skew;</li>
 *   <li>{@code not_yet_valid}: {@code nbf} (optional) is more than the clock skew in the future;</li>
 *   <li>{@code delegated_token}: an {@code scp} claim marks a token issued for a signed-in USER (delegated
 *       permissions). Only application tokens (client credentials) are accepted: a user who happens to hold the app role
 *       must not become a consumer;</li>
 *   <li>{@code not_app_token}: an {@code oid} claim that differs from {@code sub} (Microsoft: equal for app-only
 *       tokens, so a mismatch is a user token even without {@code scp}).</li>
 * </ul>
 */
public final class ConsumerJwtValidator implements OAuth2TokenValidator<Jwt> {

    private final String issuer;
    private final String audience;
    private final java.time.Duration clockSkew;
    private final Clock clock;

    public ConsumerJwtValidator(JwtProperties properties, Clock clock) {
        this.issuer = properties.issuer();
        this.audience = properties.audience();
        this.clockSkew = properties.clockSkew();
        this.clock = clock;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        if (!issuer.equals(stringClaim(jwt, "iss"))) {
            return failure("wrong_issuer");
        }
        List<String> audiences = jwt.getAudience();
        if (audiences == null || !audiences.contains(audience)) {
            return failure("wrong_audience");
        }
        Instant now = clock.instant();
        Instant expiresAt = jwt.getExpiresAt();
        if (expiresAt == null) {
            return failure("missing_exp");
        }
        if (now.isAfter(expiresAt.plus(clockSkew))) {
            return failure("expired");
        }
        Instant notBefore = jwt.getNotBefore();
        if (notBefore != null && now.plus(clockSkew).isBefore(notBefore)) {
            return failure("not_yet_valid");
        }
        if (jwt.hasClaim("scp")) {
            return failure("delegated_token");
        }
        // Entra ID: for an app-only token the subject IS the service principal's object id (oid); a user token has a
        // pairwise sub that differs from oid.
        Object oid = jwt.getClaim("oid");
        if (oid != null && !oid.equals(jwt.getClaim("sub"))) {
            return failure("not_app_token");
        }
        return OAuth2TokenValidatorResult.success();
    }

    private static String stringClaim(Jwt jwt, String name) {
        Object value = jwt.getClaim(name);
        return value instanceof String s ? s : null;
    }

    private static OAuth2TokenValidatorResult failure(String reason) {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", reason, null));
    }
}
