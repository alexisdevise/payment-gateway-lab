package com.alexis.payment.adapter.in.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;

/**
 * RFC 7807 answers of the security filter chains, same bodies as the controllers' errors:
 * <ul>
 *   <li>401 {@code unauthenticated} + {@code WWW-Authenticate} (entry point): no credential, an unknown API key (profile
 *       {@code local} only: {@code ApiKey ...}) or a bearer token that is not accepted ({@code Bearer ...}, with
 *       {@code error="invalid_token"} when one was presented; the token and its claims are never echoed). The body
 *       does not say which (no oracle), the log does: {@code missing_api_key} / {@code invalid_api_key} /
 *       {@code missing_credentials} / {@code api_key_not_accepted} (outside {@code local}) or the reason of a
 *       {@link BearerAuthenticationException};</li>
 *   <li>403 {@code wrong_channel} (access denied): a valid consumer outside its channel's URL space, or a valid token
 *       without the app role of its channel (logged {@code missing_role}, {@code Bearer error="insufficient_scope"});</li>
 *   <li>429 {@code rate_limited} + {@code Retry-After} ({@link #rateLimited}): an authenticated consumer over its token
 *       bucket, see {@code ratelimit.RateLimitFilter};</li>
 *   <li>404 {@code not_found} ({@link #notFound()}): the deny-by-default chains, outside the API;</li>
 *   <li>400 {@code invalid_request} (firewall): a URL refused by Spring Security's {@code StrictHttpFirewall}
 *       ({@code ;}, encoded {@code /} or {@code .}, {@code //}...), which could otherwise hide a path from a matcher.</li>
 * </ul>
 *
 * <p>Every rejection is logged at WARN (PCI DSS 10.2.1.4, invalid logical access attempts) with the method, the path,
 * the remote address and the reason; never the header value, not even hashed. The body is written here, not through
 * {@code sendError}: no error dispatch, so rejected requests reach no handler and have no route template. Their
 * {@code http.server.requests} {@code uri} tag follows Spring Web's convention for that case: {@code UNKNOWN} for the
 * 401 / 403 (alerts on them must not filter on {@code uri}), {@code NOT_FOUND} for the deny-by-default 404.
 */
public class ApiSecurityProblemHandler implements AuthenticationEntryPoint, AccessDeniedHandler, RequestRejectedHandler {

    /** Custom scheme (RFC 9110 11.6.1: a 401 must say how to authenticate). */
    static final String WWW_AUTHENTICATE = "ApiKey realm=\"payment-gateway\", header=\""
            + ApiKeyAuthenticationConverter.HEADER + "\"";

    /** Webhook chain (docs/adr/0008): the PSP authenticates with a signature of the body, never with an API key. */
    static final String WEBHOOK_WWW_AUTHENTICATE = "PspSignature realm=\"payment-gateway-webhooks\"";

    /** OAuth2 bearer challenge (RFC 6750). */
    static final String BEARER_CHALLENGE = "Bearer realm=\"payment-gateway\"";

    private static final Logger log = LoggerFactory.getLogger(ApiSecurityProblemHandler.class);

    private final JsonMapper jsonMapper;
    private final boolean apiKeysAccepted;
    private final boolean bearerAccepted;

    /** API keys only (the historical behaviour, unit tests). */
    public ApiSecurityProblemHandler(JsonMapper jsonMapper) {
        this(jsonMapper, true, false);
    }

    /** {@code apiKeysAccepted}: profile {@code local}; {@code bearerAccepted}: JWT authentication configured. */
    public ApiSecurityProblemHandler(JsonMapper jsonMapper, boolean apiKeysAccepted, boolean bearerAccepted) {
        this.jsonMapper = jsonMapper;
        this.apiKeysAccepted = apiKeysAccepted;
        this.bearerAccepted = bearerAccepted;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException e)
            throws IOException {
        String reason;
        String tokenError = null;
        String client = "";
        if (e instanceof BearerAuthenticationException bearer) {
            reason = bearer.reason();
            tokenError = "invalid_token";
            // Only set for a token whose signature was verified; still client input for the log.
            client = bearer.clientId() == null ? "" : ", client " + loggable(truncate(bearer.clientId()));
        } else if (e instanceof OAuth2AuthenticationException) {
            // Refused by the bearer token resolver before any validation: several tokens, malformed header.
            reason = "malformed_request";
            tokenError = "invalid_request";
        } else if (request.getHeader(ApiKeyAuthenticationConverter.HEADER) != null) {
            reason = apiKeysAccepted ? "invalid_api_key" : "api_key_not_accepted";
        } else {
            reason = apiKeysAccepted ? "missing_api_key" : "missing_credentials";
        }
        log.warn("API request rejected: 401 {} {} from {} ({}{})", request.getMethod(),
                loggable(request.getRequestURI()), request.getRemoteAddr(), reason, client);
        challenge(response, tokenError);
        write(response, HttpStatus.UNAUTHORIZED, "unauthenticated", apiKeysAccepted && !bearerAccepted
                ? "Missing or invalid " + ApiKeyAuthenticationConverter.HEADER
                : bearerAccepted && !apiKeysAccepted ? "Missing or invalid bearer token"
                : "Missing or invalid credentials");
    }

