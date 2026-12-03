package com.alexis.payment.adapter.in.web.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The identity provider of the tests, standing in for Entra ID: an RSA key pair generated at runtime (no secret in the
 * repository), its public JWK set served by the JDK's HttpServer on a random loopback port (like
 * {@code AcquirerBHttpStub}), and a token builder for every kind of token the resource server must accept or refuse.
 */
public final class LocalJwtIssuer implements AutoCloseable {

    public static final String ISSUER = "https://login.test.example/00000000-test-tenant/v2.0";
    public static final String AUDIENCE = "5a5a5a5a-0000-4000-8000-000000000001";

    private final RSAKey signingKey = generate("test-key-1");
    private final RSAKey strangerKey = generate("test-key-1");   // same kid, another key pair: a forged signature
    private final HttpServer server;
    private final AtomicInteger jwksRequests = new AtomicInteger();
    private volatile boolean down;

    public LocalJwtIssuer() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            byte[] jwks = new JWKSet(signingKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/keys", exchange -> {
                jwksRequests.incrementAndGet();
                if (down) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
                exchange.close();
            });
            server.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String jwkSetUri() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/keys";
    }

    /** The key endpoint answers 503 while {@code down} (an outage of the identity provider). */
    public void down(boolean down) {
        this.down = down;
    }

    /** How many times the signing keys were requested (answered or not). */
    public int jwksRequests() {
        return jwksRequests.get();
    }

    public RSAKey publicKey() {
        return signingKey.toPublicJWK();
    }

    /** A valid application token of {@code clientId} holding {@code roles}, valid for 10 minutes. */
    public Token token(String clientId, String... roles) {
        return new Token(clientId, roles);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private static RSASSASigner rsa(RSAKey key) {
        try {
            return new RSASSASigner(key);
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey generate(String kid) {
        try {
            return new RSAKeyGenerator(2048).keyID(kid).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Claims of a token, valid by default; each method breaks one thing. */
    public final class Token {

        private final Map<String, Object> claims = new LinkedHashMap<>();

        private Token(String clientId, String[] roles) {
            Instant now = Instant.now();
            claims.put("iss", ISSUER);
            claims.put("aud", AUDIENCE);
            claims.put("azp", clientId);
            claims.put("roles", List.of(roles));
            claims.put("sub", UUID.randomUUID().toString());
            claims.put("iat", Date.from(now));
            claims.put("nbf", Date.from(now));
            claims.put("exp", Date.from(now.plusSeconds(600)));
            claims.put("jti", UUID.randomUUID().toString());
        }

        public Token claim(String name, Object value) {
            if (value == null) {
                claims.remove(name);
            } else {
                claims.put(name, value);
            }
            return this;
        }

        public Token expiredSince(long seconds) {
            // iat / nbf before exp, as any real token.
            Instant exp = Instant.now().minusSeconds(seconds);
            return claim("exp", Date.from(exp)).claim("iat", Date.from(exp.minusSeconds(600)))
                    .claim("nbf", Date.from(exp.minusSeconds(600)));
        }

        public Token notValidBeforeInSeconds(long seconds) {
            return claim("nbf", Date.from(Instant.now().plusSeconds(seconds)))
                    .claim("exp", Date.from(Instant.now().plusSeconds(seconds + 600)));
        }

        /** Correctly signed (RS256, the issuer's key). */
        public String signed() {
            return sign(rsa(signingKey), JWSAlgorithm.RS256, "test-key-1");
        }

        /** RS256 with a key the JWKS does not hold (same key id). */
        public String signedByStranger() {
            return sign(rsa(strangerKey), JWSAlgorithm.RS256, "test-key-1");
        }

        /** Unknown key id: the JWKS has no such key. */
        public String signedWithUnknownKeyId() {
            return signedWithKeyId("no-such-key");
        }

        public String signedWithKeyId(String kid) {
            return sign(rsa(signingKey), JWSAlgorithm.RS256, kid);
        }

        /** RS384 signature by the right key: only RS256 is accepted. */
        public String signedRs384() {
            return sign(rsa(signingKey), JWSAlgorithm.RS384, "test-key-1");
        }

        /** The classic key confusion: HS256 with the PUBLIC key (published in the JWKS) as the HMAC secret. */
        public String hs256WithThePublicKey() {
            try {
                return sign(new MACSigner(signingKey.toRSAPublicKey().getEncoded()), JWSAlgorithm.HS256, "test-key-1");
            } catch (JOSEException e) {
                throw new IllegalStateException(e);
            }
        }

        /** {@code alg: none}, no signature at all. */
        public String unsecured() {
            return new PlainJWT(claimsSet()).serialize();
        }

        private String sign(com.nimbusds.jose.JWSSigner signer, JWSAlgorithm alg, String kid) {
            try {
                SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(alg).keyID(kid).build(), claimsSet());
                jwt.sign(signer);
                return jwt.serialize();
            } catch (JOSEException e) {
                throw new IllegalStateException(e);
            }
        }

        private JWTClaimsSet claimsSet() {
            JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder();
            claims.forEach(builder::claim);
            return builder.build();
        }
    }
}
