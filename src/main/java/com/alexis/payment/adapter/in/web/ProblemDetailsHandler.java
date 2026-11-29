package com.alexis.payment.adapter.in.web;

import com.alexis.payment.domain.exception.AmountExceededException;
import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DomainException;
import com.alexis.payment.domain.exception.IdempotencyConflictException;
import com.alexis.payment.domain.exception.InvalidStateTransitionException;
import com.alexis.payment.domain.exception.NoPspContractException;
import com.alexis.payment.domain.exception.OperationInProgressException;
import com.alexis.payment.domain.exception.PaymentNotFoundException;
import com.alexis.payment.domain.exception.PspDeclinedException;
import com.alexis.payment.domain.exception.PspUnavailableException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.net.URI;
import java.time.Duration;

/** RFC 7807 for every error. Messages never contain payload or token content. */
@RestControllerAdvice
class ProblemDetailsHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsHandler.class);
    private static final long DEFAULT_RETRY_AFTER_SECONDS = 2;
    private static final long RETRY_AFTER_BUCKET_SECONDS = 10;

    @ExceptionHandler(DomainException.class)
    ResponseEntity<ProblemDetail> handleDomain(DomainException e) {
        HttpStatus status = switch (e) {
            case PaymentNotFoundException ignored -> HttpStatus.NOT_FOUND;
            case InvalidStateTransitionException ignored -> HttpStatus.CONFLICT;
            case ConcurrentPaymentUpdateException ignored -> HttpStatus.CONFLICT;
            case OperationInProgressException ignored -> HttpStatus.CONFLICT;
            case IdempotencyConflictException ignored -> HttpStatus.UNPROCESSABLE_CONTENT;
            case AmountExceededException ignored -> HttpStatus.UNPROCESSABLE_CONTENT;
            case NoPspContractException ignored -> HttpStatus.UNPROCESSABLE_CONTENT;
            case PspDeclinedException ignored -> HttpStatus.PAYMENT_REQUIRED;
            case PspUnavailableException ignored -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (e instanceof PspUnavailableException unavailable) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds(unavailable.retryAfter())));
            log.warn("PSP unavailable: {}", e.getMessage());
        }
        return response.body(problem(status, e.code(), e.getMessage()));
    }

    /**
     * Seconds for the Retry-After header: the remaining open time of the PSP circuit when known (no point retrying
     * before it can let a trial call through), rounded UP to a {@value #RETRY_AFTER_BUCKET_SECONDS}-second bucket so
     * that clients cannot time their requests to the exact half-open instant (and race for its trial slots); else
     * {@value #DEFAULT_RETRY_AFTER_SECONDS}. Never below {@value #DEFAULT_RETRY_AFTER_SECONDS}.
     */
    static long retryAfterSeconds(Duration retryAfter) {
        if (retryAfter == null) {
            return DEFAULT_RETRY_AFTER_SECONDS;
        }
        long seconds = retryAfter.toSeconds() + (retryAfter.toNanosPart() > 0 ? 1 : 0);
        long bucketed = Math.ceilDiv(seconds, RETRY_AFTER_BUCKET_SECONDS) * RETRY_AFTER_BUCKET_SECONDS;
        return Math.max(DEFAULT_RETRY_AFTER_SECONDS, bucketed);
    }

    /** Raised by the controllers' request mapping: the message is worded for the client. */
    @ExceptionHandler(InvalidRequestException.class)
    ResponseEntity<ProblemDetail> handleInvalidRequest(InvalidRequestException e) {
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage()));
    }

    /**
     * Fallback for an IllegalArgumentException that escaped request mapping (library, service...): still most likely
     * bad input, but its message is not meant for the client, so it is only logged.
     */
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ProblemDetail> handleIllegalArgument(IllegalArgumentException e) {
        log.debug("Request rejected: {}", e.getMessage());
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "invalid_request", "Invalid request"));
    }

    /**
     * Last resort. Spring MVC's own exceptions keep their status: the more specific handlers inherited from
     * {@link ResponseEntityExceptionHandler} take precedence, and {@code @ResponseStatus} exceptions are rethrown
     * to {@code ResponseStatusExceptionResolver}. Logs method and path only, never the request body.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception e, HttpServletRequest request) throws Exception {
        if (AnnotatedElementUtils.hasAnnotation(e.getClass(), ResponseStatus.class)) {
            throw e;
        }
        log.error("Unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), e);
        return ResponseEntity.internalServerError()
                .body(problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "An unexpected error occurred"));
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:payment-gateway:problem:" + code));
        problem.setProperty("code", code);
        return problem;
    }
}
