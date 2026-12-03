package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real signatures against a real JWKS endpoint (the local issuer): what the provider accepts, and why it refuses. */
@ExtendWith(OutputCaptureExtension.class)
class JwtConsumerAuthenticationProviderTest {

    private static final String SHOP = "11111111-aaaa-4aaa-8aaa-111111111111";
    private static final String BACKOFFICE = "22222222-bbbb-4bbb-8bbb-222222222222";

    private static LocalJwtIssuer issuer;
    private static JwtConsumerAuthenticationProvider provider;

    @BeforeAll
    static void start() {
        issuer = new LocalJwtIssuer();
        JwtDecoder decoder = ConsumerJwtDecoders.create(new JwtProperties(LocalJwtIssuer.ISSUER,
                LocalJwtIssuer.AUDIENCE, URI.create(issuer.jwkSetUri()), Duration.ofSeconds(60)), Clock.systemUTC());
        provider = new JwtConsumerAuthenticationProvider(decoder, ConsumerClientRegistry.of(new ConsumerProperties(List.of(
                new ConsumerProperties.Consumer("checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", null, SHOP),
                new ConsumerProperties.Consumer("backoffice", ConsumerChannel.MERCHANT_BO, "merchant-b", null,
                        BACKOFFICE))), false));
    }

    @AfterAll
    static void stop() {
        issuer.close();
    }

    private static Authentication authenticate(String token) {
        return provider.authenticate(new BearerTokenAuthenticationToken(token));
    }

    private static String reasonOf(String token) {
        return ((BearerAuthenticationException) catchThrowable(token)).reason();
    }

    private static Throwable catchThrowable(String token) {
        return org.assertj.core.api.Assertions.catchThrowable(() -> authenticate(token));
    }

