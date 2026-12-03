package com.alexis.payment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.filter.CorsFilter;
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
 * The security chains without the {@code local} profile (as in AKS): no dev CORS filter, so a browser gets no
 * {@code Access-Control-Allow-Origin} even on a preflight or a 401, and the chains add no CORS handling of their own;
 * HEAD and OPTIONS without a token are 401 like any other method, with a {@code Bearer} challenge only (no API key
 * scheme: an {@code X-Api-Key} is not accepted outside {@code local}, see {@code OAuth2ClientCredentialsIntegrationTest}).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.crypto.keys.k1=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        "payment.consumers[0].id=checkout-web",
        "payment.consumers[0].channel=ECOMMERCE",
        "payment.consumers[0].merchant-id=merchant-demo",
        "payment.consumers[0].client-id=11111111-aaaa-4aaa-8aaa-111111111111",
        "payment.consumers[1].id=merchant-backoffice",
        "payment.consumers[1].channel=MERCHANT_BO",
        "payment.consumers[1].merchant-id=merchant-demo",
        "payment.consumers[1].client-id=22222222-bbbb-4bbb-8bbb-222222222222",
        // Never reached: no request here carries a token, so the keys are not fetched.
        "payment.security.jwt.issuer=https://login.test.example/t/v2.0",
        "payment.security.jwt.audience=5a5a5a5a-0000-4000-8000-000000000002",
        "payment.security.jwt.jwk-set-uri=http://127.0.0.1:9/keys",
        "payment.reconciliation.enabled=false"})
class ApiSecurityDefaultProfileTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String DEMO_ORIGIN = "http://localhost:5500";

    @LocalServerPort
    int serverPort;
    @Autowired
    FilterChainProxy filterChainProxy;

    @ParameterizedTest
    @ValueSource(strings = {"HEAD", "OPTIONS", "GET", "POST"})
    void every_method_without_a_token_is_401_on_both_channels(String method) throws Exception {
        for (String path : new String[]{"/api/v1/checkout/payments", "/api/v1/merchant/payments/" + UUID.randomUUID()}) {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri(path))
                    .method(method, HttpRequest.BodyPublishers.noBody()));

            assertThat(response.statusCode()).as(method + " " + path).isEqualTo(401);
            assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly("Bearer realm=\"payment-gateway\"");
        }
    }

    @Test
    void no_cors_headers_outside_the_local_profile() throws Exception {
        HttpResponse<String> preflight = send(HttpRequest.newBuilder(uri("/api/v1/checkout/payments"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", DEMO_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "x-api-key,content-type"));
        HttpResponse<String> rejected = send(HttpRequest.newBuilder(uri("/api/v1/checkout/payments/" + UUID.randomUUID()))
                .header("Origin", DEMO_ORIGIN));

        assertThat(preflight.statusCode()).as("no preflight handling: an OPTIONS without key").isEqualTo(401);
        for (HttpResponse<String> r : new HttpResponse[]{preflight, rejected}) {
            assertThat(r.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        }
        assertThat(rejected.statusCode()).isEqualTo(401);
    }

    @Test
    void the_security_chains_have_no_cors_filter() {
        // ecommerce, merchant, PSP webhooks, other /api/**, management, deny by default
        assertThat(filterChainProxy.getFilterChains()).hasSize(6)
                .allSatisfy((SecurityFilterChain chain) -> assertThat(chain.getFilters())
                        .noneMatch(f -> f instanceof CorsFilter));
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + serverPort + path);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
