package com.alexis.payment.adapter.in.web.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTParser;
import com.nimbusds.jwt.SignedJWT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;

import java.text.ParseException;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OAuth2 client credentials (docs/adr/0009): a JWT bearer token -> the configured consumer.
 * <ol>
 *   <li>the JOSE header must say RS256 ({@code none}, HS256 and any other algorithm are refused before any key lookup:
 *       no key-confusion, no "unsecured" token); the signature is then verified against the issuer's JWKS and the claims
 *       by {@link ConsumerJwtValidator};</li>
 *   <li>the client is {@code azp} (Entra ID v2), or {@code appid} (v1) when {@code azp} is absent; it must be the
 *       {@code client-id} of a registered consumer ({@link ConsumerClientRegistry}), else 401 {@code unknown_client}.
 *       The principal, merchant included, is that consumer's configuration: a claim the client could choose never
 *       selects a merchant;</li>
 *   <li>the {@code roles} claim must hold the app role of the consumer's channel ({@link ConsumerChannel#appRole()}):
 *       without it the authentication carries no authority and every chain answers 403.</li>
 * </ol>
 * Failures are {@link BearerAuthenticationException}s whose message is a reason code, never the token nor a claim.
 */
public class JwtConsumerAuthenticationProvider implements AuthenticationProvider {

    private static final Logger log = LoggerFactory.getLogger(JwtConsumerAuthenticationProvider.class);

    private final JwtDecoder decoder;
    /** True while the last key lookup failed: the transitions are logged, not every refused token. */
    private final AtomicBoolean keysDown = new AtomicBoolean();
    private final ConsumerClientRegistry clients;

    public JwtConsumerAuthenticationProvider(JwtDecoder decoder, ConsumerClientRegistry clients) {
        this.decoder = decoder;
        this.clients = clients;
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        String token = ((BearerTokenAuthenticationToken) authentication).getToken();
        requireRs256(token);
        Jwt jwt = decode(token);

        String clientId = clientIdOf(jwt);
        ConsumerPrincipal principal = clients.find(clientId)
                .orElseThrow(() -> new BearerAuthenticationException("unknown_client", clientId));
        return new ConsumerJwtAuthenticationToken(principal, rolesOf(jwt).contains(principal.channel().appRole()));
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return BearerTokenAuthenticationToken.class.isAssignableFrom(authentication);
    }

    private static void requireRs256(String token) {
        JWT parsed;
        try {
            parsed = JWTParser.parse(token);
        } catch (ParseException | RuntimeException e) {
            throw new BearerAuthenticationException("malformed");
        }
        if (!(parsed instanceof SignedJWT signed) || !JWSAlgorithm.RS256.equals(signed.getHeader().getAlgorithm())) {
            throw new BearerAuthenticationException("unsupported_alg");
        }
    }

    private Jwt decode(String token) {
        try {
            Jwt jwt = decoder.decode(token);
            if (keysDown.compareAndSet(true, false)) {
                log.info("JWT signing keys available again");
            }
            return jwt;
        } catch (JwtValidationException e) {
            throw new BearerAuthenticationException(reasonOf(e.getErrors()));
        } catch (BadJwtException e) {
            // Bad signature, unknown key id, claims that do not even form a token (e.g. exp before iat).
            throw new BearerAuthenticationException("invalid_token");
        } catch (JwtException e) {
            Throwable keySourceFailure = keySourceFailure(e);
            if (keySourceFailure == null) {
                throw new BearerAuthenticationException("invalid_token");
            }
            if (keySourceFailure instanceof RateLimitReachedException) {
                // The key id is unknown to the cached set and a refetch is not allowed yet: the endpoint is down only
                // if the last fetch said so.
                throw new BearerAuthenticationException(keysDown.get() ? "jwks_unavailable" : "invalid_token");
            }
            // The signing keys could not be fetched (and no cached set is left): the token cannot be checked.
            if (keysDown.compareAndSet(false, true)) {
                // The cause class only (never its message: it may quote the URL or a response body).
                log.warn("JWT signing keys unavailable ({})", (keySourceFailure.getCause() != null
                        ? keySourceFailure.getCause() : keySourceFailure).getClass().getName());
            }
            throw new BearerAuthenticationException("jwks_unavailable");
        }
    }

    /** The {@link KeySourceException} in the cause chain (key lookup failed), {@code null} for any other failure. */
    private static Throwable keySourceFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof KeySourceException) {
                return t;
            }
        }
        return null;
    }

    private static String reasonOf(Collection<org.springframework.security.oauth2.core.OAuth2Error> errors) {
        return errors.stream().map(org.springframework.security.oauth2.core.OAuth2Error::getDescription)
                .filter(d -> d != null && d.matches("[a-z_]{1,32}")).findFirst().orElse("invalid_token");
    }

    /** {@code azp} first (Entra ID v2), {@code appid} (v1) only when there is no {@code azp}. */
    private static String clientIdOf(Jwt jwt) {
        Object azp = jwt.getClaim("azp");
        Object client = azp != null ? azp : jwt.getClaim("appid");
        return client instanceof String s ? s : null;
    }

    private static List<String> rolesOf(Jwt jwt) {
        Object roles = jwt.getClaim("roles");
        if (roles instanceof Collection<?> values) {
            return values.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        return List.of();
    }
}
