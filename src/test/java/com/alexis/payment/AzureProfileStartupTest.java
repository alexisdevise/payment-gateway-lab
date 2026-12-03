package com.alexis.payment;

import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.config.CryptoProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Profile "azure" as the Helm chart starts it: secrets as files (Spring config tree, one file per property, written
 * with a trailing newline like most tools do) and consumers rendered into a consumers.yml file. Proves the binding
 * contract of deploy/helm/payment-app without a cluster.
 */
@Testcontainers
class AzureProfileStartupTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String AES_KEY = "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=";

    @TempDir
    Path dir;

    @Test
    void azure_profile_binds_config_tree_files_and_rendered_consumers() throws IOException {
        Path secrets = Files.createDirectories(dir.resolve("secrets"));
        // Dotted file name = property path: payment.crypto.keys[azure-2026-11] (rotation = one more file).
        Files.writeString(secrets.resolve("payment.crypto.keys.azure-2026-11"), AES_KEY + "\n");
        Path consumers = Files.writeString(dir.resolve("consumers.yml"), """
                payment:
                  consumers:
                    - id: "checkout-web"
                      channel: "ECOMMERCE"
                      merchant-id: "merchant-azure"
                      client-id: "11111111-aaaa-4aaa-8aaa-111111111111"
                """);

        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(PaymentGatewayApplication.class)
                .web(WebApplicationType.NONE)
                .run("--spring.profiles.active=azure",
                        // Forward slashes and a trailing "/" required by the config tree resolver (also on Windows).
                        "--spring.config.import=optional:configtree:" + secrets.toAbsolutePath().toString().replace('\\', '/') + "/"
                                + ",optional:file:" + consumers.toAbsolutePath(),
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword())) {

            // Trailing newline trimmed by the config tree, otherwise the base64 key would not decode at startup.
            assertThat(context.getBean(CryptoProperties.class).keys()).containsExactly(
                    java.util.Map.entry("azure-2026-11", AES_KEY));

            // consumers.yml wins over "payment.consumers: []" of application.yml; its client-id is bound.
            var registered = context.getBean(ConsumerProperties.class).consumers();
            assertThat(registered).singleElement().satisfies(c -> {
                assertThat(c.id()).isEqualTo("checkout-web");
                assertThat(c.channel()).isEqualTo(ConsumerChannel.ECOMMERCE);
                assertThat(c.merchantId()).isEqualTo("merchant-azure");
                assertThat(c.clientId()).isEqualTo("11111111-aaaa-4aaa-8aaa-111111111111");
                assertThat(c.apiKeySha256()).as("no API key outside local").isNull();
            });
        }
    }

    /** The WEB application under profile azure, with what the chart renders (consumers file, jwt settings). */
    private ConfigurableApplicationContext runWeb(String... jwtArguments) throws IOException {
        Path secrets = Files.createDirectories(dir.resolve("secrets"));
        Files.writeString(secrets.resolve("payment.crypto.keys.azure-2026-11"), AES_KEY + "\n");
        Path consumers = Files.writeString(dir.resolve("consumers.yml"), """
                payment:
                  consumers:
                    - id: "checkout-web"
                      channel: "ECOMMERCE"
                      merchant-id: "merchant-azure"
                      client-id: "11111111-aaaa-4aaa-8aaa-111111111111"
                """);
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("--spring.profiles.active=azure",
                "--spring.config.import=optional:configtree:" + secrets.toAbsolutePath().toString().replace('\\', '/')
                        + "/,optional:file:" + consumers.toAbsolutePath(),
                "--server.port=0", "--management.server.port=0", "--payment.reconciliation.enabled=false",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword()));
        args.addAll(java.util.List.of(jwtArguments));
        return new SpringApplicationBuilder(PaymentGatewayApplication.class).web(WebApplicationType.SERVLET)
                .run(args.toArray(String[]::new));
    }

    @Test
    void the_web_application_does_not_start_in_azure_without_the_jwt_settings() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runWeb().close())
                .rootCause().hasMessageContaining("payment.security.jwt.issuer, audience and jwk-set-uri are required "
                        + "outside profile local");
    }

    @Test
    void the_web_application_starts_in_azure_with_a_client_id_and_the_jwt_settings() throws IOException {
        try (ConfigurableApplicationContext context = runWeb(
                "--payment.security.jwt.issuer=https://login.microsoftonline.com/00000000-0000-4000-8000-000000000000/v2.0",
                "--payment.security.jwt.audience=5a5a5a5a-0000-4000-8000-000000000001",
                "--payment.security.jwt.jwk-set-uri=https://login.microsoftonline.com/00000000-0000-4000-8000-000000000000/discovery/v2.0/keys")) {
            assertThat(context.getBeanNamesForType(com.alexis.payment.adapter.in.web.security.ApiKeyAuthenticationProvider.class))
                    .as("no API key outside local").isEmpty();
            assertThat(context.getBeanNamesForType(org.springframework.security.oauth2.jwt.JwtDecoder.class)).hasSize(1);
        }
    }
}
