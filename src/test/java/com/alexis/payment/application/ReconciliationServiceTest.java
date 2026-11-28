package com.alexis.payment.application;

import com.alexis.payment.application.PaymentServiceTest.InMemoryPayments;
import com.alexis.payment.application.PaymentServiceTest.ScriptedPsp;
import com.alexis.payment.domain.exception.PspUnavailableException;
import com.alexis.payment.domain.model.EncryptedPayload;
import com.alexis.payment.domain.model.IdempotencyKey;
import com.alexis.payment.domain.model.MerchantId;
import com.alexis.payment.domain.model.Money;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.model.PaymentOperation;
import com.alexis.payment.domain.model.PaymentStatus;
import com.alexis.payment.domain.model.PaymentTransaction;
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;
import com.alexis.payment.domain.port.in.AuthorizePaymentUseCase.AuthorizePaymentCommand;
import com.alexis.payment.domain.port.in.CapturePaymentUseCase.CapturePaymentCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconciliationReport;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import com.alexis.payment.domain.port.in.RefundPaymentUseCase.RefundPaymentCommand;
import com.alexis.payment.domain.port.in.VoidPaymentUseCase.VoidPaymentCommand;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspLookup;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.alexis.payment.domain.port.out.PspContractPort;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** The reconciliation use case with the fakes of {@link PaymentServiceTest}: no Spring, no DB. */
class ReconciliationServiceTest {

