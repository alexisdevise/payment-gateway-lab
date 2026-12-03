package com.alexis.payment.adapter.in.web.security;

import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.net.MalformedURLException;
import java.time.Clock;
import java.time.Duration;

/**
 * The decoder of the access tokens: signing keys from {@link JwtProperties#jwkSetUri()} (no OIDC discovery), algorithm
 * pinned to RS256, claims checked by {@link ConsumerJwtValidator}. Building it makes no network call. The key source
 * ({@link JwksSettings}) is what keeps the issuer's availability and a flood of forged tokens apart:
 * <ul>
 *   <li>cached for 1 h, refreshed ahead of expiry in the background (a refresh is bounded to 15 s);</li>
 *   <li>rate limited: a token with an unknown key id may trigger a refetch at most once per 30 s, whatever the number
 *       of such tokens (50 random key ids = one fetch);</li>
 *   <li>outage tolerant: when the endpoint is down the last good key set keeps being served for 6 h, so valid tokens
 *       are still accepted;</li>
 *   <li>the retriever has explicit connect / read timeouts and a response size limit, and follows no redirect.</li>
 * </ul>
 */
public final class ConsumerJwtDecoders {

    private ConsumerJwtDecoders() {
    }

    /** Cache and transport settings of the key source. */
    public record JwksSettings(Duration cacheTtl, Duration refreshTimeout, Duration minRefetchInterval,
                               Duration outageTolerance, boolean refreshAhead, int connectTimeoutMillis,
                               int readTimeoutMillis, int sizeLimitBytes) {

        public static final JwksSettings DEFAULT = new JwksSettings(Duration.ofHours(1), Duration.ofSeconds(15),
                Duration.ofSeconds(30), Duration.ofHours(6), true, 2_000, 5_000, 100 * 1024);
    }

    public static JwtDecoder create(JwtProperties properties, Clock clock) {
        return create(properties, clock, JwksSettings.DEFAULT);
    }

    public static JwtDecoder create(JwtProperties properties, Clock clock, JwksSettings settings) {
        try {
            var retriever = new DefaultResourceRetriever(settings.connectTimeoutMillis(),
                    settings.readTimeoutMillis(), settings.sizeLimitBytes(), false);
            var source = JWKSourceBuilder.<SecurityContext>create(properties.jwkSetUri().toURL(), retriever)
                    .cache(settings.cacheTtl().toMillis(), settings.refreshTimeout().toMillis())
                    .rateLimited(settings.minRefetchInterval().toMillis())
                    .outageTolerant(settings.outageTolerance().toMillis())
                    .refreshAheadCache(settings.refreshAhead())
                    .build();
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(source)
                    .jwsAlgorithm(SignatureAlgorithm.RS256).build();
            decoder.setJwtValidator(new ConsumerJwtValidator(properties, clock));
            return decoder;
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("payment.security.jwt.jwk-set-uri is not a valid URL", e);
        }
    }
}
