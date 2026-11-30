package com.alexis.payment.application;

import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
import com.alexis.payment.domain.exception.DuplicateIdempotencyKeyException;
import com.alexis.payment.domain.exception.IdempotencyConflictException;
import com.alexis.payment.domain.exception.OperationInProgressException;
import com.alexis.payment.domain.exception.PspDeclinedException;
import com.alexis.payment.domain.exception.PspUnavailableException;
import com.alexis.payment.domain.model.EncryptedPayload;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentOperation;
import com.alexis.payment.domain.model.PaymentStatus;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;
import com.alexis.payment.domain.port.in.AuthorizePaymentUseCase.AuthorizePaymentCommand;
import com.alexis.payment.domain.port.in.CapturePaymentUseCase.CapturePaymentCommand;
import com.alexis.payment.domain.port.in.RefundPaymentUseCase.RefundPaymentCommand;
import com.alexis.payment.domain.port.in.VoidPaymentUseCase.VoidPaymentCommand;
import com.alexis.payment.domain.port.out.PaymentRepositoryPort;
import com.alexis.payment.domain.port.out.PspAdapterPort;
import com.alexis.payment.domain.port.out.PspContractPort;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure unit tests: the application core runs with hand-written fakes, no Spring, no DB. */
class PaymentServiceTest {

    private static final MerchantId MERCHANT = new MerchantId("merchant-demo");

    private final InMemoryPayments payments = new InMemoryPayments();
    private final ScriptedPsp psp = new ScriptedPsp();
    private final PspContractPort contracts = new PspContractPort() {
        private final PspContract contract = new PspContract(MERCHANT, "SANDBOX", "acct");

        @Override
        public Optional<PspContract> findActiveContract(MerchantId merchantId) {
            return Optional.of(contract).filter(c -> c.merchantId().equals(merchantId));
        }

        @Override
        public Optional<PspContract> findContract(MerchantId merchantId, String pspCode) {
            return findActiveContract(merchantId);
        }
    };
    private final PaymentService service = new PaymentService(payments, contracts, psp,
            Clock.fixed(Instant.parse("2026-11-19T10:00:00Z"), ZoneOffset.UTC));

