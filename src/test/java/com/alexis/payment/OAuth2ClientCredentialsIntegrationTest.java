package com.alexis.payment;

import com.alexis.payment.adapter.in.web.security.ApiKeyAuthenticationProvider;
import com.alexis.payment.adapter.in.web.security.LocalJwtIssuer;
import com.alexis.payment.adapter.out.crypto.AesGcmPayloadCipher;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFilter;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OAuth2 client credentials (JWT resource server, docs/adr/0009) end to end, through HTTP and a real PostgreSQL, WITHOUT
 * the {@code local} profile (as in AKS): tokens minted by a local issuer ({@link LocalJwtIssuer}: runtime RSA key pair,
 * JWKS served over HTTP) for four clients, one ECOMMERCE and one MERCHANT_BO consumer per merchant. Every endpoint x
 * every kind of caller, the forged and expired tokens, and API keys refused.
 *
 * <p>Class-level output capture, declared before the Spring extension (the WARN logs are part of the contract).
 */
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.crypto.keys.dev-2026-11=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
        // The demo PSP contracts (merchant-demo, merchant-other) come with the local seed only.
        "spring.flyway.locations=classpath:db/migration,classpath:db/seed,classpath:db/callback",
        "payment.reconciliation.enabled=false"})
class OAuth2ClientCredentialsIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    static final LocalJwtIssuer ISSUER = new LocalJwtIssuer();

    static final String SHOP = "11111111-aaaa-4aaa-8aaa-111111111111";
    static final String OTHER_SHOP = "12121212-aaaa-4aaa-8aaa-121212121212";
    static final String BACKOFFICE = "22222222-bbbb-4bbb-8bbb-222222222222";
    static final String OTHER_BACKOFFICE = "23232323-bbbb-4bbb-8bbb-232323232323";
    static final String UNKNOWN = "99999999-eeee-4eee-8eee-999999999999";
    static final String AUTHORIZE = "payments.authorize";
    static final String MANAGE = "payments.manage";

    @DynamicPropertySource
    static void oauth2(DynamicPropertyRegistry registry) {
        registry.add("payment.security.jwt.issuer", () -> LocalJwtIssuer.ISSUER);
        registry.add("payment.security.jwt.audience", () -> LocalJwtIssuer.AUDIENCE);
        registry.add("payment.security.jwt.jwk-set-uri", ISSUER::jwkSetUri);
        String[][] consumers = {
                {"checkout-web", "ECOMMERCE", "merchant-demo", SHOP},
                {"checkout-other", "ECOMMERCE", "merchant-other", OTHER_SHOP},
                {"merchant-backoffice", "MERCHANT_BO", "merchant-demo", BACKOFFICE},
                {"other-merchant-backoffice", "MERCHANT_BO", "merchant-other", OTHER_BACKOFFICE}};
        for (int i = 0; i < consumers.length; i++) {
            String[] c = consumers[i];
            String prefix = "payment.consumers[" + i + "].";
            registry.add(prefix + "id", () -> c[0]);
            registry.add(prefix + "channel", () -> c[1]);
            registry.add(prefix + "merchant-id", () -> c[2]);
            registry.add(prefix + "client-id", () -> c[3]);
        }
    }

    @AfterAll
    static void stopIssuer() {
        ISSUER.close();
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @Autowired
    AesGcmPayloadCipher cipher;
    @Autowired
    ApplicationContext context;
    @Autowired
    FilterChainProxy filterChainProxy;
    @LocalServerPort
    int serverPort;

    // ------------------------------------------------------------------ BOLA / channel matrix

    enum Endpoint {
        CHECKOUT_AUTHORIZE(true, false),
        CHECKOUT_GET(true, false),
        MERCHANT_CAPTURE(false, true),
        MERCHANT_VOID(false, true),
        MERCHANT_REFUND(false, true),
        MERCHANT_GET(false, false);

        final boolean ecommerce;
        final boolean mutates;

        Endpoint(boolean ecommerce, boolean mutates) {
            this.ecommerce = ecommerce;
            this.mutates = mutates;
        }
    }

    enum Caller {
        NO_TOKEN, EXPIRED, WRONG_ISSUER, WRONG_AUDIENCE, ALG_NONE, HS256_FORGED_WITH_THE_PUBLIC_KEY, WRONG_KEY,
        UNKNOWN_CLIENT, DELEGATED_USER_TOKEN, MISSING_ROLE, OTHER_CHANNEL_ROLE, OTHER_CHANNEL, OTHER_MERCHANT, OWNER
    }

    static Stream<Arguments> everyEndpointTimesEveryCaller() {
        return Arrays.stream(Endpoint.values())
                .flatMap(e -> Arrays.stream(Caller.values()).map(c -> Arguments.of(e, c)));
    }

    @ParameterizedTest(name = "{0} as {1}")
    @MethodSource("everyEndpointTimesEveryCaller")
    void every_endpoint_answers_each_kind_of_caller_as_expected(Endpoint endpoint, Caller caller) throws Exception {
        // The victim: a payment of merchant-demo, captured first when the endpoint needs it.
        String victimKey = newKey();
        String id = authorize(shopToken(), victimKey).body().get("payment_id").asString();
        if (endpoint == Endpoint.MERCHANT_REFUND) {
            assertThat(call(Endpoint.MERCHANT_CAPTURE, backofficeToken(), id, null).status()).isEqualTo(200);
        }
        String statusBefore = ownerView(id);

        String token = tokenOf(endpoint, caller);
        String idempotencyKey = endpoint == Endpoint.CHECKOUT_AUTHORIZE && caller != Caller.OWNER ? victimKey : newKey();
        Response result = call(endpoint, token, id, idempotencyKey);

        switch (caller) {
            case NO_TOKEN -> {
                assertProblem(result, 401, "unauthenticated");
                assertThat(result.headers().allValues("WWW-Authenticate")).containsExactly("Bearer realm=\"payment-gateway\"");
            }
            case EXPIRED, WRONG_ISSUER, WRONG_AUDIENCE, ALG_NONE, HS256_FORGED_WITH_THE_PUBLIC_KEY, WRONG_KEY,
                 UNKNOWN_CLIENT, DELEGATED_USER_TOKEN -> {
                assertProblem(result, 401, "unauthenticated");
                assertThat(result.headers().allValues("WWW-Authenticate"))
                        .containsExactly("Bearer realm=\"payment-gateway\", error=\"invalid_token\"");
                assertThat(result.rawBody()).as("no oracle, no echo").doesNotContain(token == null ? "-" : token);
            }
            case MISSING_ROLE, OTHER_CHANNEL_ROLE, OTHER_CHANNEL -> {
                assertProblem(result, 403, "wrong_channel");
                assertThat(result.headers().allValues("WWW-Authenticate")).containsExactly(
                        "Bearer realm=\"payment-gateway\", error=\"insufficient_scope\"");
            }
            case OTHER_MERCHANT -> {
                if (endpoint == Endpoint.CHECKOUT_AUTHORIZE) {
                    // Idempotency keys are scoped per merchant: a new payment of merchant-other, never a replay.
                    assertThat(result.status()).isEqualTo(201);
                    assertThat(result.headers().firstValue("Idempotent-Replayed")).contains("false");
                    assertThat(result.body().get("payment_id").asString()).isNotEqualTo(id);
                } else {
                    // 404, not 403: no existence oracle.
                    assertProblem(result, 404, "payment_not_found");
                }
            }
            case OWNER -> {
                assertThat(result.status()).isBetween(200, 299);
                assertThat(result.body().get("payment_id").asString()).isNotBlank();
                if (endpoint != Endpoint.CHECKOUT_AUTHORIZE) {
                    assertThat(result.body().get("payment_id").asString()).isEqualTo(id);
                }
            }
        }
        assertThat(result.headers().map()).as("stateless: no session cookie").doesNotContainKey("set-cookie");
        if (endpoint.mutates && caller != Caller.OWNER) {
            assertThat(ownerView(id)).as("refused calls change nothing").isEqualTo(statusBefore);
        }
        if (endpoint.mutates && caller == Caller.OWNER) {
            assertThat(ownerView(id)).isNotEqualTo(statusBefore);
        }
    }

    private static String tokenOf(Endpoint endpoint, Caller caller) {
        String client = endpoint.ecommerce ? SHOP : BACKOFFICE;
        String role = endpoint.ecommerce ? AUTHORIZE : MANAGE;
        String otherRole = endpoint.ecommerce ? MANAGE : AUTHORIZE;
        return switch (caller) {
            case NO_TOKEN -> null;
            case EXPIRED -> ISSUER.token(client, role).expiredSince(120).signed();
            case WRONG_ISSUER -> ISSUER.token(client, role).claim("iss", "https://login.test.example/other/v2.0").signed();
            case WRONG_AUDIENCE -> ISSUER.token(client, role).claim("aud", "other-audience").signed();
            case ALG_NONE -> ISSUER.token(client, role).unsecured();
            case HS256_FORGED_WITH_THE_PUBLIC_KEY -> ISSUER.token(client, role).hs256WithThePublicKey();
            case WRONG_KEY -> ISSUER.token(client, role).signedByStranger();
            case UNKNOWN_CLIENT -> ISSUER.token(UNKNOWN, role).signed();
            case DELEGATED_USER_TOKEN -> ISSUER.token(client, role).claim("scp", "access_as_user").signed();
            case MISSING_ROLE -> ISSUER.token(client).signed();
            case OTHER_CHANNEL_ROLE -> ISSUER.token(client, otherRole).signed();
            case OTHER_CHANNEL -> endpoint.ecommerce ? backofficeToken() : shopToken();
            case OTHER_MERCHANT -> ISSUER.token(endpoint.ecommerce ? OTHER_SHOP : OTHER_BACKOFFICE, role).signed();
            case OWNER -> ISSUER.token(client, role).signed();
        };
    }

    // ------------------------------------------------------------------ API keys are not accepted outside local

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/checkout/payments/", "/api/v1/merchant/payments/", "/api/v1/other"})
    void an_api_key_is_refused_outside_local_whatever_the_key(String path) throws Exception {
        // The demo keys of the local profile (public, gitleaks allowlist): they open nothing here.
        for (String key : new String[]{"dev-ecommerce-key-local", "dev-merchant-bo-key-change-me", "invalid"}) {
            Response result = get(path + UUID.randomUUID(), null, Map.of("X-Api-Key", key));

            assertProblem(result, 401, "unauthenticated");
            assertThat(result.headers().allValues("WWW-Authenticate")).as("no ApiKey challenge")
                    .containsExactly("Bearer realm=\"payment-gateway\"");
        }
    }

    @Test
    void the_api_key_machinery_does_not_exist_outside_local() {
        assertThat(context.getBeanNamesForType(ApiKeyAuthenticationProvider.class)).isEmpty();
        assertThat(context.getBeanNamesForType(UserDetailsService.class)).as("no default user").isEmpty();
        List<SecurityFilterChain> consumerChains = filterChainProxy.getFilterChains().subList(0, 2);
        for (SecurityFilterChain chain : consumerChains) {
            assertThat(chain.getFilters()).anyMatch(f -> f instanceof BearerTokenAuthenticationFilter)
                    .noneMatch(f -> f instanceof AuthenticationFilter);
        }
    }

    @Test
    void an_api_key_next_to_a_valid_token_changes_nothing() throws Exception {
        Response result = get("/api/v1/checkout/payments/" + UUID.randomUUID(), shopToken(),
                Map.of("X-Api-Key", "dev-merchant-bo-key-change-me"));

        assertProblem(result, 404, "payment_not_found");   // authenticated as checkout-web, nothing to find
    }

    @Test
    void the_log_names_the_reason_for_an_api_key(CapturedOutput output) throws Exception {
        get("/api/v1/checkout/payments/" + UUID.randomUUID(), null, Map.of("X-Api-Key", "secret-key-never-logged"));

        assertThat(output.getOut()).contains("401 GET /api/v1/checkout/payments/", "api_key_not_accepted")
                .doesNotContain("secret-key-never-logged");
    }

    // ------------------------------------------------------------------ token details

    @Test
    void the_merchant_comes_from_the_consumer_entry_never_from_a_claim() throws Exception {
        String token = ISSUER.token(SHOP, AUTHORIZE).claim("merchant_id", "merchant-other")
                .claim("merchant", "merchant-other").claim("tid", "merchant-other").signed();
        Response created = authorize(token, newKey());
        assertThat(created.status()).isEqualTo(201);
        String id = created.body().get("payment_id").asString();

        // Authorized as merchant-demo (its encrypted payload decrypts): visible to merchant-demo only.
        assertThat(created.body().get("status").asString()).isEqualTo("AUTHORIZED");
        assertThat(get("/api/v1/merchant/payments/" + id, backofficeToken(), Map.of()).status()).isEqualTo(200);
        assertThat(get("/api/v1/merchant/payments/" + id, otherBackofficeToken(), Map.of()).status()).isEqualTo(404);
    }

    @Test
    void the_clock_skew_is_sixty_seconds() throws Exception {
        String path = "/api/v1/checkout/payments/" + UUID.randomUUID();
        // 404 payment_not_found = authenticated and allowed, 401 = refused at the door.
        assertThat(get(path, ISSUER.token(SHOP, AUTHORIZE).expiredSince(30).signed(), Map.of()).status()).isEqualTo(404);
        assertThat(get(path, ISSUER.token(SHOP, AUTHORIZE).expiredSince(120).signed(), Map.of()).status()).isEqualTo(401);
        assertThat(get(path, ISSUER.token(SHOP, AUTHORIZE).notValidBeforeInSeconds(30).signed(), Map.of()).status())
                .isEqualTo(404);
        assertThat(get(path, ISSUER.token(SHOP, AUTHORIZE).notValidBeforeInSeconds(300).signed(), Map.of()).status())
                .isEqualTo(401);
        assertThat(get(path, ISSUER.token(SHOP, AUTHORIZE).claim("exp", null).signed(), Map.of()).status())
                .as("no exp, no entry").isEqualTo(401);
    }

    @Test
    void the_token_is_read_from_the_authorization_header_only() throws Exception {
        String id = UUID.randomUUID().toString();
        String token = shopToken();

        assertThat(get("/api/v1/checkout/payments/" + id + "?access_token=" + token, null, Map.of()).status())
                .as("query parameter").isEqualTo(401);
        assertThat(get("/api/v1/checkout/payments/" + id, null, Map.of("Authorization", "Basic " + token)).status())
                .as("another scheme").isEqualTo(401);
        Response twoTokens = get("/api/v1/checkout/payments/" + id, null, Map.of("Authorization", "Bearer " + token + " x"));
        assertThat(twoTokens.status()).isEqualTo(401);
        assertThat(twoTokens.headers().allValues("WWW-Authenticate"))
                .containsExactly("Bearer realm=\"payment-gateway\", error=\"invalid_request\"");
        assertThat(get("/api/v1/checkout/payments/" + id, null, Map.of("Authorization", "bearer " + token)).status())
                .as("the scheme is case-insensitive (RFC 9110)").isEqualTo(404);
    }

    @Test
    void the_signing_keys_are_fetched_lazily_and_cached() throws Exception {
        String path = "/api/v1/checkout/payments/" + UUID.randomUUID();
        get(path, shopToken(), Map.of());   // makes sure the keys are loaded
        int before = ISSUER.jwksRequests();

        for (int i = 0; i < 10; i++) {
            assertThat(get(path, shopToken(), Map.of()).status()).isEqualTo(404);
        }

        assertThat(ISSUER.jwksRequests() - before).as("ten tokens, no new fetch").isZero();
    }

    @Test
    void rejections_are_logged_with_their_reason_and_never_the_token_nor_its_claims(CapturedOutput output) throws Exception {
        String expired = ISSUER.token(SHOP, AUTHORIZE).claim("custom_claim", "claim-value-xyz").expiredSince(300).signed();
        String forged = ISSUER.token(SHOP, AUTHORIZE).claim("custom_claim", "claim-value-xyz").hs256WithThePublicKey();
        String unknown = ISSUER.token(UNKNOWN, AUTHORIZE).claim("custom_claim", "claim-value-xyz").signed();
        String noRole = ISSUER.token(SHOP).claim("custom_claim", "claim-value-xyz").signed();
        String path = "/api/v1/checkout/payments/" + UUID.randomUUID();

        for (String token : new String[]{expired, forged, unknown, noRole}) {
            get(path, token, Map.of());
        }

        String log = output.getAll();
        assertThat(log).contains("401 GET " + path, "(expired)", "(unsupported_alg)", "(unknown_client, client " + UNKNOWN + ")",
                "403 GET " + path, "(missing_role, consumer checkout-web)");
        for (String token : new String[]{expired, forged, unknown, noRole}) {
            for (String part : token.split("\\.")) {
                assertThat(log).as("no token segment in the log").doesNotContain(part);
            }
        }
        assertThat(log).doesNotContain("claim-value-xyz").doesNotContain("Using generated security password");
        // The payload decoded: nothing of it either (subject, jti).
        String payload = new String(Base64.getUrlDecoder().decode(expired.split("\\.")[1]), StandardCharsets.UTF_8);
        JsonNode claims = JSON.readTree(payload);
        assertThat(log).doesNotContain(claims.get("sub").asString()).doesNotContain(claims.get("jti").asString());
    }

    // ------------------------------------------------------------------ helpers

    private static String shopToken() {
        return ISSUER.token(SHOP, AUTHORIZE).signed();
    }

    private static String backofficeToken() {
        return ISSUER.token(BACKOFFICE, MANAGE).signed();
    }

    private static String otherBackofficeToken() {
        return ISSUER.token(OTHER_BACKOFFICE, MANAGE).signed();
    }

    private static void assertProblem(Response result, int status, String code) {
        assertThat(result.status()).isEqualTo(status);
        assertThat(result.headers().firstValue("Content-Type")).hasValueSatisfying(
                v -> assertThat(v).startsWith("application/problem+json"));
        assertThat(result.body().get("code").asString()).isEqualTo(code);
        assertThat(result.body().get("type").asString()).isEqualTo("urn:payment-gateway:problem:" + code);
    }

    private Response call(Endpoint endpoint, String token, String id, String idempotencyKey) throws Exception {
        return switch (endpoint) {
            case CHECKOUT_AUTHORIZE -> authorize(token, idempotencyKey);
            case CHECKOUT_GET -> get("/api/v1/checkout/payments/" + id, token, Map.of());
            case MERCHANT_CAPTURE -> post("/api/v1/merchant/payments/" + id + "/capture", token, null, "{}");
            case MERCHANT_VOID -> post("/api/v1/merchant/payments/" + id + "/void", token, null, "{}");
            case MERCHANT_REFUND -> post("/api/v1/merchant/payments/" + id + "/refund", token, idempotencyKey,
                    "{\"amount_minor\":100}");
            case MERCHANT_GET -> get("/api/v1/merchant/payments/" + id, token, Map.of());
        };
    }

    /** Status of the payment as its own merchant sees it. */
    private String ownerView(String id) throws Exception {
        Response view = get("/api/v1/merchant/payments/" + id, backofficeToken(), Map.of());
        assertThat(view.status()).isEqualTo(200);
        return view.body().get("status").asString() + "/" + view.body().path("captured_amount_minor").asString() + "/"
                + view.body().path("refunded_amount_minor").asString();
    }

    private Response authorize(String token, String idempotencyKey) throws Exception {
        return post("/api/v1/checkout/payments", token, idempotencyKey, "{\"amount_minor\":1000,\"currency\":\"EUR\","
                + "\"psp_token\":\"tok_visa_4242\",\"encrypted_consumer_payload\":\"" + payloadFor(idempotencyKey)
                + "\",\"payload_key_id\":\"dev-2026-11\"}");
    }

    private Response post(String path, String token, String idempotencyKey, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return send(request);
    }

    private Response get(String path, String token, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        headers.forEach(request::header);
        return send(request);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + serverPort + path);
    }

    private static Response send(HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.headers(), response.body());
    }

    private record Response(int status, HttpHeaders headers, String rawBody) {
        JsonNode body() {
            return JSON.readTree(rawBody);
        }
    }

    /** Encrypted for merchant-demo: authorized by merchant-demo, a decryption failure (FAILED) for anyone else. */
    private String payloadFor(String idempotencyKey) {
        byte[] aad = AesGcmPayloadCipher.associatedData(new MerchantId("merchant-demo"), new IdempotencyKey(idempotencyKey));
        return Base64.getEncoder().encodeToString(cipher.encrypt("dev-2026-11",
                "{\"order_reference\":\"ORD-OAUTH\"}".getBytes(StandardCharsets.UTF_8), aad).ciphertext());
    }

    private static String newKey() {
        return "oauth-" + UUID.randomUUID();
    }
}
