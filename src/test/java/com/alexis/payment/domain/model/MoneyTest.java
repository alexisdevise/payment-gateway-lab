package com.alexis.payment.domain.model;

import com.alexis.payment.domain.exception.AmountExceededException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MoneyTest {

    @Test
    void displays_major_units_with_a_decimal_comma_according_to_iso_4217_digits() {
        assertThat(Money.of(4990, "EUR")).hasToString("49,90 EUR");
        assertThat(Money.of(5, "EUR")).hasToString("0,05 EUR");
        assertThat(Money.of(0, "USD")).hasToString("0,00 USD");
        assertThat(Money.of(1500, "JPY")).hasToString("1500 JPY");        // 0 fraction digits
        assertThat(Money.of(12345, "KWD")).hasToString("12,345 KWD");     // 3 fraction digits
        assertThat(Money.of(Long.MAX_VALUE, "EUR")).hasToString("92233720368547758,07 EUR");
    }

    @Test
    void amount_exceeded_message_uses_major_units() {
        var e = new AmountExceededException("Refund", Money.of(9999, "EUR"), Money.of(3990, "EUR"));
        assertThat(e).hasMessage("Refund of 99,99 EUR exceeds available 39,90 EUR");
    }
}