    @Test
    void authorization_approved() {
        var result = service.authorize(command("order-0001", 25_00));

        assertThat(result.replayed()).isFalse();
        assertThat(result.payment().status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(psp.authorizeCalls).isEqualTo(1);
    }

    @Test
    void same_key_same_body_is_replayed_without_calling_the_psp_again() {
        service.authorize(command("order-0001", 25_00));
        var replay = service.authorize(command("order-0001", 25_00));

        assertThat(replay.replayed()).isTrue();
        assertThat(psp.authorizeCalls).isEqualTo(1);
    }

    @Test
    void same_key_different_body_is_rejected() {
        service.authorize(command("order-0001", 25_00));

        assertThatThrownBy(() -> service.authorize(command("order-0001", 99_00)))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void psp_timeout_leaves_payment_initiated_and_retry_completes_it() {
        psp.next(new PspAdapterPort.PspResponse.Unavailable("timeout"));

        assertThatThrownBy(() -> service.authorize(command("order-0001", 25_00)))
                .isInstanceOf(PspUnavailableException.class);
        assertThat(payments.only().status()).isEqualTo(PaymentStatus.INITIATED);

        var retry = service.authorize(command("order-0001", 25_00));

        assertThat(retry.payment().status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(psp.pspIdempotencyKeys).as("both attempts reuse the same PSP idempotency key")
                .hasSize(2).containsOnly(retry.payment().id() + ":authorize");
    }

    @Test
    void a_short_circuited_authorization_keeps_the_payment_initiated_and_carries_the_retry_hint() {
        // What ResilientPspAdapter answers while the circuit is open: the PSP was not called.
        psp.next(new PspAdapterPort.PspResponse.Unavailable("psp_circuit_open", java.time.Duration.ofSeconds(12), false));

        assertThatThrownBy(() -> service.authorize(command("order-0001", 25_00)))
                .isInstanceOfSatisfying(PspUnavailableException.class,
                        e -> assertThat(e.retryAfter()).isEqualTo(java.time.Duration.ofSeconds(12)));
        assertThat(payments.only().status()).isEqualTo(PaymentStatus.INITIATED);

        var retry = service.authorize(command("order-0001", 25_00));
        assertThat(retry.payment().status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(psp.pspIdempotencyKeys).as("the retry carries the key the short-circuited call would have sent")
                .containsOnly(retry.payment().id() + ":authorize");
    }

    @Test
    void a_short_circuited_follow_up_carries_the_retry_hint() {
        PaymentId id = capturedPayment(10_00);
        psp.next(new PspAdapterPort.PspResponse.Unavailable("psp_circuit_open", java.time.Duration.ofSeconds(7), false));

        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00,
                new IdempotencyKey("refund-0001"))))
                .isInstanceOfSatisfying(PspUnavailableException.class,
                        e -> assertThat(e.retryAfter()).isEqualTo(java.time.Duration.ofSeconds(7)));
        assertThat(payments.only().pendingOperation()).as("claim kept for the retry / reconciliation").isNotNull();
    }

    @Test
    void concurrent_insert_with_same_key_is_turned_into_a_replay() {
        service.authorize(command("order-0001", 25_00));
        payments.simulateLostInsertRace = true;

        var result = service.authorize(command("order-0001", 25_00));

        assertThat(result.replayed()).isTrue();
    }

    @Test
    void declined_capture_keeps_authorized_state_and_journals_the_attempt() {
        PaymentId id = service.authorize(command("order-0001", 25_00)).payment().id();
        psp.next(new PspAdapterPort.PspResponse.Declined("authorization_expired"));

        assertThatThrownBy(() -> service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty())))
                .isInstanceOf(PspDeclinedException.class);
        assertThat(payments.only().status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(payments.operations).extracting(PaymentOperation::succeeded).containsExactly(true, false);
    }

