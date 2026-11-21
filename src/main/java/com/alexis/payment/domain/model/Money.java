package com.alexis.payment.domain.model;

import java.util.Currency;
import java.util.Objects;

/** Monetary amount in minor units (cents) + ISO-4217 currency. Never float/double. */
public record Money(long amountMinor, Currency currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (amountMinor < 0) {
            throw new IllegalArgumentException("amountMinor must be >= 0");
        }
    }

    /** @throws IllegalArgumentException if the ISO-4217 code is unknown */
    public static Money of(long amountMinor, String isoCurrency) {
        return new Money(amountMinor, Currency.getInstance(isoCurrency));
    }

    public static Money zero(Currency currency) {
        return new Money(0, currency);
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(amountMinor, other.amountMinor), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(amountMinor, other.amountMinor), currency);
    }

    public boolean isGreaterThan(Money other) {
        requireSameCurrency(other);
        return amountMinor > other.amountMinor;
    }

    public boolean isZero() {
        return amountMinor == 0;
    }

    public void requireSameCurrency(Money other) {
        if (!currency.equals(other.currency)) {
            throw new IllegalArgumentException("Currency mismatch: " + currency + " vs " + other.currency);
        }
    }

    /**
     * Human-readable major units with a decimal comma, e.g. 4990 EUR -> "49,90 EUR", 1500 JPY -> "1500 JPY".
     * Pure long arithmetic on the ISO-4217 fraction digits: no float/double, no rounding.
     */
    @Override
    public String toString() {
        int digits = Math.max(currency.getDefaultFractionDigits(), 0); // -1 for pseudo-currencies (XXX...)
        String code = currency.getCurrencyCode();
        if (digits == 0) {
            return amountMinor + " " + code;
        }
        long divisor = 1;
        for (int i = 0; i < digits; i++) {
            divisor = Math.multiplyExact(divisor, 10L);
        }
        String fraction = Long.toString(amountMinor % divisor);
        return amountMinor / divisor + "," + "0".repeat(digits - fraction.length()) + fraction + " " + code;
    }
}
