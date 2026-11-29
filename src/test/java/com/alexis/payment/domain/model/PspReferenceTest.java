package com.alexis.payment.domain.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PSP-controlled bytes are stored and shown to merchants: only an allow-listed shape gets in. */
class PspReferenceTest {

    @Test
    void accepts_allow_listed_references_up_to_128_chars() {
        assertThat(new PspReference("auth_3f2c9e1a-77b0-4c1e-9d3a-0e5b6f7a8b9c").value()).startsWith("auth_");
        assertThat(new PspReference("cap_A-1.b:2").value()).isEqualTo("cap_A-1.b:2");
        assertThat(new PspReference("r".repeat(128)).value()).hasSize(128);
    }

    @Test
    void rejects_anything_else() {
        for (String bad : new String[]{null, "", " ", "ref with space", "ref<script>", "réf", "ref/x", "ref\"x",
                "ref" + (char) 10, "r".repeat(129),
                // dot segments and references not starting with a letter or digit: they end up in URL paths
                ".", "..", ".x", "-x", "_x", ":x"}) {
            assertThatThrownBy(() -> new PspReference(bad)).as(String.valueOf(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