    @Test
    void capture_twice_with_same_amount_is_idempotent() {
        PaymentId id = service.authorize(command("order-0001", 25_00)).payment().id();
        service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty()));
        service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty()));

        assertThat(psp.captureCalls).isEqualTo(1);
    }

    @Test
    void refund_is_idempotent_per_key_and_rejects_key_reuse_with_other_amount() {
        PaymentId id = service.authorize(command("order-0001", 25_00)).payment().id();
        service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty()));
        IdempotencyKey refundKey = new IdempotencyKey("refund-0001");

        service.refund(new RefundPaymentCommand(MERCHANT, id, 5_00, refundKey));
        var replay = service.refund(new RefundPaymentCommand(MERCHANT, id, 5_00, refundKey));

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.payment().refundedAmount().amountMinor()).isEqualTo(5_00);
        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 6_00, refundKey)))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void stale_version_is_reported_as_concurrent_update() {
        PaymentId id = service.authorize(command("order-0001", 25_00)).payment().id();
        payments.bumpVersionBeforeNextUpdate = true;

        assertThatThrownBy(() -> service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty())))
                .isInstanceOf(ConcurrentPaymentUpdateException.class);
        assertThat(psp.captureCalls).as("the lost race is detected before the PSP is called").isZero();
    }

    @Test
    void a_concurrent_refund_is_refused_before_reaching_the_psp() {
        PaymentId id = capturedPayment(10_00);
        // While the first refund is at the PSP, a second one (other key) arrives on another thread.
        psp.duringNextRefund = () -> assertThatThrownBy(() ->
                service.refund(new RefundPaymentCommand(MERCHANT, id, 10_00, new IdempotencyKey("refund-0002"))))
                .isInstanceOf(OperationInProgressException.class);

        service.refund(new RefundPaymentCommand(MERCHANT, id, 10_00, new IdempotencyKey("refund-0001")));

        assertThat(psp.refundKeys).as("only one refund reached the PSP").hasSize(1);
        assertThat(payments.only().refundedAmount().amountMinor()).isEqualTo(10_00);
        assertThat(payments.only().pendingOperation()).isNull();
    }

    @Test
    void unknown_refund_outcome_blocks_other_follow_ups_until_the_same_request_is_retried() {
        PaymentId id = capturedPayment(10_00);
        IdempotencyKey key = new IdempotencyKey("refund-0001");
        psp.next(new PspAdapterPort.PspResponse.Unavailable("timeout"));

        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00, key)))
                .isInstanceOf(PspUnavailableException.class);
        assertThat(payments.only().pendingOperation()).isNotNull();
        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00,
                new IdempotencyKey("refund-0002")))).isInstanceOf(OperationInProgressException.class);

        var retry = service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00, key));

        assertThat(retry.payment().refundedAmount().amountMinor()).isEqualTo(4_00);
        assertThat(retry.payment().pendingOperation()).isNull();
        assertThat(psp.refundKeys).as("the retry reuses the PSP idempotency key").hasSize(2)
                .containsOnly(id + ":refund:refund-0001");
    }

    @Test
    void unknown_capture_outcome_is_resumed_by_the_same_capture() {
        PaymentId id = service.authorize(command("order-0001", 25_00)).payment().id();
        psp.next(new PspAdapterPort.PspResponse.Unavailable("timeout"));

        assertThatThrownBy(() -> service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty())))
                .isInstanceOf(PspUnavailableException.class);
        assertThatThrownBy(() -> service.voidPayment(new VoidPaymentCommand(MERCHANT, id)))
                .as("cannot void while the capture outcome is unknown")
                .isInstanceOf(OperationInProgressException.class);

        var captured = service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty()));

        assertThat(captured.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(psp.captureKeys).as("the retry reuses the PSP idempotency key")
                .containsExactly(id + ":capture:2500", id + ":capture:2500");
    }

    @Test
    void reusing_a_pending_refund_key_with_another_amount_is_an_idempotency_conflict() {
        PaymentId id = capturedPayment(10_00);
        IdempotencyKey key = new IdempotencyKey("refund-0001");
        psp.next(new PspAdapterPort.PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00, key)))
                .isInstanceOf(PspUnavailableException.class);

        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 5_00, key)))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void psp_approval_lost_by_a_failed_save_is_recovered_by_the_retry() {
        PaymentId id = capturedPayment(10_00);
        IdempotencyKey key = new IdempotencyKey("refund-0001");
        payments.failUpdateNumber = 2; // 1 = claim, 2 = saving the PSP approval

        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00, key)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(payments.only().pendingOperation()).as("the claim survives as evidence").isNotNull();

        var retry = service.refund(new RefundPaymentCommand(MERCHANT, id, 4_00, key));

        assertThat(retry.payment().refundedAmount().amountMinor()).isEqualTo(4_00);
        assertThat(psp.refundKeys).containsOnly(id + ":refund:refund-0001");
    }

    private PaymentId capturedPayment(long amount) {
        PaymentId id = service.authorize(command("order-0001", amount)).payment().id();
        service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty()));
        return id;
    }

    // ------------------------------------------------------------------ fixtures & fakes

    private static AuthorizePaymentCommand command(String key, long amount) {
        return new AuthorizePaymentCommand(MERCHANT, new IdempotencyKey(key), Money.of(amount, "EUR"),
                new PspToken("tok_visa_4242"), new EncryptedPayload(new byte[64], "k1"));
    }

    /** Behaves like the JPA adapter: stores immutable snapshots, checks versions, enforces the unique key. */
    static final class InMemoryPayments implements PaymentRepositoryPort {
        final Map<PaymentId, PaymentTransaction> rows = new HashMap<>();
        final Map<PaymentId, Instant> nextLookupAt = new HashMap<>();
        final List<PaymentOperation> operations = new ArrayList<>();
        boolean simulateLostInsertRace;
        boolean bumpVersionBeforeNextUpdate;
        int failUpdateNumber;
        private int updates;

        @Override
        public Optional<PaymentTransaction> findByIdempotencyKey(MerchantId merchantId, IdempotencyKey key) {
            if (simulateLostInsertRace) {
                simulateLostInsertRace = false;
                return Optional.empty(); // first lookup misses, insert will then collide
            }
            return rows.values().stream()
                    .filter(p -> p.merchantId().equals(merchantId) && p.idempotencyKey().equals(key))
                    .findFirst().map(this::copy);
        }

        @Override
        public Optional<PaymentTransaction> findById(MerchantId merchantId, PaymentId id) {
            return Optional.ofNullable(rows.get(id)).filter(p -> p.merchantId().equals(merchantId)).map(this::copy);
        }

        /** {@code UnscopedPaymentLookupPort} of the webhook tests ({@code payments::findById}). */
        public Optional<PaymentTransaction> findById(PaymentId id) {
            return Optional.ofNullable(rows.get(id)).map(this::copy);
        }

        @Override
        public Optional<PaymentOperation> findOperation(PaymentId paymentId, IdempotencyKey key) {
            return operations.stream().filter(o -> key.equals(o.idempotencyKey())).findFirst();
        }

        @Override
        public List<PaymentTransaction> findUnresolved(Instant updatedFrom, Instant updatedBefore, Instant dueAt,
                                                       int limit) {
            return rows.values().stream()
                    .filter(p -> p.status() == PaymentStatus.INITIATED || p.pendingOperation() != null)
                    .filter(p -> p.updatedAt().isAfter(updatedFrom) && !p.updatedAt().isAfter(updatedBefore))
                    .filter(p -> !nextLookupAt.containsKey(p.id()) || !nextLookupAt.get(p.id()).isAfter(dueAt))
                    .sorted(Comparator.comparing(this::dueSince).thenComparing(p -> p.id().value()))
                    .limit(limit)
                    .map(this::copy)
                    .toList();
        }

        private Instant dueSince(PaymentTransaction p) {
            return nextLookupAt.getOrDefault(p.id(), p.updatedAt()); // coalesce(next_lookup_at, updated_at)
        }

        @Override
        public void deferLookup(PaymentId id, Instant at) {
            nextLookupAt.put(id, at); // job metadata: the stored snapshot and its version stay as they are
        }

        @Override
        public long countStale(Instant firstAttemptBefore) {
            return rows.values().stream()
                    .filter(p -> p.status() == PaymentStatus.INITIATED
                            ? !p.createdAt().isAfter(firstAttemptBefore)
                            : p.pendingOperation() != null
                                    && !p.pendingOperation().startedAt().isAfter(firstAttemptBefore))
                    .count();
        }

        @Override
        public PaymentTransaction insert(PaymentTransaction p) {
            boolean duplicate = rows.values().stream()
                    .anyMatch(r -> r.merchantId().equals(p.merchantId()) && r.idempotencyKey().equals(p.idempotencyKey()));
            if (duplicate) {
                throw new DuplicateIdempotencyKeyException(p.idempotencyKey().value());
            }
            return store(p, 0);
        }

        @Override
        public PaymentTransaction update(PaymentTransaction p) {
            if (failUpdateNumber > 0 && ++updates == failUpdateNumber) {
                failUpdateNumber = 0;
                throw new IllegalStateException("simulated crash / DB outage");
            }
            long stored = rows.get(p.id()).version() + (bumpVersionBeforeNextUpdate ? 1 : 0);
            bumpVersionBeforeNextUpdate = false;
            if (stored != p.version()) {
                throw new ConcurrentPaymentUpdateException(p.id());
            }
            return store(p, stored + 1);
        }

        PaymentTransaction only() {
            assertThat(rows).hasSize(1);
            return rows.values().iterator().next();
        }

        private PaymentTransaction store(PaymentTransaction p, long version) {
            operations.addAll(p.pullNewOperations());
            PaymentTransaction snapshot = PaymentTransaction.rehydrate(p.id(), p.merchantId(), p.idempotencyKey(),
                    p.requestFingerprint(), p.amount(), p.pspCode(), p.pspMerchantAccountRef(), p.pspToken(),
                    p.encryptedPayload(), p.status(), p.capturedAmount(), p.refundedAmount(), p.pspReference(),
                    p.failureCode(), p.pendingOperation(), p.createdAt(), p.updatedAt(), version);
            rows.put(p.id(), snapshot);
            return copy(snapshot);
        }

        private PaymentTransaction copy(PaymentTransaction p) {
            return PaymentTransaction.rehydrate(p.id(), p.merchantId(), p.idempotencyKey(), p.requestFingerprint(),
                    p.amount(), p.pspCode(), p.pspMerchantAccountRef(), p.pspToken(), p.encryptedPayload(), p.status(),
                    p.capturedAmount(), p.refundedAmount(), p.pspReference(), p.failureCode(), p.pendingOperation(),
                    p.createdAt(), p.updatedAt(), p.version());
        }
    }

    /** Approves by default; individual responses can be scripted. Lookups answer Unsupported unless scripted. */
    static final class ScriptedPsp implements PspAdapterPort {
        final Queue<PspResponse> scripted = new LinkedList<>();
        final Queue<PspLookup> scriptedLookups = new LinkedList<>();
        final Map<String, PspLookup> lookupsByKey = new HashMap<>();
        /** PSP merchant account of every call, in order. */
        final List<String> accounts = new ArrayList<>();
        final List<String> lookupKeys = new ArrayList<>();
        final List<String> pspIdempotencyKeys = new ArrayList<>();
        final List<String> refundKeys = new ArrayList<>();
        final List<String> captureKeys = new ArrayList<>();
        final List<String> voidKeys = new ArrayList<>();
        Runnable duringNextRefund;
        int authorizeCalls;
        int captureCalls;
        private int sequence;

        void next(PspResponse response) {
            scripted.add(response);
        }

        void nextLookup(PspLookup lookup) {
            scriptedLookups.add(lookup);
        }

        /** Same answer on every lookup of that PSP key, before the queue. */
        void alwaysLookup(String key, PspLookup lookup) {
            lookupsByKey.put(key, lookup);
        }

        @Override
        public PspLookup lookup(PspContract c, String key) {
            lookupKeys.add(key);
            accounts.add(c.merchantAccountRef());
            PspLookup fixed = lookupsByKey.get(key);
            if (fixed != null) {
                return fixed;
            }
            PspLookup next = scriptedLookups.poll();
            return next != null ? next : new PspLookup.Unsupported();
        }

        @Override
        public PspResponse authorize(AuthorizationRequest request) {
            authorizeCalls++;
            pspIdempotencyKeys.add(request.pspIdempotencyKey());
            accounts.add(request.contract().merchantAccountRef());
            return respond();
        }

        @Override
        public PspResponse capture(PspContract c, PspReference a, Money m, String key) {
            captureCalls++;
            captureKeys.add(key);
            accounts.add(c.merchantAccountRef());
            return respond();
        }

        @Override
        public PspResponse voidAuthorization(PspContract c, PspReference a, String key) {
            voidKeys.add(key);
            accounts.add(c.merchantAccountRef());
            return respond();
        }

        @Override
        public PspResponse refund(PspContract c, PspReference a, Money m, String key) {
            refundKeys.add(key);
            accounts.add(c.merchantAccountRef());
            Runnable hook = duringNextRefund;
            duringNextRefund = null;
            if (hook != null) {
                hook.run();
            }
            return respond();
        }

        private PspResponse respond() {
            PspResponse next = scripted.poll();
            return next != null ? next : new PspResponse.Approved(new PspReference("psp_" + (++sequence)));
        }
    }
}
