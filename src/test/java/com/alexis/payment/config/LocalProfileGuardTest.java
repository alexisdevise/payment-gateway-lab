package com.alexis.payment.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalProfileGuardTest {

    private static MockEnvironment env(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }

    @Test
    void local_and_azure_together_are_refused() {
        assertThatThrownBy(() -> new PaymentConfiguration(env("local", "azure")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("local and azure");
        assertThatThrownBy(() -> new PaymentConfiguration(env("azure", "local")))
                .hasMessageContaining("local and azure");
    }

    @Test
    void local_in_a_kubernetes_pod_is_refused_unless_allowed_on_purpose() {
        assertThatThrownBy(() -> new PaymentConfiguration(env("local").withProperty("KUBERNETES_SERVICE_HOST", "10.0.0.1")))
                .hasMessageContaining("refused on Kubernetes").hasMessageContaining("payment.allow-local-on-k8s");
        assertThatThrownBy(() -> new PaymentConfiguration(env("local").withProperty("KUBERNETES_SERVICE_HOST", "10.0.0.1")
                .withProperty("payment.allow-local-on-k8s", "false"))).hasMessageContaining("refused on Kubernetes");
        assertThatCode(() -> new PaymentConfiguration(env("local").withProperty("KUBERNETES_SERVICE_HOST", "10.0.0.1")
                .withProperty("payment.allow-local-on-k8s", "true"))).doesNotThrowAnyException();
    }

    @Test
    void the_usual_setups_start() {
        assertThatCode(() -> new PaymentConfiguration(env("local"))).doesNotThrowAnyException();
        assertThatCode(() -> new PaymentConfiguration(env("azure").withProperty("KUBERNETES_SERVICE_HOST", "10.0.0.1")))
                .doesNotThrowAnyException();
        assertThatCode(() -> new PaymentConfiguration(env())).doesNotThrowAnyException();
    }
}
