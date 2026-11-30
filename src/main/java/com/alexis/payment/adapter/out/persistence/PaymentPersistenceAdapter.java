package com.alexis.payment.adapter.out.persistence;

import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DuplicateIdempotencyKeyException;
import com.alexis.payment.domain.exception.DuplicatePspEventException;
import com.alexis.payment.domain.model.EncryptedPayload;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentOperation;
import com.alexis.payment.domain.model.PaymentStatus;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PendingOperation;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;
import com.alexis.payment.domain.port.out.PaymentRepositoryPort;
import com.alexis.payment.domain.port.out.PspContractPort;
import com.alexis.payment.domain.port.out.PspEventLogPort;
import com.alexis.payment.domain.port.out.UnscopedPaymentLookupPort;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Implements the persistence ports. Uses a {@link TransactionTemplate} rather than {@code @Transactional} so that
 * constraint violations are translated to domain exceptions OUTSIDE the transaction boundary (a violation inside a
 * {@code @Transactional} method would mark it rollback-only).
 */
@Component
class PaymentPersistenceAdapter implements PaymentRepositoryPort, PspContractPort, PspEventLogPort,
        UnscopedPaymentLookupPort {

    static final String UQ_IDEMPOTENCY = "uq_payment_merchant_idempotency";
    static final String UQ_OPERATION_IDEMPOTENCY = "uq_operation_payment_idempotency";
    static final String UQ_WEBHOOK_EVENT = "uq_psp_webhook_event";

    private final PaymentTransactionJpaRepository payments;
    private final PaymentOperationJpaRepository operations;
    private final PspContractJpaRepository contracts;
    private final PspWebhookEventJpaRepository webhookEvents;
    private final TransactionTemplate tx;

    PaymentPersistenceAdapter(PaymentTransactionJpaRepository payments, PaymentOperationJpaRepository operations,
                              PspContractJpaRepository contracts, PspWebhookEventJpaRepository webhookEvents,
                              TransactionTemplate tx) {
        this.payments = payments;
        this.operations = operations;
        this.contracts = contracts;
        this.webhookEvents = webhookEvents;
        this.tx = tx;
    }

    // ------------------------------------------------------------------ PaymentRepositoryPort

    @Override
    public Optional<PaymentTransaction> findByIdempotencyKey(MerchantId merchantId, IdempotencyKey key) {
        return payments.findByMerchantIdAndIdempotencyKey(merchantId.value(), key.value()).map(this::toDomain);
    }

    @Override
    public Optional<PaymentTransaction> findById(MerchantId merchantId, PaymentId id) {
        return payments.findByIdAndMerchantId(id.value(), merchantId.value()).map(this::toDomain);
    }

    @Override
    public Optional<PaymentTransaction> findById(PaymentId id) {
        return payments.findById(id.value()).map(this::toDomain);
    }

    @Override
    public Optional<PaymentOperation> findOperation(PaymentId paymentId, IdempotencyKey operationKey) {
        return operations.findByPaymentIdAndIdempotencyKey(paymentId.value(), operationKey.value())
                .map(PaymentPersistenceAdapter::toDomain);
    }

    @Override
    public List<PaymentTransaction> findUnresolved(Instant updatedFrom, Instant updatedBefore, Instant dueAt,
                                                   int limit) {
        return payments.findUnresolved(updatedFrom, updatedBefore, dueAt, Limit.of(limit)).stream()
                .map(this::toDomain)
                .toList();
    }

    @Override
    public void deferLookup(PaymentId id, Instant nextLookupAt) {
        tx.executeWithoutResult(status -> payments.deferLookup(id.value(), nextLookupAt));
    }

    @Override
    public long countStale(Instant firstAttemptBefore) {
        return payments.countStale(firstAttemptBefore);
    }

    @Override
    public PaymentTransaction insert(PaymentTransaction payment) {
        try {
            return tx.execute(status -> {
                PaymentTransactionEntity entity = new PaymentTransactionEntity();
                entity.setId(payment.id().value());
                entity.setMerchantId(payment.merchantId().value());
                entity.setIdempotencyKey(payment.idempotencyKey().value());
                entity.setRequestFingerprint(payment.requestFingerprint());
                entity.setAmountMinor(payment.amount().amountMinor());
                entity.setCurrency(payment.amount().currency().getCurrencyCode());
                entity.setPspCode(payment.pspCode());
                entity.setPspMerchantAccountRef(payment.pspMerchantAccountRef());
                entity.setPspToken(payment.pspToken().value());
                entity.setEncryptedPayload(payment.encryptedPayload().ciphertext());
                entity.setPayloadKeyId(payment.encryptedPayload().keyId());
                entity.setCreatedAt(payment.createdAt());
                copyMutableState(payment, entity);
                PaymentTransactionEntity saved = payments.saveAndFlush(entity);
                appendOperations(payment);
                return toDomain(saved);
            });
        } catch (DataIntegrityViolationException e) {
            if (isConstraint(e, UQ_IDEMPOTENCY)) {
                throw new DuplicateIdempotencyKeyException(payment.idempotencyKey().value());
            }
            throw e;
        }
    }

    @Override
    public PaymentTransaction update(PaymentTransaction payment) {
        try {
            return tx.execute(status -> updateInTransaction(payment));
        } catch (ObjectOptimisticLockingFailureException e) {
            throw new ConcurrentPaymentUpdateException(payment.id());
        } catch (DataIntegrityViolationException e) {
            // Only the refund-operation unique index means "lost race"; a CHECK violation is a bug and must surface.
            if (isConstraint(e, UQ_OPERATION_IDEMPOTENCY)) {
                throw new ConcurrentPaymentUpdateException(payment.id());
            }
            throw e;
        }
    }

    private PaymentTransaction updateInTransaction(PaymentTransaction payment) {
        PaymentTransactionEntity entity = payments.findById(payment.id().value())
                .orElseThrow(() -> new IllegalStateException("payment vanished: " + payment.id()));
        // Explicit check: the aggregate was loaded in a previous transaction (before the PSP call).
        if (!Objects.equals(entity.getVersion(), payment.version())) {
            throw new ConcurrentPaymentUpdateException(payment.id());
        }
        copyMutableState(payment, entity);
        // @Version still guards the window between this read and the flush.
        PaymentTransactionEntity saved = payments.saveAndFlush(entity);
        appendOperations(payment);
        return toDomain(saved);
    }

    // ------------------------------------------------------------------ PspEventLogPort

    @Override
    public boolean exists(String pspCode, String eventId) {
        return webhookEvents.existsByPspCodeAndEventId(pspCode, eventId);
    }

    /**
     * Event row first, then the payment, in one transaction: a concurrent delivery of the same event waits on the
     * unique index until the first one commits, then fails on it (duplicate) instead of applying it a second time.
     */
    @Override
    public void record(ProcessedEvent event, PaymentTransaction changedPayment) {
        try {
            tx.executeWithoutResult(status -> {
                webhookEvents.saveAndFlush(new PspWebhookEventEntity(event.pspCode(), event.eventId(),
                        event.receivedAt(), event.paymentId() == null ? null : event.paymentId().value(),
                        event.outcome(), event.reason()));
                if (changedPayment != null) {
                    updateInTransaction(changedPayment);
                }
            });
        } catch (ObjectOptimisticLockingFailureException e) {
            throw new ConcurrentPaymentUpdateException(changedPayment.id());
        } catch (DataIntegrityViolationException e) {
            if (isConstraint(e, UQ_WEBHOOK_EVENT)) {
                throw new DuplicatePspEventException(event.pspCode(), event.eventId());
            }
            if (changedPayment != null && isConstraint(e, UQ_OPERATION_IDEMPOTENCY)) {
                throw new ConcurrentPaymentUpdateException(changedPayment.id());
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------ PspContractPort

    @Override
    public Optional<PspContract> findActiveContract(MerchantId merchantId) {
        return contracts.findFirstByMerchantIdAndActiveTrueOrderByPriorityAsc(merchantId.value())
                .map(PaymentPersistenceAdapter::toDomain);
    }

    @Override
    public Optional<PspContract> findContract(MerchantId merchantId, String pspCode) {
        return contracts.findByMerchantIdAndPspCode(merchantId.value(), pspCode)
                .map(PaymentPersistenceAdapter::toDomain);
    }

    // ------------------------------------------------------------------ mapping

    private void appendOperations(PaymentTransaction payment) {
        for (PaymentOperation op : payment.pullNewOperations()) {
            operations.save(new PaymentOperationEntity(payment.id().value(), op.type().name(),
                    op.amount().amountMinor(), op.amount().currency().getCurrencyCode(), op.succeeded(),
                    op.pspReference() == null ? null : op.pspReference().value(),
                    op.idempotencyKey() == null ? null : op.idempotencyKey().value(),
                    op.failureCode(), op.occurredAt()));
        }
        operations.flush();
    }

    private static void copyMutableState(PaymentTransaction payment, PaymentTransactionEntity entity) {
        entity.setStatus(payment.status().name());
        entity.setCapturedMinor(payment.capturedAmount().amountMinor());
        entity.setRefundedMinor(payment.refundedAmount().amountMinor());
        entity.setPspReference(payment.pspReference() == null ? null : payment.pspReference().value());
        entity.setFailureCode(payment.failureCode());
        PendingOperation pending = payment.pendingOperation();
        entity.setPendingOpType(pending == null ? null : pending.type().name());
        entity.setPendingOpAmountMinor(pending == null ? null : pending.amount().amountMinor());
        entity.setPendingOpKey(pending == null || pending.idempotencyKey() == null
                ? null : pending.idempotencyKey().value());
        entity.setPendingOpStartedAt(pending == null ? null : pending.startedAt());
        entity.setUpdatedAt(payment.updatedAt());
    }

    private PaymentTransaction toDomain(PaymentTransactionEntity e) {
        return PaymentTransaction.rehydrate(
                new PaymentId(e.getId()),
                new MerchantId(e.getMerchantId()),
                new IdempotencyKey(e.getIdempotencyKey()),
                e.getRequestFingerprint(),
                Money.of(e.getAmountMinor(), e.getCurrency()),
                e.getPspCode(),
                e.getPspMerchantAccountRef(),
                new PspToken(e.getPspToken()),
                new EncryptedPayload(e.getEncryptedPayload(), e.getPayloadKeyId()),
                PaymentStatus.valueOf(e.getStatus()),
                Money.of(e.getCapturedMinor(), e.getCurrency()),
                Money.of(e.getRefundedMinor(), e.getCurrency()),
                e.getPspReference() == null ? null : new PspReference(e.getPspReference()),
                e.getFailureCode(),
                pendingOperation(e),
                e.getCreatedAt(),
                e.getUpdatedAt(),
                e.getVersion());
    }

    private static PendingOperation pendingOperation(PaymentTransactionEntity e) {
        if (e.getPendingOpType() == null) {
            return null;
        }
        return new PendingOperation(OperationType.valueOf(e.getPendingOpType()),
                Money.of(e.getPendingOpAmountMinor(), e.getCurrency()),
                e.getPendingOpKey() == null ? null : new IdempotencyKey(e.getPendingOpKey()),
                e.getPendingOpStartedAt());
    }

    private static PaymentOperation toDomain(PaymentOperationEntity e) {
        return new PaymentOperation(
                OperationType.valueOf(e.getType()),
                Money.of(e.getAmountMinor(), e.getCurrency()),
                e.isSucceeded(),
                e.getPspReference() == null ? null : new PspReference(e.getPspReference()),
                e.getIdempotencyKey() == null ? null : new IdempotencyKey(e.getIdempotencyKey()),
                e.getFailureCode(),
                e.getOccurredAt());
    }

    private static PspContract toDomain(PspContractEntity e) {
        return new PspContract(new MerchantId(e.getMerchantId()), e.getPspCode(), e.getMerchantAccountRef());
    }

    /**
     * Uses the constraint name Hibernate extracts for the dialect. For PostgreSQL that extractor parses the server
     * message, so it assumes English server messages ({@code lc_messages}), as in every environment of this lab.
     */
    private static boolean isConstraint(DataIntegrityViolationException e, String constraintName) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                return constraintName.equalsIgnoreCase(violation.getConstraintName());
            }
        }
        return false;
    }
}
