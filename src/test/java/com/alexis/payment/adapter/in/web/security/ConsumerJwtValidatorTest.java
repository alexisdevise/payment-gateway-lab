package com.alexis.payment.adapter.in.web.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class ConsumerJwtValidatorTest {

    private static final String ISSUER = "https://login.test.example/t/v2.0";
    private static final String AUDIENCE = "5a5a5a5a-0000-4000-8000-000000000002";
    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");

    private final ConsumerJwtValidator validator = new ConsumerJwtValidator(
            new JwtProperties(ISSUER, AUDIENCE, URI.create("https://login.test.example/keys"), Duration.ofSeconds(60)),
            Clock.fixed(NOW, ZoneOffset.UTC));

    /** A token that passes, adjusted by {@code change}. */
    private String reasonOf(Consumer<Jwt.Builder> change) {
        Jwt.Builder builder = Jwt.withTokenValue("not-a-real-token").header("alg", "RS256")
                .issuer(ISSUER).audience(List.of(AUDIENCE)).claim("azp", "client-1")
                .issuedAt(NOW.minusSeconds(7200)).notBefore(NOW.minusSeconds(30)).expiresAt(NOW.plusSeconds(300));
        change.accept(builder);
        OAuth2TokenValidatorResult result = validator.validate(builder.build());
        return result.hasErrors() ? result.getErrors().iterator().next().getDescription() : "ok";
    }

    @Test
    void a_valid_token_passes() {
        assertThat(reasonOf(b -> { })).isEqualTo("ok");
    }

    @Test
    void the_issuer_must_match_exactly() {
        for (String issuer : new String[]{ISSUER + "/", ISSUER.toUpperCase(), "https://login.test.example/t/v2.0x",
                "https://login.test.example/other/v2.0", "https://sts.test.example/t/"}) {
            assertThat(reasonOf(b -> b.claim("iss", issuer))).as(issuer).isEqualTo("wrong_issuer");
        }
        assertThat(reasonOf(b -> b.claims(c -> c.remove("iss")))).as("no iss").isEqualTo("wrong_issuer");
        assertThat(reasonOf(b -> b.claim("iss", List.of(ISSUER)))).as("iss is a string").isEqualTo("wrong_issuer");
    }

    @Test
    void the_audience_must_be_contained_in_aud() {
        assertThat(reasonOf(b -> b.audience(List.of("other-audience")))).isEqualTo("wrong_audience");
        assertThat(reasonOf(b -> b.audience(List.of("5a5a5a5a-0000-4000-8000-0000000000ee")))).as("no prefix match").isEqualTo("wrong_audience");
        assertThat(reasonOf(b -> b.claims(c -> c.remove("aud")))).isEqualTo("wrong_audience");
        assertThat(reasonOf(b -> b.audience(List.of("other-audience", AUDIENCE)))).as("among several").isEqualTo("ok");
        assertThat(reasonOf(b -> b.claim("aud", AUDIENCE))).as("aud as a plain string").isEqualTo("ok");
    }

    @Test
    void exp_is_required_and_checked_with_the_clock_skew() {
        assertThat(reasonOf(b -> b.claims(c -> c.remove("exp")))).isEqualTo("missing_exp");
        assertThat(reasonOf(b -> b.expiresAt(NOW.minusSeconds(61)))).isEqualTo("expired");
        assertThat(reasonOf(b -> b.expiresAt(NOW.minusSeconds(59)))).as("inside the skew").isEqualTo("ok");
        assertThat(reasonOf(b -> b.expiresAt(NOW.minusSeconds(3600)))).isEqualTo("expired");
    }

    @Test
    void nbf_is_optional_and_checked_with_the_clock_skew() {
        assertThat(reasonOf(b -> b.claims(c -> c.remove("nbf")))).isEqualTo("ok");
        assertThat(reasonOf(b -> b.notBefore(NOW.plusSeconds(61)))).isEqualTo("not_yet_valid");
        assertThat(reasonOf(b -> b.notBefore(NOW.plusSeconds(59)))).as("inside the skew").isEqualTo("ok");
    }

    @Test
    void a_delegated_user_token_is_refused_even_with_every_other_claim_right() {
        assertThat(reasonOf(b -> b.claim("scp", "access_as_user"))).isEqualTo("delegated_token");
    }

    @Test
    void oid_must_equal_sub_when_present() {
        assertThat(reasonOf(b -> b.subject("sp-1").claim("oid", "sp-1"))).as("app-only token").isEqualTo("ok");
        assertThat(reasonOf(b -> b.subject("sp-1"))).as("no oid: nothing to compare").isEqualTo("ok");
        assertThat(reasonOf(b -> b.subject("pairwise-user").claim("oid", "user-object-id"))).isEqualTo("not_app_token");
        assertThat(reasonOf(b -> b.claim("oid", "sp-1"))).as("oid without sub").isEqualTo("not_app_token");
        assertThat(reasonOf(b -> b.subject("sp-1").claim("oid", List.of("sp-1")))).as("not a string").isEqualTo("not_app_token");
    }

    @Test
    void the_error_is_a_bounded_code_not_a_claim_value() {
        Jwt jwt = Jwt.withTokenValue("secret-token-value").header("alg", "RS256").issuer("https://evil.example/")
                .audience(List.of(AUDIENCE)).expiresAt(NOW.plusSeconds(60)).build();

        OAuth2Error error = validator.validate(jwt).getErrors().iterator().next();

        assertThat(error.getErrorCode()).isEqualTo("invalid_token");
        assertThat(error.getDescription()).isEqualTo("wrong_issuer").doesNotContain("evil").doesNotContain("secret");
    }
}
