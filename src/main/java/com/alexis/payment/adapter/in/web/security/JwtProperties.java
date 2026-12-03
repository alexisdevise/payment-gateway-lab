package com.alexis.payment.adapter.in.web.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

/**
 * {@code payment.security.jwt.*} (documented in application.yml): validation of the OAuth2 client-credentials access
 * tokens (JWT bearer, ADR-0009). Validated at startup: a bad value fails the boot, not the first call. Either nothing
 * is set (JWT authentication off, only allowed in profile {@code local}), or all three of issuer, audience and
 * jwk-set-uri.
 *
 * @param issuer     exact value of the {@code iss} claim (Entra ID v2: {@code https://login.microsoftonline.com/<tenant>/v2.0})
 * @param audience   value the {@code aud} claim must contain. Entra ID v2 access tokens carry the API's CLIENT ID (a
 *                   GUID) as {@code aud}, never its {@code api://} application ID URI (that form belongs to v1 tokens):
 *                   an issuer ending in {@code /v2.0} with an {@code api://} audience fails the startup, as it would
 *                   refuse every token
 * @param jwkSetUri  signing keys (JWKS) endpoint. No OIDC discovery: the application starts without network (Entra ID v2:
 *                   {@code https://login.microsoftonline.com/<tenant>/discovery/v2.0/keys}). https required, plain
 *                   http only for localhost / 127.0.0.1 (local issuer of the tests)
 * @param clockSkew  tolerance on {@code exp} and {@code nbf}, default 60 s, at most {@link #MAX_CLOCK_SKEW}
 */
@ConfigurationProperties(prefix = "payment.security.jwt")
public record JwtProperties(String issuer, String audience, URI jwkSetUri,
                            @DefaultValue("60s") Duration clockSkew) {

    public static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(5);

    private static final Set<String> PLAIN_HTTP_HOSTS = Set.of("localhost", "127.0.0.1");

    public JwtProperties {
        if (issuer != null && issuer.isBlank()) {
            issuer = null;
        }
        if (audience != null && audience.isBlank()) {
            audience = null;
        }
        if (clockSkew == null || clockSkew.isNegative() || clockSkew.compareTo(MAX_CLOCK_SKEW) > 0) {
            throw new IllegalArgumentException("payment.security.jwt.clock-skew must be between 0 and "
                    + MAX_CLOCK_SKEW);
        }
        if (enabled(issuer, audience, jwkSetUri)) {
            require(issuer != null, "issuer");
            require(audience != null, "audience");
            require(jwkSetUri != null, "jwk-set-uri");
            if (issuer.endsWith("/v2.0") && audience.toLowerCase(Locale.ROOT).startsWith("api://")) {
                throw new IllegalArgumentException("payment.security.jwt.audience: a v2.0 issuer puts the API's client "
                        + "id (GUID) in aud, not an api:// URI: no token would ever match");
            }
            requireValidJwkSetUri(jwkSetUri);
        }
    }

    /** JWT authentication is configured (at least one of the three required values is set; all are then required). */
    public boolean enabled() {
        return enabled(issuer, audience, jwkSetUri);
    }

    private static boolean enabled(String issuer, String audience, URI jwkSetUri) {
        return issuer != null || audience != null || jwkSetUri != null;
    }

    private static void require(boolean present, String name) {
        if (!present) {
            throw new IllegalArgumentException("payment.security.jwt." + name
                    + " is required (issuer, audience and jwk-set-uri go together)");
        }
    }

    private static void requireValidJwkSetUri(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "payment.security.jwt.jwk-set-uri must be an absolute URL with a host, no user info or fragment");
        }
        boolean https = scheme.equals("https");
        boolean localPlainHttp = scheme.equals("http") && PLAIN_HTTP_HOSTS.contains(host);
        if (!https && !localPlainHttp) {
            throw new IllegalArgumentException(
                    "payment.security.jwt.jwk-set-uri must use https (plain http only for localhost / 127.0.0.1)");
        }
    }
}