    /** One challenge per accepted scheme; the Bearer one carries the RFC 6750 error code (never the token). */
    private void challenge(HttpServletResponse response, String tokenError) {
        boolean first = true;
        if (apiKeysAccepted) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, WWW_AUTHENTICATE);
            first = false;
        }
        if (bearerAccepted) {
            String value = tokenError == null ? BEARER_CHALLENGE : BEARER_CHALLENGE + ", error=\"" + tokenError + "\"";
            if (first) {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, value);
            } else {
                response.addHeader(HttpHeaders.WWW_AUTHENTICATE, value);
            }
        }
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException e)
            throws IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof ConsumerPrincipal principal) {
            boolean missingRole = authentication instanceof ConsumerJwtAuthenticationToken jwt && !jwt.roleGranted();
            log.warn("API request rejected: 403 {} {} from {} ({}, consumer {})", request.getMethod(),
                    loggable(request.getRequestURI()), request.getRemoteAddr(),
                    missingRole ? "missing_role" : "wrong_channel", principal.consumerId());
            if (authentication instanceof ConsumerJwtAuthenticationToken) {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, BEARER_CHALLENGE + ", error=\"insufficient_scope\"");
            }
            write(response, HttpStatus.FORBIDDEN, "wrong_channel",
                    "Consumer channel " + principal.channel() + " cannot call this endpoint");
            return;
        }
        // Not a consumer (e.g. a CSRF refusal on a non-API chain): same status, no channel to name.
        log.warn("Request rejected: 403 {} {} from {} (forbidden)", request.getMethod(),
                loggable(request.getRequestURI()), request.getRemoteAddr());
        write(response, HttpStatus.FORBIDDEN, "forbidden", "Access denied");
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, RequestRejectedException e)
            throws IOException {
        // The exception message quotes the offending URL part: not logged, the sanitized path is enough.
        log.warn("Request rejected by the firewall: 400 {} {} from {}", loggable(request.getMethod()),
                loggable(request.getRequestURI()), request.getRemoteAddr());
        write(response, HttpStatus.BAD_REQUEST, "invalid_request", "Malformed request URL");
    }

    /**
     * Webhook chain: 401 {@code unauthenticated} for a delivery without a valid signature. {@code reason} (bounded:
     * missing_signature, invalid_signature, stale_timestamp, not_signed) goes to the WARN log only, the body says the
     * same thing in every case. Never the signature header nor the body.
     */
    public void webhookUnauthenticated(HttpServletRequest request, HttpServletResponse response, String reason)
            throws IOException {
        log.warn("PSP webhook rejected: 401 {} {} from {} ({})", loggable(request.getMethod()),
                loggable(request.getRequestURI()), request.getRemoteAddr(), reason);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, WEBHOOK_WWW_AUTHENTICATE);
        write(response, HttpStatus.UNAUTHORIZED, "unauthenticated", "Missing or invalid webhook signature");
    }

    /** Webhook chain: 413 {@code too_large} / 415 {@code unsupported_media_type}, before any signature work. */
    public void webhookRejected(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
                                String code) throws IOException {
        log.warn("PSP webhook rejected: {} {} {} from {} ({})", status.value(), loggable(request.getMethod()),
                loggable(request.getRequestURI()), request.getRemoteAddr(), code);
        String detail = status == HttpStatus.UNSUPPORTED_MEDIA_TYPE ? "Content-Type must be application/json"
                : "Request body too large";
        write(response, status, code, detail);
    }

    /**
     * 429 {@code rate_limited} for a consumer over its limit. {@code Retry-After}: whole seconds until a token is back
     * (at least 1). Written here, not through {@code sendError}: the request reaches no controller. WARN log: channel,
     * consumer id (configuration, not personal data) and reason only. {@code logIt} is decided by the caller's
     * throttle (first refusal, then once per interval): {@code suppressed} refusals were not logged since the last one.
     */
    public void rateLimited(HttpServletResponse response, ConsumerPrincipal principal, long retryAfterSeconds,
                            boolean logIt, long suppressed) throws IOException {
        if (logIt) {
            log.warn("API request rejected: 429 (rate_limited, channel {}, consumer {}, {} more suppressed)",
                    principal.channel(), loggable(principal.consumerId()), suppressed);
        }
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        write(response, HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many requests, retry later");
    }

    /** Entry point of the webhook chain: a request left unauthenticated by the webhook filter (not a POST). */
    public AuthenticationEntryPoint webhookEntryPoint() {
        return (request, response, e) -> webhookUnauthenticated(request, response, "not_signed");
    }

    /**
     * For the deny-by-default chains (actuator paths that are not open, anything outside {@code /api/**}): 404
     * {@code not_found}, as if nothing were mapped there, whoever asks. Not an API access attempt (scanners, favicon):
     * DEBUG only.
     */
    public NotFound notFound() {
        return new NotFound();
    }

    public final class NotFound implements AuthenticationEntryPoint, AccessDeniedHandler {

        private NotFound() {
        }

        @Override
        public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException e)
                throws IOException {
            reject(request, response);
        }

        @Override
        public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException e)
                throws IOException {
            reject(request, response);
        }

        private void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
            log.debug("Request denied by default: 404 {} {}", request.getMethod(), loggable(request.getRequestURI()));
            write(response, HttpStatus.NOT_FOUND, "not_found", "No such resource");
        }
    }

    private void write(HttpServletResponse response, HttpStatus status, String code, String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:payment-gateway:problem:" + code));
        problem.setProperty("code", code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        jsonMapper.writeValue(response.getOutputStream(), problem);
    }

    private static String truncate(String value) {
        return value.length() > 64 ? value.substring(0, 64) + "..." : value;
    }

    /** The path is client input: control characters out (no forged log lines), length capped. */
    static String loggable(String path) {
        if (path == null) {
            return "";
        }
        String clean = path.replaceAll("\\p{Cntrl}", "?");
        return clean.length() > 256 ? clean.substring(0, 256) + "..." : clean;
    }
}
