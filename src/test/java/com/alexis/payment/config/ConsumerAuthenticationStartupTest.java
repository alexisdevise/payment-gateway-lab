package com.alexis.payment.config;

import com.alexis.payment.PaymentGatewayApplication;
import com.alexis.payment.adapter.in.web.security.ApiKeyAuthenticationProvider;
import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerClientRegistry;
import com.alexis.payment.adapter.in.web.security.ConsumerJwtDecoders;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.adapter.in.web.security.JwtProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Which authentication methods the consumer chains get, and what fails the startup (docs/adr/0009): outside profile
 * {@code local} JWT is mandatory and API keys are refused (a configured hash is an error, not an ignored value); in
 * {@code local} API keys work, JWT is optional but must be complete and mapped to a consumer.
 */
@Testcontainers
class ConsumerAuthenticationStartupTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String HASH = "0".repeat(64);
    private static final JwtProperties JWT = new JwtProperties("https://login.test.example/t/v2.0", "5a5a5a5a-0000-4000-8000-000000000002",
            URI.create("https://login.test.example/t/discovery/v2.0/keys"), Duration.ofSeconds(60));
    private static final JwtProperties NO_JWT = new JwtProperties(null, null, null, Duration.ofSeconds(60));

    private static ConsumerProperties consumers(String hash, String clientId) {
        return new ConsumerProperties(List.of(new ConsumerProperties.Consumer("checkout-web", ConsumerChannel.ECOMMERCE,
                "merchant-a", hash, clientId)));
    }

    private static ApiSecurityConfiguration.ConsumerAuthentication build(boolean local, ConsumerProperties consumers,
                                                                         JwtProperties jwt) {
        MockEnvironment environment = new MockEnvironment().withProperty("management.server.port", "8081")
                .withProperty("server.port", "8080");
        if (local) {
            environment.setActiveProfiles("local");
        }
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        if (local) {
            beans.registerSingleton("apiKeys", new ApiKeyAuthenticationProvider(consumers));
        }
        if (jwt.enabled()) {
            beans.registerSingleton("decoder", ConsumerJwtDecoders.create(jwt, Clock.systemUTC()));
        }
        ObjectProvider<ApiKeyAuthenticationProvider> apiKeys = beans.getBeanProvider(ApiKeyAuthenticationProvider.class);
        ObjectProvider<JwtDecoder> decoder = beans.getBeanProvider(JwtDecoder.class);
        // The registry bean of PaymentConfiguration (checks the consumers in every mode).
        ConsumerClientRegistry clients = new PaymentConfiguration(environment).consumerClientRegistry(consumers, environment);
        return new ApiSecurityConfiguration(environment).consumerAuthentication(environment, clients, jwt, apiKeys, decoder);
    }

    @Test
    void outside_local_only_jwt_is_accepted() {
        ApiSecurityConfiguration.ConsumerAuthentication authentication = build(false, consumers(null, "client-1"), JWT);

        assertThat(authentication.apiKeys()).isNull();
        assertThat(authentication.jwt()).isNotNull();
    }

    @Test
    void outside_local_the_jwt_settings_are_required() {
        assertThatThrownBy(() -> build(false, consumers(null, "client-1"), NO_JWT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("payment.security.jwt.issuer, audience and jwk-set-uri are required outside profile local");
    }

    @Test
    void outside_local_an_api_key_hash_fails_the_startup() {
        assertThatThrownBy(() -> build(false, consumers(HASH, "client-1"), JWT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("api-key-sha256 is only accepted in profile local")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(HASH));
        assertThatThrownBy(() -> build(false, consumers(HASH, null), JWT)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void outside_local_a_consumer_without_client_id_fails_the_startup() {
        assertThatThrownBy(() -> build(false, consumers(null, null), JWT)).hasMessageContaining("client-id is required");
    }

    @Test
    void in_local_api_keys_work_alone_or_next_to_jwt() {
        ApiSecurityConfiguration.ConsumerAuthentication keysOnly = build(true, consumers(HASH, null), NO_JWT);
        assertThat(keysOnly.apiKeys()).isNotNull();
        assertThat(keysOnly.jwt()).isNull();

        ApiSecurityConfiguration.ConsumerAuthentication both = build(true, consumers(HASH, "client-1"), JWT);
        assertThat(both.apiKeys()).isNotNull();
        assertThat(both.jwt()).isNotNull();
    }

    @Test
    void in_local_an_entry_with_a_client_id_and_no_hash_is_jwt_only_and_one_with_neither_fails() {
        ConsumerProperties mixed = new ConsumerProperties(List.of(
                new ConsumerProperties.Consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", HASH, null),
                new ConsumerProperties.Consumer("backoffice", ConsumerChannel.MERCHANT_BO, "merchant-a", null, "client-2")));

        ApiSecurityConfiguration.ConsumerAuthentication authentication = build(true, mixed, JWT);

        assertThat(authentication.apiKeys()).isNotNull();
        assertThat(authentication.jwt()).isNotNull();
        assertThatThrownBy(() -> build(true, consumers(null, null), JWT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("api-key-sha256");
    }

    @Test
    void in_local_jwt_and_client_ids_go_together() {
        assertThatThrownBy(() -> build(true, consumers(HASH, "client-1"), NO_JWT))
                .hasMessageContaining("client-id is set but payment.security.jwt.* is not configured");
        assertThatThrownBy(() -> build(true, consumers(HASH, null), JWT))
                .hasMessageContaining("no consumer has a client-id");
    }

    /** The real startup path: outside local, a consumer file that still carries an API key hash does not start. */
    @Test
    void the_application_does_not_start_outside_local_with_an_api_key_hash() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PaymentGatewayApplication.class)
                .web(WebApplicationType.SERVLET)
                .run("--server.port=0", "--management.server.port=0",
                        "--payment.crypto.keys.k1=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
                        "--payment.consumers[0].id=checkout-web",
                        "--payment.consumers[0].channel=ECOMMERCE",
                        "--payment.consumers[0].merchant-id=merchant-demo",
                        "--payment.consumers[0].client-id=11111111-aaaa-4aaa-8aaa-111111111111",
                        "--payment.consumers[0].api-key-sha256=180571dc3b0a005f768df736f1f36be396b48b5827f9caf4bc8352f4efdec9c6",
                        "--payment.security.jwt.issuer=https://login.test.example/t/v2.0",
                        "--payment.security.jwt.audience=5a5a5a5a-0000-4000-8000-000000000002",
                        "--payment.security.jwt.jwk-set-uri=https://login.test.example/t/discovery/v2.0/keys",
                        "--payment.reconciliation.enabled=false",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword()).close())
                .rootCause().hasMessageContaining("api-key-sha256 is only accepted in profile local")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("180571dc"));
    }
}
