package com.alexis.payment.domain.port.out;

import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DuplicateIdempotencyKeyException;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentOperation;
import com.alexis.payment.domain.model.PaymentTransaction;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Each method is its own short transaction: no DB transaction is ever held open during a PSP call. */
public interface PaymentRepositoryPort {

    Optional<PaymentTransaction> findByIdempotencyKey(MerchantId merchantId, IdempotencyKey key);

    Optional<PaymentTransaction> findById(MerchantId merchantId, PaymentId id);

    Optional<PaymentOperation> findOperation(PaymentId paymentId, IdempotencyKey operationKey);

    /**
     * Payments whose PSP outcome is unknown (status INITIATED or a pending follow-up), all merchants, with
     * {@code updatedFrom < updated_at <= updatedBefore} and not deferred past {@code dueAt} (see {@link #deferLookup}),
     * at most {@code limit}, oldest first by the date they became due: the deferral date if any, else
     * {@code updated_at}.
     */
    List<PaymentTransaction> findUnresolved(Instant updatedFrom, Instant updatedBefore, Instant dueAt, int limit);

    /**
     * Reconciliation job metadata, not payment state: {@link #findUnresolved} skips the payment until
     * {@code nextLookupAt}. Never goes through the aggregate and never changes its version or {@code updated_at}, so
     * it cannot make a concurrent save lose its optimistic lock.
     */
    void deferLookup(PaymentId id, Instant nextLookupAt);

    /**
     * Unresolved payments whose first PSP attempt (creation for an authorization, claim of a pending follow-up) is not
     * after {@code firstAttemptBefore}, deferred ones included: the backlog the job can no longer replay.
     */
    long countStale(Instant firstAttemptBefore);

    /** @throws DuplicateIdempotencyKeyException if (merchant, idempotency key) already exists */
    PaymentTransaction insert(PaymentTransaction payment);

    /**
     * Saves state and appends pending operations atomically.
     *
     * @throws ConcurrentPaymentUpdateException if the stored version differs (optimistic lock)
     */
    PaymentTransaction update(PaymentTransaction payment);
}
