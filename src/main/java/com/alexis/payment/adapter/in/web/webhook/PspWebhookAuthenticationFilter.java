package com.alexis.payment.adapter.in.web.webhook;

import com.alexis.payment.adapter.in.web.security.ApiSecurityProblemHandler;
import com.alexis.payment.adapter.in.web.webhook.PspWebhookVerifier.SignatureCheck;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher.MatchResult;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * Authentication of the webhook chain (config.ApiSecurityConfiguration): the PSP signs each delivery, there is no API
 * key. For {@code /api/v1/psp/{pspCode}/webhooks}, in this order:
 * <ol>
 *   <li>PSP code without enabled webhooks: 404 {@code not_found}, exactly like the deny-by-default chain (whatever the
 *       method): a disabled or unknown PSP code cannot be told apart from an unmapped path. An ENABLED one can (it
 *       answers 401 {@code PspSignature}): which PSPs have webhooks on is not treated as a secret;</li>
 *   <li>an enabled PSP code spelled with a percent-encoding in the raw URI ({@code acquirer%5Fb}): 404 too;</li>
 *   <li>not a POST: left unauthenticated, the chain answers 401;</li>
 *   <li>declared {@code Content-Length} over the PSP's cap: 413, nothing read;</li>
 *   <li>{@code Content-Type} not {@code application/json}: 415;</li>
 *   <li>signature header pre-checked ({@link PspWebhookVerifier#precheck}: present, strictly formed, timestamp inside
 *       the window): otherwise 401 {@code unauthenticated} WITHOUT reading the body, so an unsigned or replayed
 *       request cannot hold a thread by trickling its body;</li>
 *   <li>body read up to the cap + 1 byte (a chunked body has no declared length): over the cap, 413;</li>
 *   <li>HMAC checked on those raw bytes ({@link PspWebhookVerifier#verify}): 401 {@code unauthenticated};</li>
 *   <li>valid: the bytes are handed to the controller as a request attribute ({@link #VERIFIED_BODY}), so that it
 *       parses exactly what was verified, and the request is authenticated as {@link PspWebhookAuthenticationToken}.</li>
 * </ol>
 * Rejections are counted ({@link PspWebhookMetrics#REJECTIONS}) and logged at WARN by {@link ApiSecurityProblemHandler}
 * with their reason, never with the signature or the body.
 *
 * <p>Not a bean on purpose: Boot would also register a Filter bean in the servlet container, outside the chain.
 */
public class PspWebhookAuthenticationFilter extends OncePerRequestFilter {

    public static final String PATH = "/api/v1/psp/{pspCode}/webhooks";
    public static final String VERIFIED_BODY = PspWebhookAuthenticationFilter.class.getName() + ".VERIFIED_BODY";

    private final PathPatternRequestMatcher matcher = PathPatternRequestMatcher.withDefaults().matcher(PATH);
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();
    private final PspWebhooks webhooks;
    private final PspWebhookMetrics metrics;
    private final ApiSecurityProblemHandler problems;

    public PspWebhookAuthenticationFilter(PspWebhooks webhooks, PspWebhookMetrics metrics,
                                          ApiSecurityProblemHandler problems) {
        this.webhooks = webhooks;
        this.metrics = metrics;
        this.problems = problems;
    }

    /** Raw body of a delivery whose signature was verified for {@code pspCode}. */
    public record VerifiedWebhook(String pspCode, byte[] body) {
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        MatchResult match = matcher.matcher(request);
        if (!match.isMatch()) {
            chain.doFilter(request, response);
            return;
        }
        String pspCode = match.getVariables().get("pspCode");
        Optional<PspWebhookVerifier> found = webhooks.find(pspCode);
        // The raw URI must spell the PSP code exactly (no %5F, no other encoding of the same path): one spelling per
        // PSP, the one the PSP is configured with, so that ingress rules and logs see what the app authenticates.
        String canonical = request.getContextPath() + "/api/v1/psp/" + pspCode + "/webhooks";
        if (found.isEmpty() || !canonical.equals(request.getRequestURI())) {
            problems.notFound().commence(request, response, null);
            return;
        }
        if (!HttpMethod.POST.matches(request.getMethod())) {
            chain.doFilter(request, response); // unauthenticated: 401 from the chain's entry point
            return;
        }
        PspWebhookVerifier verifier = found.get();
        int max = verifier.maxBodyBytes();
        if (request.getContentLengthLong() > max) {
            reject(request, response, pspCode, "too_large", HttpStatus.CONTENT_TOO_LARGE);
            return;
        }
        if (!isJson(request.getContentType())) {
            reject(request, response, pspCode, "unsupported_media_type", HttpStatus.UNSUPPORTED_MEDIA_TYPE);
            return;
        }
        String signature = request.getHeader(verifier.signatureHeader());
        SignatureCheck precheck = verifier.precheck(signature);
        if (precheck != SignatureCheck.VALID) {
            unauthenticated(request, response, pspCode, precheck);
            return;
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes(max + 1);
        }
        if (body.length > max) {
            reject(request, response, pspCode, "too_large", HttpStatus.CONTENT_TOO_LARGE);
            return;
        }
        SignatureCheck check = verifier.verify(signature, body);
        if (check != SignatureCheck.VALID) {
            unauthenticated(request, response, pspCode, check);
            return;
        }
        request.setAttribute(VERIFIED_BODY, new VerifiedWebhook(pspCode, body));
        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(PspWebhookAuthenticationToken.verified(pspCode));
        contexts.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            contexts.clearContext();
        }
    }

    private void unauthenticated(HttpServletRequest request, HttpServletResponse response, String pspCode,
                                 SignatureCheck check) throws IOException {
        metrics.rejection(pspCode, check.reason());
        problems.webhookUnauthenticated(request, response, check.reason());
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, String pspCode, String reason,
                        HttpStatus status) throws IOException {
        metrics.rejection(pspCode, reason);
        problems.webhookRejected(request, response, status, reason);
    }

    /** {@code application/json}, parameters (charset) allowed; anything else, missing or unparsable is refused. */
    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }
}
