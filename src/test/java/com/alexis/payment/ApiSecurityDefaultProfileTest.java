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
 * HEAD and OPTIONS without a key are 401 like any other method.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.crypto.keys.k1=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        "payment.consumers[0].id=checkout-web",
        "payment.consumers[0].channel=ECOMMERCE",
        "payment.consumers[0].merchant-id=merchant-demo",
        "payment.consumers[0].api-key-sha256=180571dc3b0a005f768df736f1f36be396b48b5827f9caf4bc8352f4efdec9c6",
        "payment.consumers[1].id=merchant-backoffice",
        "payment.consumers[1].channel=MERCHANT_BO",
        "payment.consumers[1].merchant-id=merchant-demo",
        "payment.consumers[1].api-key-sha256=f42484cc93a1f4e1fff048dbb7d6b1f0a8884901c4cd369a3d4a4123dc3c5799",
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
    void every_method_without_a_key_is_401_on_both_channels(String method) throws Exception {
        for (String path : new String[]{"/api/v1/checkout/payments", "/api/v1/merchant/payments/" + UUID.randomUUID()}) {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri(path))
                    .method(method, HttpRequest.BodyPublishers.noBody()));

            assertThat(response.statusCode()).as(method + " " + path).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate")).isPresent();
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
