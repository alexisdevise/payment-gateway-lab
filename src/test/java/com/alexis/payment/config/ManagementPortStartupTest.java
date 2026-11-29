package com.alexis.payment.config;

import com.alexis.payment.PaymentGatewayApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The actuator never shares the API port: the security configuration refuses to start otherwise (its open health /
 * prometheus / metrics endpoints would then be reachable through the ingress).
 */
@Testcontainers
class ManagementPortStartupTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    private static final String MESSAGE = "management.server.port must be set and differ from server.port";

    @ParameterizedTest(name = "server.port={0} management.server.port={1}")
    @CsvSource(nullValues = "unset", value = {
            "unset, unset",   // actuator on the API port (Boot default)
            "8080, unset",
            "unset, 8080",    // server.port defaults to 8080
            "9000, 9000",
            "8080, -1"})      // management disabled: no probes
    void refused_when_the_actuator_is_not_on_its_own_port(String serverPort, String managementPort) {
        MockEnvironment environment = environment(serverPort, managementPort);

        assertThatThrownBy(() -> ApiSecurityConfiguration.requireSeparateManagementPort(environment))
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith(MESSAGE);
    }

    @ParameterizedTest(name = "server.port={0} management.server.port={1}")
    @CsvSource(nullValues = "unset", value = {"unset, 8081", "8080, 8081", "0, 0"})
    void accepted_on_a_separate_port(String serverPort, String managementPort) {
        assertThatCode(() -> ApiSecurityConfiguration.requireSeparateManagementPort(
                environment(serverPort, managementPort))).doesNotThrowAnyException();
    }

    /** The real startup path: the servlet application fails before its web server starts. */
    @Test
    void the_application_does_not_start_with_the_actuator_on_the_api_port() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PaymentGatewayApplication.class)
                .web(WebApplicationType.SERVLET)
                .run("--spring.profiles.active=local",
                        "--server.port=0",
                        "--management.server.port=",   // what an override to "same port" looks like
                        "--PAYMENT_CRYPTO_KEY_DEV=OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=",
                        "--API_KEY_SHA256_CHECKOUT_WEB=180571dc3b0a005f768df736f1f36be396b48b5827f9caf4bc8352f4efdec9c6",
                        "--API_KEY_SHA256_MERCHANT_BACKOFFICE=f42484cc93a1f4e1fff048dbb7d6b1f0a8884901c4cd369a3d4a4123dc3c5799",
                        "--API_KEY_SHA256_OTHER_MERCHANT_BACKOFFICE=937158f3e31cbaa45fab25a1a6d82b119eb8e17bd9c1ffdcea3d85e1692a43cd",
                        "--payment.reconciliation.enabled=false",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword()).close())
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageStartingWith(MESSAGE);
    }

    private static MockEnvironment environment(String serverPort, String managementPort) {
        MockEnvironment environment = new MockEnvironment();
        if (serverPort != null) {
            environment.setProperty("server.port", serverPort);
        }
        if (managementPort != null) {
            environment.setProperty("management.server.port", managementPort);
        }
        return environment;
    }
}
