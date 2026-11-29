package com.alexis.payment.domain.model;

import java.util.regex.Pattern;

/** Identifier returned by the PSP for an operation (authorization id, capture id, refund id...). */
public record PspReference(String value) {
    /**
     * PSP-controlled bytes, stored and returned to the back-office: a strict allow-list, not just a length. The first
     * character is a letter or digit: connectors put the reference in URL paths, where "." and ".." are dot segments.
     */
    private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}");

    public PspReference {
        if (value == null || !ALLOWED.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "pspReference must be 1..128 chars of [A-Za-z0-9_.:-], starting with a letter or digit");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
