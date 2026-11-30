package com.alexis.payment.domain.port.out;

import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentTransaction;

import java.util.Optional;

/**
 * A payment by id, NOT scoped to a merchant: for callers that are not a merchant (PSP webhooks, docs/adr/0008), which
 * then check the payment against their own credentials (PSP code, PSP account). Kept off {@link PaymentRepositoryPort}
 * so that the consumer use cases cannot reach it; HexagonalArchitectureTest allows it in PspEventService only.
 */
public interface UnscopedPaymentLookupPort {

    Optional<PaymentTransaction> findById(PaymentId id);
}
