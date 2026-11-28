package com.alexis.payment;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.identity.extensions.implementation.credential.TokenCredentialProviderOptions;
import com.azure.identity.extensions.implementation.credential.provider.TokenCredentialProvider;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Entra ID path of the "azure" profile (chart postgres.auth=entra), without Entra ID: the pgjdbc plugin
 * AzurePostgresqlAuthenticationPlugin (azure-identity-extensions) is driven by a test TokenCredential that returns a
 * fixed fake token, and a local PostgreSQL knows a role whose password is that token. The server asks for a
 * CLEARTEXT password (pg_hba "password"), as Azure Database for PostgreSQL does for Entra ID tokens.
 * <p>
 * Proves: the plugin sends the token as the password (and only the token: a wrong one is refused), it asks for the
 * Azure Database for PostgreSQL scope, and the azure profile starts with no DB_PASSWORD at all.
 * <p>
 * The hook is the plugin property {@code azure.tokenCredentialProviderClassName}; the interface it names lives in an
 * {@code implementation} package of azure-identity-extensions (not a public API): this test may need an update when
 * the library is upgraded. Production code never uses it (DefaultAzureCredential, Workload Identity on AKS).
 */
@Testcontainers
class AzureEntraAuthenticationTest {

    /** Name of the Postgres role = display name of the app managed identity (pgaadauth_create_principal_with_oid). */
    private static final String PRINCIPAL = "id-payment-test-frc-app";
    /** Fake access token (a real one is a JWT of about 1.5 kB): never a real secret. */
    private static final String FAKE_TOKEN = "eyJ0eXAiOiJKV1QifQ.fake-entra-access-token-for-tests.c2lnbmF0dXJl";
    private static final String PLUGIN = "com.azure.identity.extensions.jdbc.postgresql.AzurePostgresqlAuthenticationPlugin";
    private static final String AZURE_POSTGRES_SCOPE = "https://ossrdbms-aad.database.windows.net/.default";

    private static final String AES_KEY = "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=";
    private static final String CHECKOUT_SHA = "180571dc3b0a005f768df736f1f36be396b48b5827f9caf4bc8352f4efdec9c6";

    /** Token returned by the test credential, and scopes it was asked for. */
    static volatile String tokenToReturn = FAKE_TOKEN;
    static final List<List<String>> REQUESTED_SCOPES = new CopyOnWriteArrayList<>();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            // Cleartext password requested by the server (TLS on Azure), like Entra ID auth on Flexible Server.
            .withEnv("POSTGRES_HOST_AUTH_METHOD", "password");

    @TempDir
    Path dir;

    /** Instantiated by the plugin (one-argument constructor), named by azure.tokenCredentialProviderClassName. */
    public static final class FakeTokenCredentialProvider implements TokenCredentialProvider {
        public FakeTokenCredentialProvider(TokenCredentialProviderOptions options) {
        }

        @Override
        public TokenCredential get() {
            return context -> {
                REQUESTED_SCOPES.add(List.copyOf(context.getScopes()));
                return Mono.just(new AccessToken(tokenToReturn, OffsetDateTime.now().plusHours(1)));
            };
        }
    }

    @BeforeAll
    static void createEntraLikeRole() throws SQLException {
        try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var st = admin.createStatement()) {
            st.execute("CREATE ROLE \"" + PRINCIPAL + "\" LOGIN PASSWORD '" + FAKE_TOKEN + "'");
            // Test only: the principal also runs Flyway here (on Azure, the migrations Job does, as payment_migrator).
            st.execute("GRANT ALL ON SCHEMA public TO \"" + PRINCIPAL + "\"");
        }
    }

    @AfterEach
    void resetToken() {
        tokenToReturn = FAKE_TOKEN;
        REQUESTED_SCOPES.clear();
    }

    /** URL as rendered by the chart in entra mode (plugin), plus the test credential hook. */
    private static String pluginUrl() {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?")
                + "authenticationPluginClassName=" + PLUGIN
                + "&azure.tokenCredentialProviderClassName=" + FakeTokenCredentialProvider.class.getName();
    }

    @Test
    void plugin_sends_the_entra_token_as_the_password() throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", PRINCIPAL); // no "password": the plugin provides it
        try (var connection = DriverManager.getConnection(pluginUrl(), props);
             var rs = connection.createStatement().executeQuery("select current_user")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo(PRINCIPAL);
        }
        assertThat(REQUESTED_SCOPES).isNotEmpty().allSatisfy(scopes -> assertThat(scopes).containsExactly(AZURE_POSTGRES_SCOPE));
    }

    @Test
    void a_wrong_token_is_refused() {
        tokenToReturn = "eyJ0eXAiOiJKV1QifQ.another-token.c2lnbmF0dXJl";
        Properties props = new Properties();
        props.setProperty("user", PRINCIPAL);
        assertThatThrownBy(() -> DriverManager.getConnection(pluginUrl(), props).close())
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("password authentication failed");
    }

    @Test
    void azure_profile_starts_without_db_password_through_the_plugin() throws IOException {
        // Config tree as the chart mounts it in entra mode: no DB_PASSWORD (nor DB_USER) file.
        Path secrets = Files.createDirectories(dir.resolve("secrets"));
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
                        "--spring.config.import=optional:configtree:" + secrets.toAbsolutePath().toString().replace('\\', '/') + "/"
                                + ",optional:file:" + consumers.toAbsolutePath(),
                        "--spring.datasource.url=" + pluginUrl(),
                        // DB_USER: non-secret, set by the chart ConfigMap (Entra principal name).
                        "--DB_USER=" + PRINCIPAL)) {

            DataSource dataSource = context.getBean(DataSource.class);
            assertThat(dataSource).isInstanceOf(HikariDataSource.class);
            HikariDataSource hikari = (HikariDataSource) dataSource;
            assertThat(hikari.getPassword()).isNullOrEmpty(); // no password configured, the plugin provides it
            // Documents the value of application-azure.yml; equal to the Hikari default, so it cannot detect the
            // removal of the setting, only a change of value.
            assertThat(Duration.ofMillis(hikari.getMaxLifetime())).isEqualTo(Duration.ofMinutes(30));

            // Flyway ran and the pool is connected as the Entra-like principal, through the plugin.
            assertThat(new JdbcTemplate(dataSource).queryForObject("select current_user", String.class)).isEqualTo(PRINCIPAL);
            assertThat(REQUESTED_SCOPES).isNotEmpty();
        }
    }
}
