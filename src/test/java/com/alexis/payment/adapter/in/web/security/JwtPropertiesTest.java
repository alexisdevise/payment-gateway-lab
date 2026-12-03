package com.alexis.payment.adapter.in.web.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtPropertiesTest {

    private static final String ISSUER = "https://login.test.example/t/v2.0";
    private static final URI KEYS = URI.create("https://login.test.example/t/discovery/v2.0/keys");

    @Test
    void nothing_set_means_jwt_is_off_with_the_default_skew() {
        JwtProperties off = new JwtProperties(null, null, null, Duration.ofSeconds(60));

        assertThat(off.enabled()).isFalse();
        assertThat(off.clockSkew()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void all_three_values_turn_it_on() {
        assertThat(new JwtProperties(ISSUER, "5a5a5a5a-0000-4000-8000-0000000000aa", KEYS, Duration.ofSeconds(60)).enabled()).isTrue();
    }

    @Test
    void an_api_uri_audience_with_a_v2_issuer_is_refused_because_no_token_would_match() {
        assertThatThrownBy(() -> new JwtProperties(ISSUER, "api://payment-api", KEYS, Duration.ofSeconds(60)))
                .hasMessageContaining("payment.security.jwt.audience").hasMessageContaining("client id (GUID)");
        assertThatThrownBy(() -> new JwtProperties(ISSUER, "API://payment-api", KEYS, Duration.ofSeconds(60)))
                .hasMessageContaining("payment.security.jwt.audience");
        // v1 issuers (sts.windows.net) do use the application ID URI.
        assertThat(new JwtProperties("https://sts.windows.net/t/", "api://payment-api", KEYS, Duration.ofSeconds(60))
                .enabled()).isTrue();
    }

    @Test
    void a_partial_configuration_fails_and_names_the_missing_value() {
        assertThatThrownBy(() -> new JwtProperties(ISSUER, null, KEYS, Duration.ofSeconds(60)))
                .hasMessageContaining("payment.security.jwt.audience");
        assertThatThrownBy(() -> new JwtProperties(null, "5a5a5a5a-0000-4000-8000-0000000000aa", KEYS, Duration.ofSeconds(60)))
                .hasMessageContaining("payment.security.jwt.issuer");
        assertThatThrownBy(() -> new JwtProperties(ISSUER, "5a5a5a5a-0000-4000-8000-0000000000aa", null, Duration.ofSeconds(60)))
                .hasMessageContaining("payment.security.jwt.jwk-set-uri");
        assertThatThrownBy(() -> new JwtProperties(" ", "5a5a5a5a-0000-4000-8000-0000000000aa", KEYS, Duration.ofSeconds(60)))
                .as("a blank value is a missing value").hasMessageContaining("payment.security.jwt.issuer");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://login.test.example/keys", "ftp://login.test.example/keys", "https:///keys",
            "https://user:pw@login.test.example/keys", "https://login.test.example/keys#f",
            "http://localhost.evil.example/keys", "file:///keys"})
    void the_jwk_set_uri_must_be_https_with_a_host(String uri) {
        assertThatThrownBy(() -> new JwtProperties(ISSUER, "5a5a5a5a-0000-4000-8000-0000000000aa", URI.create(uri), Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payment.security.jwt.jwk-set-uri");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:8099/keys", "http://127.0.0.1:8099/keys"})
    void plain_http_is_for_the_loopback_only(String uri) {
        assertThat(new JwtProperties(ISSUER, "5a5a5a5a-0000-4000-8000-0000000000aa", URI.create(uri), Duration.ofSeconds(60)).enabled()).isTrue();
    }

    @Test
    void the_clock_skew_is_between_zero_and_five_minutes() {
        assertThat(new JwtProperties(null, null, null, Duration.ZERO).clockSkew()).isZero();
        assertThat(new JwtProperties(null, null, null, Duration.ofMinutes(5)).clockSkew())
                .isEqualTo(Duration.ofMinutes(5));
        for (Duration bad : new Duration[]{Duration.ofSeconds(-1), Duration.ofMinutes(5).plusSeconds(1), null}) {
            assertThatThrownBy(() -> new JwtProperties(null, null, null, bad))
                    .hasMessageContaining("payment.security.jwt.clock-skew");
        }
    }
}
