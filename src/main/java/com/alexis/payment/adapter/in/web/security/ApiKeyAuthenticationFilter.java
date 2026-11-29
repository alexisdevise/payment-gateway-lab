package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Minimal service-to-service authentication: {@code X-Api-Key} -> consumer -> channel + merchant scope.
 * Deliberately simple for a lab (see ADR-0002 for the mTLS / OAuth2 client-credentials target).
 *
 * <p>Every rejection is logged at WARN (PCI DSS 10.2.1.4, invalid logical access attempts) with the method, the path,
 * the remote address and the reason; never the header value, not even hashed. Rejected requests reach no handler,
 * so their {@code http.server.requests} {@code uri} tag is {@code UNKNOWN}: alerts on 401 / 403 must not filter on
 * {@code uri}.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Api-Key";
    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationFilter.class);

    private final List<RegisteredConsumer> consumers;
    private final JsonMapper jsonMapper;

    public ApiKeyAuthenticationFilter(ConsumerProperties properties, JsonMapper jsonMapper) {
        // Fail fast: without any registered consumer every call would be rejected, which looks like an outage.
        if (properties.consumers().isEmpty()) {
            throw new IllegalStateException("payment.consumers must define at least one consumer");
        }
        this.consumers = properties.consumers().stream()
                .map(c -> new RegisteredConsumer(HexFormat.of().parseHex(c.apiKeySha256()),
                        new ConsumerPrincipal(c.id(), c.channel(), new MerchantId(c.merchantId()))))
                .toList();
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String apiKey = request.getHeader(HEADER);
        ConsumerPrincipal principal = apiKey == null ? null : authenticate(apiKey);
        if (principal == null) {
            log.warn("API request rejected: 401 {} {} from {} ({})", request.getMethod(),
                    loggable(request.getRequestURI()), request.getRemoteAddr(),
                    apiKey == null ? "missing_api_key" : "invalid_api_key");
            reject(response, HttpStatus.UNAUTHORIZED, "unauthenticated", "Missing or invalid " + HEADER);
            return;
        }
        if (!principal.channel().allows(request.getRequestURI())) {
            log.warn("API request rejected: 403 {} {} from {} (wrong_channel, consumer {})", request.getMethod(),
                    loggable(request.getRequestURI()), request.getRemoteAddr(), principal.consumerId());
            reject(response, HttpStatus.FORBIDDEN, "wrong_channel",
                    "Consumer channel " + principal.channel() + " cannot call this endpoint");
            return;
        }
        request.setAttribute(ConsumerPrincipal.REQUEST_ATTRIBUTE, principal);
        chain.doFilter(request, response);
    }

    private ConsumerPrincipal authenticate(String apiKey) {
        byte[] presented = sha256(apiKey);
        ConsumerPrincipal match = null;
        for (RegisteredConsumer consumer : consumers) {
            // Constant-time comparison, and no early exit, to avoid timing oracles.
            if (MessageDigest.isEqual(consumer.keyHash(), presented)) {
                match = consumer.principal();
            }
        }
        return match;
    }

    private void reject(HttpServletResponse response, HttpStatus status, String code, String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:payment-gateway:problem:" + code));
        problem.setProperty("code", code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        jsonMapper.writeValue(response.getOutputStream(), problem);
    }

    /** The path is client input: control characters out (no forged log lines), length capped. */
    private static String loggable(String path) {
        String clean = path.replaceAll("\\p{Cntrl}", "?");
        return clean.length() > 256 ? clean.substring(0, 256) + "..." : clean;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record RegisteredConsumer(byte[] keyHash, ConsumerPrincipal principal) {
    }
}
