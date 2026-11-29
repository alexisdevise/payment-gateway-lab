package com.alexis.payment.domain.model;

import java.util.regex.Pattern;

/** Identifier returned by the PSP for an operation (authorization id, capture id, refund id...). */
public record PspReference(String value) {
    /** PSP-controlled bytes, stored and returned to the back-office: a strict allow-list, not just a length. */
    private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    public PspReference {
        if (value == null || !ALLOWED.matcher(value).matches()) {
            throw new IllegalArgumentException("pspReference must be 1..128 chars of [A-Za-z0-9_.:-]");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