    private static final MerchantId MERCHANT = new MerchantId("merchant-demo");
    private static final ReconcileCommand COMMAND =
            new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), 100);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-28T10:00:00Z"));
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
    private final PaymentService service = new PaymentService(payments, contracts, psp, clock);
    private final ReconciliationService reconciliation = new ReconciliationService(payments, contracts, psp, clock);

    @Test
    void pending_refund_approved_by_the_psp_is_completed_with_the_same_psp_key() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        clock.advance(Duration.ofMinutes(10));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(id, OperationType.REFUND, Resolution.APPROVED, null));
        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.refundedAmount().amountMinor()).isEqualTo(4_00);
        assertThat(stored.pendingOperation()).isNull();
        assertThat(psp.refundKeys).as("the replay reuses the PSP key of the first attempt")
                .containsExactly(id + ":refund:refund-0001", id + ":refund:refund-0001");
        assertThat(payments.operations).filteredOn(o -> o.type() == OperationType.REFUND)
                .extracting(PaymentOperation::succeeded, o -> o.idempotencyKey().value())
                .containsExactly(tuple(true, "refund-0001"));
    }

    @Test
    void initiated_authorization_approved_by_the_psp_becomes_authorized() {
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.authorize(authorize("order-0001", 25_00)))
                .isInstanceOf(PspUnavailableException.class);
        PaymentId id = payments.only().id();
        clock.advance(Duration.ofMinutes(10));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(id, OperationType.AUTHORIZATION, Resolution.APPROVED, null));
        assertThat(payments.only().status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(psp.pspIdempotencyKeys).containsOnly(id + ":authorize").hasSize(2);
    }

    @Test
    void pending_capture_and_void_are_completed() {
        PaymentId captured = authorizedPayment("order-0001", 25_00);
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.capture(new CapturePaymentCommand(MERCHANT, captured, OptionalLong.of(20_00))))
                .isInstanceOf(PspUnavailableException.class);
        PaymentId voided = authorizedPayment("order-0002", 25_00);
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.voidPayment(new VoidPaymentCommand(MERCHANT, voided)))
                .isInstanceOf(PspUnavailableException.class);
        clock.advance(Duration.ofMinutes(10));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.count(Resolution.APPROVED)).isEqualTo(2);
        assertThat(payments.rows.get(captured).status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(payments.rows.get(captured).capturedAmount().amountMinor()).isEqualTo(20_00);
        assertThat(payments.rows.get(voided).status()).isEqualTo(PaymentStatus.VOIDED);
        assertThat(psp.captureKeys).containsOnly(captured + ":capture:2000");
        assertThat(psp.voidKeys).containsOnly(voided + ":void");
    }

    @Test
    void declined_follow_up_is_journaled_and_releases_the_claim() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        clock.advance(Duration.ofMinutes(10));
        psp.next(new PspResponse.Declined("refund_rejected"));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).extracting(Outcome::resolution).containsExactly(Resolution.DECLINED);
        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(stored.refundedAmount().amountMinor()).isZero();
        assertThat(stored.pendingOperation()).isNull();
        assertThat(payments.operations).last()
                .extracting(PaymentOperation::type, PaymentOperation::succeeded, PaymentOperation::failureCode)
                .containsExactly(OperationType.REFUND, false, "refund_rejected");
    }

    @Test
    void declined_authorization_marks_the_payment_failed() {
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.authorize(authorize("order-0001", 25_00)))
                .isInstanceOf(PspUnavailableException.class);
        clock.advance(Duration.ofMinutes(10));
        psp.next(new PspResponse.Declined("card_declined"));

        reconciliation.reconcile(COMMAND);

        assertThat(payments.only().status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payments.only().failureCode()).isEqualTo("card_declined");
    }

    @Test
    void still_unavailable_writes_nothing_and_the_next_run_retries() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        PaymentTransaction before = payments.rows.get(id);
        clock.advance(Duration.ofMinutes(10));
        psp.next(new PspResponse.Unavailable("timeout"));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).extracting(Outcome::resolution).containsExactly(Resolution.UNAVAILABLE);
        PaymentTransaction after = payments.rows.get(id);
        assertThat(after.version()).as("no write at all").isEqualTo(before.version());
        assertThat(after.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(after.pendingOperation()).isEqualTo(before.pendingOperation());

        clock.advance(Duration.ofMinutes(1));
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).extracting(Outcome::resolution)
                .containsExactly(Resolution.APPROVED);
    }

    @Test
    void a_concurrent_update_skips_that_payment_only() {
        PaymentId first = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(first, 4_00, "refund-0001");
        clock.advance(Duration.ofSeconds(1));
        PaymentId second = capturedPayment("order-0002", 10_00);
        refundWithUnknownOutcome(second, 4_00, "refund-0002");
        clock.advance(Duration.ofMinutes(10));
        // A client retry (or another replica) saves the first payment between our load and our save.
        payments.bumpVersionBeforeNextUpdate = true;

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(first, OperationType.REFUND, Resolution.CONCURRENT_UPDATE, null),
                new Outcome(second, OperationType.REFUND, Resolution.APPROVED, null));
        assertThat(payments.rows.get(first).pendingOperation()).as("left to whoever won").isNotNull();
        assertThat(payments.rows.get(second).pendingOperation()).isNull();
    }

    @Test
    void a_payment_not_old_enough_is_ignored() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        clock.advance(Duration.ofMinutes(4));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).isEmpty();
        assertThat(psp.refundKeys).as("only the original attempt").hasSize(1);
        assertThat(payments.rows.get(id).pendingOperation()).isNotNull();
    }

    @Test
    void a_payment_too_old_to_replay_without_psp_lookup_is_reported_for_manual_review_and_never_sent_again() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        PaymentTransaction before = payments.rows.get(id);
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.Unsupported());

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(id, OperationType.REFUND, Resolution.MANUAL_REVIEW, null));
        assertThat(psp.refundKeys).hasSize(1);
        assertThat(psp.lookupKeys).containsExactly(id + ":refund:refund-0001");
        assertThat(payments.rows.get(id).version()).as("no write").isEqualTo(before.version());
        assertThat(payments.rows.get(id).pendingOperation()).isNotNull();
    }

    @Test
    void a_refund_too_old_to_replay_found_approved_by_the_psp_lookup_is_completed_without_a_new_refund() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.Found(new PspResponse.Approved(new PspReference("ref_lost"))));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(id, OperationType.REFUND, Resolution.APPROVED, null));
        assertThat(psp.refundKeys).as("never sent again past max-age").hasSize(1);
        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.refundedAmount().amountMinor()).isEqualTo(4_00);
        assertThat(stored.pendingOperation()).isNull();
        assertThat(payments.operations).last()
                .extracting(PaymentOperation::type, PaymentOperation::succeeded, o -> o.pspReference().value())
                .containsExactly(OperationType.REFUND, true, "ref_lost");
    }

    @Test
    void an_authorization_the_psp_never_processed_expires_as_failed() {
        PaymentId id = initiatedPayment("order-0001");
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.NotFound());
        int authorizeCalls = psp.authorizeCalls;

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(id, OperationType.AUTHORIZATION, Resolution.EXPIRED, null));
        assertThat(psp.authorizeCalls).isEqualTo(authorizeCalls);
        assertThat(psp.lookupKeys).containsExactly(id + ":authorize");
        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(stored.failureCode()).isEqualTo(PaymentTransaction.RECONCILIATION_TIMEOUT);
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).as("resolved for good").isEmpty();
    }

    @Test
    void an_authorization_found_declined_by_the_psp_lookup_fails_with_the_psp_reason() {
        PaymentId id = initiatedPayment("order-0001");
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.Found(new PspResponse.Declined("card_declined")));

        assertThat(reconciliation.reconcile(COMMAND).outcomes()).containsExactly(
                new Outcome(id, OperationType.AUTHORIZATION, Resolution.DECLINED, null));
        assertThat(payments.rows.get(id).failureCode()).isEqualTo("card_declined");
    }

    @Test
    void a_capture_the_psp_never_processed_releases_the_claim_and_a_new_capture_goes_through() {
        PaymentId id = authorizedPayment("order-0001", 25_00);
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.of(20_00))))
                .isInstanceOf(PspUnavailableException.class);
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.NotFound());

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(id, OperationType.CAPTURE, Resolution.EXPIRED, null));
        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(stored.pendingOperation()).isNull();
        assertThat(payments.operations).last()
                .extracting(PaymentOperation::type, PaymentOperation::succeeded, PaymentOperation::failureCode)
                .containsExactly(OperationType.CAPTURE, false, PaymentTransaction.RECONCILIATION_TIMEOUT);

        service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.of(20_00)));
        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.CAPTURED);
    }

    @Test
    void an_unavailable_psp_lookup_writes_nothing_and_the_next_run_asks_again() {
        PaymentId id = initiatedPayment("order-0001");
        PaymentTransaction before = payments.rows.get(id);
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.Unavailable("timeout"));

        assertThat(reconciliation.reconcile(COMMAND).outcomes()).extracting(Outcome::resolution)
                .containsExactly(Resolution.UNAVAILABLE);
        assertThat(payments.rows.get(id).version()).isEqualTo(before.version());
        assertThat(payments.rows.get(id).updatedAt()).isEqualTo(before.updatedAt());

        psp.nextLookup(new PspLookup.NotFound());
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).extracting(Outcome::resolution)
                .containsExactly(Resolution.EXPIRED);
    }

    @Test
    void a_concurrent_update_during_a_lookup_skips_the_payment() {
        PaymentId id = initiatedPayment("order-0001");
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.NotFound());
        payments.bumpVersionBeforeNextUpdate = true;

        assertThat(reconciliation.reconcile(COMMAND).outcomes()).containsExactly(
                new Outcome(id, OperationType.AUTHORIZATION, Resolution.CONCURRENT_UPDATE, null));
        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.INITIATED);
    }

    @Test
    void the_age_limit_counts_from_the_first_psp_attempt_not_from_the_last_retry() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        clock.advance(Duration.ofHours(23));
        refundWithUnknownOutcome(id, 4_00, "refund-0001"); // client retry: updated_at moves, the claim does not
        clock.advance(Duration.ofHours(2));

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).extracting(Outcome::resolution).containsExactly(Resolution.MANUAL_REVIEW);
        assertThat(psp.refundKeys).hasSize(2);
    }

    @Test
    void a_run_replays_at_most_batch_size_payments_oldest_first() {
        PaymentId oldest = initiatedPayment("order-0001");
        clock.advance(Duration.ofSeconds(1));
        PaymentId middle = initiatedPayment("order-0002");
        clock.advance(Duration.ofSeconds(1));
        initiatedPayment("order-0003");
        clock.advance(Duration.ofMinutes(10));

        ReconciliationReport report = reconciliation.reconcile(
                new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), 2));

        assertThat(report.outcomes()).extracting(Outcome::paymentId).containsExactly(oldest, middle);
    }

    @Test
    void an_unexpected_error_on_one_payment_does_not_stop_the_batch() {
        PaymentId broken = initiatedPayment("order-0001");
        clock.advance(Duration.ofSeconds(1));
        PaymentId fine = initiatedPayment("order-0002");
        clock.advance(Duration.ofMinutes(10));
        payments.failUpdateNumber = 1;

        ReconciliationReport report = reconciliation.reconcile(COMMAND);

        assertThat(report.outcomes()).containsExactly(
                new Outcome(broken, OperationType.AUTHORIZATION, Resolution.ERROR, "IllegalStateException"),
                new Outcome(fine, OperationType.AUTHORIZATION, Resolution.APPROVED, null));
    }

    @Test
    void command_rejects_inconsistent_thresholds() {
        assertThatThrownBy(() -> new ReconcileCommand(Duration.ofHours(1), Duration.ofMinutes(5), 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ fixtures

    private PaymentId initiatedPayment(String key) {
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.authorize(authorize(key, 10_00))).isInstanceOf(PspUnavailableException.class);
        return payments.rows.values().stream().filter(p -> p.idempotencyKey().value().equals(key))
                .findFirst().orElseThrow().id();
    }

    private PaymentId authorizedPayment(String key, long amount) {
        return service.authorize(authorize(key, amount)).payment().id();
    }

    private PaymentId capturedPayment(String key, long amount) {
        PaymentId id = authorizedPayment(key, amount);
        service.capture(new CapturePaymentCommand(MERCHANT, id, OptionalLong.empty()));
        return id;
    }

    private void refundWithUnknownOutcome(PaymentId id, long amount, String key) {
        psp.next(new PspResponse.Unavailable("timeout"));
        assertThatThrownBy(() -> service.refund(new RefundPaymentCommand(MERCHANT, id, amount, new IdempotencyKey(key))))
                .isInstanceOf(PspUnavailableException.class);
    }

    private static AuthorizePaymentCommand authorize(String key, long amount) {
        return new AuthorizePaymentCommand(MERCHANT, new IdempotencyKey(key), Money.of(amount, "EUR"),
                new PspToken("tok_visa_4242"), new EncryptedPayload(new byte[64], "k1"));
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
