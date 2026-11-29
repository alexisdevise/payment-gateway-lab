package com.alexis.payment.adapter.in.web.security;

import com.alexis.payment.domain.model.MerchantId;

/**
 * Authenticated caller, the principal of an authenticated {@link ApiKeyAuthenticationToken} (controllers read it with
 * {@code @AuthenticationPrincipal}). The merchant scope comes from here, never from the request body.
 */
public record ConsumerPrincipal(String consumerId, ConsumerChannel channel, MerchantId merchantId) {
}
