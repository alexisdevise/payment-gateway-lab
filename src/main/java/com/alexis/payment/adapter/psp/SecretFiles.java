package com.alexis.payment.adapter.psp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * HMAC secrets of the PSPs, read from a mounted file (config-tree style Secret volume). Shared by the outbound
 * connectors (request signing) and the inbound webhook endpoints (signature check), which may not depend on each
 * other (HexagonalArchitectureTest): one set of rules for every PSP secret file.
 */
public final class SecretFiles {

    /** 32..512 printable ASCII without spaces: at least 256 bits for a random secret, catches an empty file. */
    public static final int MIN_SECRET_LENGTH = 32;
    public static final int MAX_SECRET_LENGTH = 512;

    private SecretFiles() {
    }

    /**
     * File content as bytes (never a String: the caller wipes the array once the key is built, best effort), stripped
     * of leading / trailing ASCII whitespace (a mounted Secret often ends with a newline), then required to be
     * {@value #MIN_SECRET_LENGTH}..{@value #MAX_SECRET_LENGTH} printable ASCII bytes without spaces (0x21..0x7E).
     * Error messages name the property and the path only, never the content.
     *
     * @param property name of the property holding the path, for the error messages
     */
    public static byte[] readHmacSecret(Path file, String property) {
        byte[] raw;
        try {
            raw = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(property + " is not readable: " + file, e);
        }
        try {
            int from = 0;
            int to = raw.length;
            while (from < to && isAsciiWhitespace(raw[from])) {
                from++;
            }
            while (to > from && isAsciiWhitespace(raw[to - 1])) {
                to--;
            }
            boolean valid = to - from >= MIN_SECRET_LENGTH && to - from <= MAX_SECRET_LENGTH;
            for (int i = from; valid && i < to; i++) {
                valid = raw[i] >= 0x21 && raw[i] <= 0x7E;
            }
            if (!valid) {
                throw new IllegalArgumentException(property + " must hold " + MIN_SECRET_LENGTH + ".."
                        + MAX_SECRET_LENGTH + " printable ASCII characters without spaces: " + file);
            }
            return Arrays.copyOfRange(raw, from, to);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    private static boolean isAsciiWhitespace(byte b) {
        return b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D || b == 0x0C; // space, tab, LF, CR, FF
    }
}
