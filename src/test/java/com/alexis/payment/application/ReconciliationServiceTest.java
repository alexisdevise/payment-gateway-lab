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
import com.alexis.payment.domain.port.out.PspAdapterPort.AuthorizationRequest;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspLookup;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.alexis.payment.domain.port.out.PspContractPort;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** The reconciliation use case with the fakes of {@link PaymentServiceTest}: no Spring, no DB. */
class ReconciliationServiceTest {

    private static final MerchantId MERCHANT = new MerchantId("merchant-demo");
    private static final Duration RETRY_BACKOFF = Duration.ofMinutes(5);
    private static final Duration MANUAL_REVIEW_BACKOFF = Duration.ofHours(1);
    private static final ReconcileCommand COMMAND = command(100);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-28T10:00:00Z"));
    private final InMemoryPayments payments = new InMemoryPayments();
    private final ScriptedPsp psp = new ScriptedPsp();
    /** Merchant account of the merchant's contract as it stands now: a test may correct it after authorization. */
    private String currentAccount = "acct";
    private final PspContractPort contracts = new PspContractPort() {
        @Override
        public Optional<PspContract> findActiveContract(MerchantId merchantId) {
            return Optional.of(new PspContract(MERCHANT, "SANDBOX", currentAccount))
                    .filter(c -> c.merchantId().equals(merchantId));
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
    void still_unavailable_writes_nothing_and_is_replayed_again_after_the_retry_backoff() {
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

        int refundCalls = psp.refundKeys.size();
        clock.advance(Duration.ofMinutes(1));
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).as("deferred: not replayed on every run").isEmpty();
        assertThat(psp.refundKeys).hasSize(refundCalls);

        clock.advance(RETRY_BACKOFF);
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).extracting(Outcome::resolution)
                .containsExactly(Resolution.APPROVED);
    }

    @Test
    void payments_still_unavailable_do_not_head_every_batch() {
        // Two payments the PSP keeps answering "unavailable" for (rejected request, or circuit open), one per run.
        PaymentId poisoned = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(poisoned, 4_00, "refund-0001");
        clock.advance(Duration.ofSeconds(1));
        PaymentId behind = capturedPayment("order-0002", 10_00);
        refundWithUnknownOutcome(behind, 4_00, "refund-0002");
        clock.advance(Duration.ofMinutes(10));
        ReconcileCommand onePerRun = command(1);
        psp.next(new PspResponse.Unavailable("psp_http_400"));

        assertThat(reconciliation.reconcile(onePerRun).outcomes()).extracting(Outcome::paymentId)
                .containsExactly(poisoned);
        clock.advance(Duration.ofMinutes(1));
        assertThat(reconciliation.reconcile(onePerRun).outcomes())
                .as("the next run gets to the payment behind it").extracting(Outcome::paymentId, Outcome::resolution)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(behind, Resolution.APPROVED));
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
        assertThat(payments.nextLookupAt).containsEntry(id, clock.instant().plus(MANUAL_REVIEW_BACKOFF));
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
        assertThat(payments.rows.get(id).version()).as("deferral is job metadata: no version bump")
                .isEqualTo(before.version());
        assertThat(payments.rows.get(id).updatedAt()).isEqualTo(before.updatedAt());
        assertThat(payments.nextLookupAt).containsEntry(id, clock.instant().plus(RETRY_BACKOFF));

