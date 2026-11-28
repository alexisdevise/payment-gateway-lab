package com.alexis.payment;

import com.alexis.payment.adapter.in.web.security.ConsumerChannel;
import com.alexis.payment.adapter.in.web.security.ConsumerProperties;
import com.alexis.payment.config.CryptoProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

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
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String AES_KEY = "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=";
    private static final String CHECKOUT_SHA = "180571dc3b0a005f768df736f1f36be396b48b5827f9caf4bc8352f4efdec9c6";

    @TempDir
    Path dir;

    @Test
    void azure_profile_binds_config_tree_files_and_rendered_consumers() throws IOException {
        Path secrets = Files.createDirectories(dir.resolve("secrets"));
        // Dotted file name = property path: payment.crypto.keys[azure-2026-11] (rotation = one more file).
        Files.writeString(secrets.resolve("payment.crypto.keys.azure-2026-11"), AES_KEY + "\n");
        Files.writeString(secrets.resolve("API_KEY_SHA256_CHECKOUT_WEB"), CHECKOUT_SHA + "\n");
        Path consumers = Files.writeString(dir.resolve("consumers.yml"), """
                payment:
                  consumers:
                    - id: "checkout-web"
                      channel: "ECOMMERCE"
                      merchant-id: "merchant-azure"
                      api-key-sha256: ${API_KEY_SHA256_CHECKOUT_WEB}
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

            // consumers.yml wins over "payment.consumers: []" of application.yml; the placeholder is resolved.
            var registered = context.getBean(ConsumerProperties.class).consumers();
            assertThat(registered).singleElement().satisfies(c -> {
                assertThat(c.id()).isEqualTo("checkout-web");
                assertThat(c.channel()).isEqualTo(ConsumerChannel.ECOMMERCE);
                assertThat(c.merchantId()).isEqualTo("merchant-azure");
                assertThat(c.apiKeySha256()).isEqualTo(CHECKOUT_SHA);
            });
        }
    }
}