    @Test
    void a_valid_token_gives_the_consumer_of_its_client_with_the_channel_authority() {
        Authentication result = authenticate(issuer.token(SHOP, "payments.authorize").signed());

        assertThat(result.isAuthenticated()).isTrue();
        assertThat(result.getPrincipal()).isEqualTo(
                new ConsumerPrincipal("checkout-web", ConsumerChannel.ECOMMERCE, new MerchantId("merchant-a")));
        assertThat(result.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ECOMMERCE");
        assertThat(result.getCredentials()).as("the token is not kept").isNull();
        assertThat(result.toString()).doesNotContain("eyJ");
    }

    @Test
    void the_merchant_is_the_configured_one_whatever_a_claim_says() {
        String token = issuer.token(SHOP, "payments.authorize").claim("merchant_id", "merchant-b")
                .claim("merchant", "merchant-b").claim("tid", "merchant-b").signed();

        assertThat(((ConsumerPrincipal) authenticate(token).getPrincipal()).merchantId())
                .isEqualTo(new MerchantId("merchant-a"));
    }

    @Test
    void azp_is_the_client_and_appid_is_only_the_fallback_when_azp_is_absent() {
        // v1 token: appid only.
        String v1 = issuer.token(BACKOFFICE, "payments.manage").claim("azp", null).claim("appid", BACKOFFICE).signed();
        assertThat(((ConsumerPrincipal) authenticate(v1).getPrincipal()).consumerId()).isEqualTo("backoffice");

        // Both present: azp wins, a known appid cannot override an unknown azp.
        String both = issuer.token("unknown-client", "payments.authorize").claim("appid", SHOP).signed();
        assertThat(((BearerAuthenticationException) catchThrowable(both)).reason()).isEqualTo("unknown_client");

        // Neither: no client.
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("azp", null).signed()))
                .isEqualTo("unknown_client");
        // Not a string.
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("azp", List.of(SHOP)).signed()))
                .isEqualTo("unknown_client");
    }

    @Test
    void an_unknown_client_is_named_for_the_log_only_after_the_signature_was_verified() {
        BearerAuthenticationException known = (BearerAuthenticationException) catchThrowable(
                issuer.token("33333333-cccc-4ccc-8ccc-333333333333", "payments.authorize").signed());
        assertThat(known.reason()).isEqualTo("unknown_client");
        assertThat(known.clientId()).isEqualTo("33333333-cccc-4ccc-8ccc-333333333333");

        BearerAuthenticationException forged = (BearerAuthenticationException) catchThrowable(
                issuer.token("33333333-cccc-4ccc-8ccc-333333333333", "payments.authorize").signedByStranger());
        assertThat(forged.reason()).isEqualTo("invalid_token");
        assertThat(forged.clientId()).as("nothing of an untrusted token").isNull();
    }

    @Test
    void the_app_role_of_the_channel_is_what_grants_the_authority() {
        for (String[] roles : new String[][]{{}, {"payments.manage"}, {"Payments.Authorize"}, {"payments.authorize.x"}}) {
            Authentication result = authenticate(issuer.token(SHOP, roles).signed());
            assertThat(result.isAuthenticated()).isTrue();
            assertThat(result.getAuthorities()).as(String.join(",", roles)).isEmpty();
            assertThat(((ConsumerJwtAuthenticationToken) result).roleGranted()).isFalse();
        }
        // The manage consumer needs payments.manage, payments.authorize does not help.
        assertThat(authenticate(issuer.token(BACKOFFICE, "payments.authorize").signed()).getAuthorities()).isEmpty();
        assertThat(authenticate(issuer.token(BACKOFFICE, "payments.authorize", "payments.manage").signed())
                .getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_MERCHANT_BO");
    }

    @Test
    void a_roles_claim_of_the_wrong_shape_grants_nothing() {
        assertThat(authenticate(issuer.token(SHOP).claim("roles", "payments.authorize").signed()).getAuthorities())
                .as("a string is not a list of roles").isEmpty();
        assertThat(authenticate(issuer.token(SHOP).claim("roles", null).signed()).getAuthorities()).isEmpty();
        assertThat(authenticate(issuer.token(SHOP).claim("roles", List.of(1, true, "payments.authorize")).signed())
                .getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ECOMMERCE");
    }

    @Test
    void only_rs256_is_accepted_and_every_forgery_is_refused() {
        LocalJwtIssuer.Token token = issuer.token(SHOP, "payments.authorize");

        assertThat(reasonOf(token.unsecured())).isEqualTo("unsupported_alg");
        assertThat(reasonOf(token.hs256WithThePublicKey())).isEqualTo("unsupported_alg");
        assertThat(reasonOf(token.signedRs384())).isEqualTo("unsupported_alg");
        assertThat(reasonOf(token.signedByStranger())).isEqualTo("invalid_token");
        assertThat(reasonOf(token.signedWithUnknownKeyId())).isEqualTo("invalid_token");
        assertThat(reasonOf(withTamperedPayload(token.signed()))).isEqualTo("invalid_token");
    }

    @Test
    void garbage_is_malformed() {
        for (String garbage : new String[]{"x", "a.b", "a.b.c", "....", "eyJhbGciOiJSUzI1NiJ9.e30."}) {
            assertThat(reasonOf(garbage)).as("[" + garbage + "]").isIn("malformed", "unsupported_alg");
        }
    }

    @Test
    void claim_failures_carry_their_reason() {
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").expiredSince(120).signed())).isEqualTo("expired");
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("iss", "https://other.example/").signed()))
                .isEqualTo("wrong_issuer");
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("aud", "other-audience").signed()))
                .isEqualTo("wrong_audience");
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("exp", null).signed())).isEqualTo("missing_exp");
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").notValidBeforeInSeconds(300).signed()))
                .isEqualTo("not_yet_valid");
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("scp", "user_impersonation").signed()))
                .isEqualTo("delegated_token");
        assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").claim("sub", "pairwise-user")
                .claim("oid", "user-object-id").signed())).isEqualTo("not_app_token");
        // app-only: sub == oid
        assertThat(authenticate(issuer.token(SHOP, "payments.authorize").claim("sub", "sp-1").claim("oid", "sp-1")
                .signed()).isAuthenticated()).isTrue();
    }

    @Test
    void a_failure_never_contains_the_token_nor_a_claim() {
        String token = issuer.token(SHOP, "payments.authorize").claim("custom", "claim-value-xyz").expiredSince(600).signed();

        Throwable failure = catchThrowable(token);

        assertThat(failure).isInstanceOf(BearerAuthenticationException.class);
        assertThat(failure.getMessage()).isEqualTo("expired").doesNotContain(token).doesNotContain("claim-value-xyz");
        assertThat(failure.getCause()).isNull();
    }

    @Test
    void an_unreachable_key_set_refuses_the_token() {
        JwtDecoder down = ConsumerJwtDecoders.create(new JwtProperties(LocalJwtIssuer.ISSUER, LocalJwtIssuer.AUDIENCE,
                URI.create("http://127.0.0.1:1/keys"), Duration.ofSeconds(60)), Clock.systemUTC());
        JwtConsumerAuthenticationProvider offline = new JwtConsumerAuthenticationProvider(down,
                ConsumerClientRegistry.of(new ConsumerProperties(List.of(new ConsumerProperties.Consumer(
                        "checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", null, SHOP))), false));

        assertThatThrownBy(() -> offline.authenticate(new BearerTokenAuthenticationToken(
                issuer.token(SHOP, "payments.authorize").signed())))
                .isInstanceOf(BearerAuthenticationException.class).hasMessage("jwks_unavailable");
    }

    @Test
    void building_the_decoder_makes_no_network_call() {
        int before = issuer.jwksRequests();

        ConsumerJwtDecoders.create(new JwtProperties(LocalJwtIssuer.ISSUER, LocalJwtIssuer.AUDIENCE,
                URI.create(issuer.jwkSetUri()), Duration.ofSeconds(60)), Clock.systemUTC());

        assertThat(issuer.jwksRequests()).as("the application starts without the issuer").isEqualTo(before);
    }

    @Test
    void fifty_tokens_with_unknown_key_ids_cost_at_most_one_key_set_fetch() {
        authenticate(issuer.token(SHOP, "payments.authorize").signed());   // keys loaded
        int before = issuer.jwksRequests();

        for (int i = 0; i < 50; i++) {
            assertThat(reasonOf(issuer.token(SHOP, "payments.authorize").signedWithKeyId("kid-" + UUID.randomUUID())))
                    .isEqualTo("invalid_token");
        }

        assertThat(issuer.jwksRequests() - before).as("rate limited refetch").isLessThanOrEqualTo(1);
    }

    @Test
    void valid_tokens_are_still_accepted_when_the_key_endpoint_goes_down_after_the_cache_expired() throws Exception {
        try (LocalJwtIssuer own = new LocalJwtIssuer()) {
            // Short TTLs so that the test can outlive the cache; the production defaults are 1 h / 6 h.
            JwtDecoder decoder = ConsumerJwtDecoders.create(new JwtProperties(LocalJwtIssuer.ISSUER,
                    LocalJwtIssuer.AUDIENCE, URI.create(own.jwkSetUri()), Duration.ofSeconds(60)), Clock.systemUTC(),
                    new ConsumerJwtDecoders.JwksSettings(Duration.ofSeconds(1), Duration.ofSeconds(1),
                            Duration.ofMillis(100), Duration.ofMinutes(5), false, 1_000, 1_000, 100 * 1024));
            JwtConsumerAuthenticationProvider resilient = new JwtConsumerAuthenticationProvider(decoder,
                    ConsumerClientRegistry.of(new ConsumerProperties(List.of(new ConsumerProperties.Consumer(
                            "checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", null, SHOP))), false));
            String token = own.token(SHOP, "payments.authorize").signed();
            assertThat(resilient.authenticate(new BearerTokenAuthenticationToken(token)).isAuthenticated()).isTrue();

            own.down(true);
            Thread.sleep(1_500);   // past the cache TTL
            int before = own.jwksRequests();

            assertThat(resilient.authenticate(new BearerTokenAuthenticationToken(token)).isAuthenticated())
                    .as("served from the last good key set").isTrue();
            assertThat(own.jwksRequests()).as("it did try the endpoint").isGreaterThan(before);
        }
    }

    @Test
    void an_unreachable_key_set_is_logged_once_with_the_cause_class_not_once_per_token(CapturedOutput output) {
        JwtDecoder down = ConsumerJwtDecoders.create(new JwtProperties(LocalJwtIssuer.ISSUER, LocalJwtIssuer.AUDIENCE,
                URI.create("http://127.0.0.1:1/keys"), Duration.ofSeconds(60)), Clock.systemUTC());
        JwtConsumerAuthenticationProvider offline = new JwtConsumerAuthenticationProvider(down,
                ConsumerClientRegistry.of(new ConsumerProperties(List.of(new ConsumerProperties.Consumer(
                        "checkout-web", ConsumerChannel.ECOMMERCE, "merchant-a", null, SHOP))), false));

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> offline.authenticate(new BearerTokenAuthenticationToken(
                    issuer.token(SHOP, "payments.authorize").signed()))).hasMessage("jwks_unavailable");
        }

        assertThat(output.getAll()).containsOnlyOnce("JWT signing keys unavailable (");
        assertThat(output.getAll()).doesNotContain("127.0.0.1:1");
    }

    @Test
    void it_only_supports_bearer_tokens() {
        assertThat(provider.supports(BearerTokenAuthenticationToken.class)).isTrue();
        assertThat(provider.supports(ApiKeyAuthenticationToken.class)).isFalse();
    }

    /** Valid header and signature of one token, the payload of another: the signature no longer matches. */
    private String withTamperedPayload(String token) {
        String[] parts = token.split("\\.");
        String other = issuer.token(SHOP, "payments.authorize", "payments.manage").claim("sub", "someone-else").signed()
                .split("\\.")[1];
        return parts[0] + "." + other + "." + parts[2];
    }
}
