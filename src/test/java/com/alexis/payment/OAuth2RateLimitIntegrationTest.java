package com.alexis.payment;

import com.alexis.payment.adapter.in.web.security.LocalJwtIssuer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rate limit per consumer keeps running behind the JWT authentication (docs/adr/0009): the principal of a token is
 * the same {@code ConsumerPrincipal} as an API key's, so one bucket per consumer id, a 429 {@code rate_limited} +
 * {@code Retry-After}, and neither a refused token (401) nor a missing role (403) consumes a token of the bucket.
 * Tiny buckets (3 tokens, 1 per second); without the {@code local} profile.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.crypto.keys.dev-2026-11=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        "payment.reconciliation.enabled=false",
        "payment.rate-limit.capacity=3",
        "payment.rate-limit.refill-per-second=1"})
class OAuth2RateLimitIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    static final LocalJwtIssuer ISSUER = new LocalJwtIssuer();
    static final String SHOP = "11111111-aaaa-4aaa-8aaa-111111111111";
    static final String BYSTANDER = "13131313-aaaa-4aaa-8aaa-131313131313";
    static final int CAPACITY = 3;
    static final int MAX_ATTEMPTS = 40;

    @DynamicPropertySource
    static void oauth2(DynamicPropertyRegistry registry) {
        registry.add("payment.security.jwt.issuer", () -> LocalJwtIssuer.ISSUER);
        registry.add("payment.security.jwt.audience", () -> LocalJwtIssuer.AUDIENCE);
        registry.add("payment.security.jwt.jwk-set-uri", ISSUER::jwkSetUri);
        String[][] consumers = {{"checkout-web", SHOP}, {"checkout-bystander", BYSTANDER}};
        for (int i = 0; i < consumers.length; i++) {
            String[] c = consumers[i];
            String prefix = "payment.consumers[" + i + "].";
            registry.add(prefix + "id", () -> c[0]);
            registry.add(prefix + "channel", () -> "ECOMMERCE");
            registry.add(prefix + "merchant-id", () -> "merchant-demo");
            registry.add(prefix + "client-id", () -> c[1]);
        }
    }

    @AfterAll
    static void stopIssuer() {
        ISSUER.close();
    }

    @LocalServerPort
    int serverPort;

    @Test
    void a_token_consumer_over_its_limit_gets_429_and_the_bystander_is_not_affected() throws Exception {
        // 401 and 403 first: they must not spend the tokens of the consumer they claim to be.
        for (int i = 0; i < 15; i++) {
            assertThat(get(ISSUER.token(SHOP, "payments.authorize").expiredSince(300).signed()).statusCode()).isEqualTo(401);
            assertThat(get(ISSUER.token(SHOP, "payments.manage").signed()).statusCode()).as("missing role").isEqualTo(403);
        }

        int accepted = 0;
        HttpResponse<String> limited = null;
        for (int i = 0; i < MAX_ATTEMPTS && limited == null; i++) {
            HttpResponse<String> response = get(ISSUER.token(SHOP, "payments.authorize").signed());
            if (response.statusCode() == 429) {
                limited = response;
            } else {
                assertThat(response.statusCode()).as("authenticated, nothing to find").isEqualTo(404);
                accepted++;
            }
        }

        assertThat(limited).isNotNull();
        assertThat(accepted).as("the whole bucket, refused calls cost nothing").isBetween(CAPACITY, CAPACITY + 2);
        assertThat(limited.headers().firstValue("Retry-After")).hasValueSatisfying(
                v -> assertThat(Long.parseLong(v)).isGreaterThanOrEqualTo(1));
        assertThat(limited.body()).contains("\"code\":\"rate_limited\"");
        assertThat(get(ISSUER.token(BYSTANDER, "payments.authorize").signed()).statusCode())
                .as("another consumer has its own bucket").isEqualTo(404);
    }

    private HttpResponse<String> get(String token) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + serverPort + "/api/v1/checkout/payments/" + UUID.randomUUID()))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