        psp.nextLookup(new PspLookup.NotFound());
        clock.advance(Duration.ofMinutes(1));
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).as("deferred: the PSP is not asked every run")
                .isEmpty();
        assertThat(psp.lookupKeys).hasSize(1);
        clock.advance(RETRY_BACKOFF);
        assertThat(reconciliation.reconcile(COMMAND).outcomes()).extracting(Outcome::resolution)
                .containsExactly(Resolution.EXPIRED);
    }

    @Test
    void lookups_that_resolve_nothing_cannot_starve_the_payments_behind_them() {
        // batchSize + 1 payments the PSP cannot look up, all older than one it can.
        List<PaymentId> unsupported = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            unsupported.add(initiatedPayment("order-000" + i));
            clock.advance(Duration.ofSeconds(1));
        }
        PaymentId neverProcessed = initiatedPayment("order-0009");
        psp.alwaysLookup(AuthorizationRequest.pspIdempotencyKey(neverProcessed), new PspLookup.NotFound());
        clock.advance(Duration.ofHours(25));
        ReconcileCommand twoPerRun = command(2);

        ReconciliationReport first = reconciliation.reconcile(twoPerRun);
        assertThat(first.outcomes()).extracting(Outcome::paymentId, Outcome::resolution).containsExactly(
                tuple(unsupported.get(0), Resolution.MANUAL_REVIEW),
                tuple(unsupported.get(1), Resolution.MANUAL_REVIEW));
        assertThat(first.stalePayments()).as("whole backlog, not capped by the batch size").isEqualTo(4);

        clock.advance(Duration.ofMinutes(1));
        ReconciliationReport second = reconciliation.reconcile(twoPerRun);

        assertThat(second.outcomes()).extracting(Outcome::paymentId, Outcome::resolution).containsExactly(
                tuple(unsupported.get(2), Resolution.MANUAL_REVIEW), tuple(neverProcessed, Resolution.EXPIRED));
        assertThat(payments.rows.get(neverProcessed).status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(second.stalePayments()).as("deferred payments still count").isEqualTo(3);

        clock.advance(Duration.ofMinutes(1));
        assertThat(reconciliation.reconcile(twoPerRun).outcomes()).as("all deferred for manual-review-backoff")
                .isEmpty();
        clock.advance(MANUAL_REVIEW_BACKOFF);
        assertThat(reconciliation.reconcile(twoPerRun).outcomes()).extracting(Outcome::paymentId)
                .as("reported again, earliest deferrals first (same instant: id order)")
                .containsExactlyInAnyOrder(unsupported.get(0), unsupported.get(1));
    }

    @Test
    void follow_ups_and_lookups_go_to_the_psp_account_the_payment_was_authorized_on() {
        PaymentId id = capturedPayment("order-0001", 10_00);
        refundWithUnknownOutcome(id, 4_00, "refund-0001");
        currentAccount = "acct-corrected"; // the merchant's contract is migrated after the authorization
        psp.accounts.clear();
        clock.advance(Duration.ofHours(25));
        psp.nextLookup(new PspLookup.Found(new PspResponse.Approved(new PspReference("ref_lost"))));

        assertThat(reconciliation.reconcile(COMMAND).outcomes()).extracting(Outcome::resolution)
                .containsExactly(Resolution.APPROVED);
        service.capture(new CapturePaymentCommand(MERCHANT, authorizedPayment("order-0002", 5_00),
                OptionalLong.empty()));

        assertThat(psp.accounts).as("lookup on the stored account, new payments on the current one")
                .containsExactly("acct", "acct-corrected", "acct-corrected");
    }

    @Test
    void a_payment_stored_without_its_psp_account_falls_back_to_the_current_contract() {
        PaymentId id = initiatedPayment("order-0001");
        PaymentTransaction p = payments.rows.get(id);
        // Row from before V3 that had no matching contract to backfill from.
        payments.rows.put(id, PaymentTransaction.rehydrate(p.id(), p.merchantId(), p.idempotencyKey(),
                p.requestFingerprint(), p.amount(), p.pspCode(), null, p.pspToken(), p.encryptedPayload(), p.status(),
                p.capturedAmount(), p.refundedAmount(), p.pspReference(), p.failureCode(), p.pendingOperation(),
                p.createdAt(), p.updatedAt(), p.version()));
        currentAccount = "acct-now";
        psp.accounts.clear();
        clock.advance(Duration.ofHours(25));

        reconciliation.reconcile(COMMAND);

        assertThat(psp.accounts).containsExactly("acct-now");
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

        ReconciliationReport report = reconciliation.reconcile(command(2));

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
        assertThatThrownBy(() -> new ReconcileCommand(Duration.ofHours(1), Duration.ofMinutes(5), 10, RETRY_BACKOFF,
                MANUAL_REVIEW_BACKOFF)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(1), 0, RETRY_BACKOFF,
                MANUAL_REVIEW_BACKOFF)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(1), 10, Duration.ZERO,
                MANUAL_REVIEW_BACKOFF)).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ fixtures

    private static ReconcileCommand command(int batchSize) {
        return new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), batchSize, RETRY_BACKOFF,
                MANUAL_REVIEW_BACKOFF);
    }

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
