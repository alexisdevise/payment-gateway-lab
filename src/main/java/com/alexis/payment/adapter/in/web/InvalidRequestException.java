package com.alexis.payment.adapter.in.web;

import java.util.function.Supplier;

/**
 * Client input rejected while mapping an HTTP request to a command. Only this exception has its message returned
 * to the client: an IllegalArgumentException thrown deeper (a library, the service) may carry internal details,
 * so {@link ProblemDetailsHandler} answers it with a generic detail instead.
 */
class InvalidRequestException extends RuntimeException {

    InvalidRequestException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Value objects word their own messages for the client and never echo the rejected value. */
    static <T> T parse(Supplier<T> parser) {
        try {
            return parser.get();
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException(e.getMessage(), e);
        }
    }

    /** For parsers whose message is not ours to expose (JDK Base64, Currency...). */
    static <T> T parse(Supplier<T> parser, String detail) {
        try {
            return parser.get();
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException(detail, e);
        }
    }
}
