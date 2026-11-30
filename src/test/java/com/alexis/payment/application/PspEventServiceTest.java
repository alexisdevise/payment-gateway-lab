package com.alexis.payment.application;

import com.alexis.payment.application.PaymentServiceTest.InMemoryPayments;
import com.alexis.payment.domain.exception.ConcurrentPaymentUpdateException;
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
import com.alexis.payment.domain.model.PspContract;
import com.alexis.payment.domain.model.PspReference;
import com.alexis.payment.domain.model.PspToken;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Outcome;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.PspEvent;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Reason;
import com.alexis.payment.domain.port.in.HandlePspEventUseCase.Result;
import com.alexis.payment.domain.port.out.PspAdapterPort.PspResponse;
import com.alexis.payment.domain.port.out.PspContractPort;
import com.alexis.payment.domain.port.out.PspEventLogPort;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** The webhook use case with in-memory fakes: every match / mismatch rule, every pending type. No Spring, no DB. */
class PspEventServiceTest {

    private static final MerchantId MERCHANT = new MerchantId("merchant-demo");
    private static final String PSP = "acquirer_b";
    private static final String ACCOUNT = "acqb-acct-1";
    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final InMemoryPayments payments = new InMemoryPayments();
    private final InMemoryEventLog log = new InMemoryEventLog();
    private String contractAccount = ACCOUNT;
    private final PspContractPort contracts = new PspContractPort() {
        @Override
        public Optional<PspContract> findActiveContract(MerchantId merchantId) {
            return Optional.of(new PspContract(MERCHANT, PSP, contractAccount));
        }

        @Override
        public Optional<PspContract> findContract(MerchantId merchantId, String pspCode) {
            return findActiveContract(merchantId).filter(c -> c.pspCode().equals(pspCode));
        }
    };
    private final PspEventService service = new PspEventService(payments, payments::findById, log, contracts, clock);
    private int events;

    // ------------------------------------------------------------------ applied: every pending type

    @Test
    void approved_authorization_of_an_initiated_payment_is_applied() {
        PaymentId id = initiated(PSP, ACCOUNT, 49_90);

        Result result = service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 49_90, "pay_1"));

        assertThat(result).isEqualTo(new Result(Outcome.APPLIED, null, id));
        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(stored.pspReference()).isEqualTo(new PspReference("pay_1"));
        assertThat(payments.operations).extracting(PaymentOperation::type, PaymentOperation::succeeded)
                .containsExactly(tuple(OperationType.AUTHORIZATION, true));
        assertThat(log.recorded).singleElement().satisfies(e -> {
            assertThat(e.outcome()).isEqualTo("APPLIED");
            assertThat(e.paymentId()).isEqualTo(id);
            assertThat(e.reason()).isNull();
        });
    }

    @Test
    void declined_authorization_fails_the_payment_with_the_mapped_code() {
        PaymentId id = initiated(PSP, ACCOUNT, 49_90);

        assertThat(service.handle(declined(OperationType.AUTHORIZATION, id + ":authorize", 49_90, "card_declined"))
                .outcome()).isEqualTo(Outcome.APPLIED);

        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payments.rows.get(id).failureCode()).isEqualTo("card_declined");
    }

    @Test
    void pending_capture_approved_or_declined_is_applied() {
        PaymentId captured = withPendingCapture(30_00);
        PaymentId refused = withPendingCapture(30_00);

        assertThat(service.handle(approved(OperationType.CAPTURE, captured + ":capture:3000", 30_00, "op_cap"))
                .outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(service.handle(declined(OperationType.CAPTURE, refused + ":capture:3000", 30_00, "psp_refused"))
                .outcome()).isEqualTo(Outcome.APPLIED);

        assertThat(payments.rows.get(captured).status()).isEqualTo(PaymentStatus.CAPTURED);
        assertThat(payments.rows.get(captured).capturedAmount()).isEqualTo(eur(30_00));
        assertThat(payments.rows.get(captured).pendingOperation()).isNull();
        assertThat(payments.rows.get(refused).status()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(payments.rows.get(refused).pendingOperation()).as("claim released").isNull();
    }

    @Test
    void pending_void_approved_is_applied() {
        PaymentId id = authorized(PSP, ACCOUNT, 20_00);
        update(id, p -> p.beginVoid(NOW));

        assertThat(service.handle(approved(OperationType.VOID, id + ":void", 20_00, "op_rev")).outcome())
                .isEqualTo(Outcome.APPLIED);

        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.VOIDED);
    }

    @Test
    void pending_refund_approved_is_applied_with_its_client_key() {
        PaymentId id = withPendingRefund(50_00, 20_00, "refund-0001");

        assertThat(service.handle(approved(OperationType.REFUND, id + ":refund:refund-0001", 20_00, "op_ref"))
                .outcome()).isEqualTo(Outcome.APPLIED);

        PaymentTransaction stored = payments.rows.get(id);
        assertThat(stored.status()).as("partial refund").isEqualTo(PaymentStatus.CAPTURED);
        assertThat(stored.refundedAmount()).isEqualTo(eur(20_00));
        assertThat(stored.pendingOperation()).isNull();
    }

    // ------------------------------------------------------------------ duplicates

    @Test
    void a_redelivered_event_id_is_never_applied_twice() {
        PaymentId id = withPendingRefund(50_00, 20_00, "refund-0001");
        PspEvent event = approved(OperationType.REFUND, id + ":refund:refund-0001", 20_00, "op_ref");

        assertThat(service.handle(event).outcome()).isEqualTo(Outcome.APPLIED);
        long version = payments.rows.get(id).version();
        assertThat(service.handle(event)).isEqualTo(new Result(Outcome.DUPLICATE, null, null));

        assertThat(payments.rows.get(id).version()).isEqualTo(version);
        assertThat(payments.rows.get(id).refundedAmount()).isEqualTo(eur(20_00));
        assertThat(log.recorded).hasSize(1);
    }

    @Test
    void a_concurrent_delivery_that_lost_the_insert_is_a_duplicate() {
        PaymentId id = initiated(PSP, ACCOUNT, 10_00);
        log.duplicateOnNextRecord = true; // the other delivery inserted between exists() and record()

        assertThat(service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1")).outcome())
                .isEqualTo(Outcome.DUPLICATE);
        assertThat(payments.rows.get(id).status()).as("nothing saved by this one").isEqualTo(PaymentStatus.INITIATED);
    }

    // ------------------------------------------------------------------ ignored: identity mismatches

    @Test
    void a_key_that_does_not_start_with_one_of_our_payment_ids_is_ignored() {
        for (String key : new String[]{"not-a-payment:authorize", "authorize",
                "0E0E0E0E-0000-0000-0000-000000000000:authorize"}) {
            Result result = service.handle(approved(OperationType.AUTHORIZATION, key, 10_00, "pay_1"));
            assertThat(result).as(key).isEqualTo(new Result(Outcome.IGNORED, Reason.UNKNOWN_REFERENCE, null));
        }
    }

    @Test
    void an_unknown_payment_is_ignored_and_recorded_without_payment() {
        PaymentId unknown = PaymentId.newId();

        assertThat(service.handle(approved(OperationType.AUTHORIZATION, unknown + ":authorize", 10_00, "pay_1")))
                .isEqualTo(new Result(Outcome.IGNORED, Reason.UNKNOWN_PAYMENT, null));
        assertThat(log.recorded).singleElement().satisfies(e -> assertThat(e.paymentId()).isNull());
    }

    @Test
    void an_event_of_another_psp_is_ignored() {
        PaymentId id = initiated("SANDBOX", ACCOUNT, 10_00);

        assertIgnored(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1"), id,
                Reason.PSP_MISMATCH);
    }

    @Test
    void an_event_of_another_psp_account_is_ignored() {
        PaymentId id = initiated(PSP, ACCOUNT, 10_00);

        assertIgnored(new PspEvent(PSP, nextEventId(), OperationType.AUTHORIZATION, "acqb-acct-OTHER",
                id + ":authorize", eur(10_00), new PspResponse.Approved(new PspReference("pay_1")), NOW), id,
                Reason.ACCOUNT_MISMATCH);
    }

    @Test
    void the_account_falls_back_to_the_merchant_contract_for_payments_stored_without_one() {
        PaymentId id = PaymentId.newId();
        payments.insert(PaymentTransaction.rehydrate(id, MERCHANT, new IdempotencyKey("order-" + id),
                "fp", eur(10_00), PSP, null, new PspToken("tok_visa_4242"), new EncryptedPayload(new byte[64], "k1"),
                PaymentStatus.INITIATED, eur(0), eur(0), null, null, null, NOW, NOW, 0));

        contractAccount = "acqb-acct-OTHER";
        assertThat(service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1")).reason())
                .isEqualTo(Reason.ACCOUNT_MISMATCH);
        contractAccount = ACCOUNT;
        assertThat(service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1")).outcome())
                .isEqualTo(Outcome.APPLIED);
    }

    @Test
    void a_key_that_is_not_the_one_we_build_for_that_operation_is_ignored() {
        PaymentId id = withPendingCapture(30_00);

        // Type and key disagree, capture amount and key disagree, refund key invalid, authorization key of a follow-up.
        assertIgnored(approved(OperationType.CAPTURE, id + ":void", 30_00, "op_1"), id, Reason.REFERENCE_MISMATCH);
        assertIgnored(approved(OperationType.CAPTURE, id + ":capture:2999", 30_00, "op_1"), id,
                Reason.REFERENCE_MISMATCH);
        assertIgnored(approved(OperationType.REFUND, id + ":refund:x", 30_00, "op_1"), id, Reason.REFERENCE_MISMATCH);
        assertIgnored(approved(OperationType.AUTHORIZATION, id + ":capture:3000", 30_00, "op_1"), id,
                Reason.REFERENCE_MISMATCH);
    }

    @Test
    void an_amount_or_currency_that_differs_from_the_pending_operation_is_ignored() {
        PaymentId initiated = initiated(PSP, ACCOUNT, 10_00);
        assertIgnored(approved(OperationType.AUTHORIZATION, initiated + ":authorize", 10_01, "pay_1"), initiated,
                Reason.AMOUNT_MISMATCH);
        assertIgnored(new PspEvent(PSP, nextEventId(), OperationType.AUTHORIZATION, ACCOUNT, initiated + ":authorize",
                Money.of(10_00, "USD"), new PspResponse.Approved(new PspReference("pay_1")), NOW), initiated,
                Reason.AMOUNT_MISMATCH);

        PaymentId refund = withPendingRefund(50_00, 20_00, "refund-0001");
        assertIgnored(approved(OperationType.REFUND, refund + ":refund:refund-0001", 25_00, "op_r"), refund,
                Reason.AMOUNT_MISMATCH);
    }

    @Test
    void a_capture_event_in_another_currency_is_a_mismatch_not_a_conflict() {
        PaymentId id = withPendingCapture(30_00);
        update(id, p -> p.capture(eur(30_00), new PspReference("op_c"), NOW));

        // Same key (<id>:capture:3000) and minor amount, but USD: not about this payment's capture.
        assertIgnored(new PspEvent(PSP, nextEventId(), OperationType.CAPTURE, ACCOUNT, id + ":capture:3000",
                Money.of(30_00, "USD"), new PspResponse.Approved(new PspReference("op_c")), NOW), id,
                Reason.AMOUNT_MISMATCH);
    }

    // ------------------------------------------------------------------ not pending: against our records

    @Test
    void a_decline_for_another_operation_than_the_pending_one_changes_nothing() {
        PaymentId id = withPendingCapture(30_00);

        assertIgnored(declined(OperationType.CAPTURE, id + ":capture:1000", 10_00, "psp_refused"), id,
                Reason.NOT_PENDING);
        assertIgnored(declined(OperationType.VOID, id + ":void", 30_00, "psp_refused"), id, Reason.NOT_PENDING);
        assertThat(payments.rows.get(id).pendingOperation()).as("capture still claimed").isNotNull();
    }

    @Test
    void a_late_event_with_the_outcome_already_recorded_is_ignored() {
        // Resolved first by the synchronous answer / reconciliation, then the webhook comes.
        PaymentId id = authorized(PSP, ACCOUNT, 10_00);
        assertIgnored(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_" + id.value()), id,
                Reason.ALREADY_RESOLVED);

        PaymentId failed = initiated(PSP, ACCOUNT, 10_00);
        update(failed, p -> p.markAuthorizationDeclined("card_declined", NOW));
        assertIgnored(declined(OperationType.AUTHORIZATION, failed + ":authorize", 10_00, "card_declined"), failed,
                Reason.ALREADY_RESOLVED);

        PaymentId captured = withPendingCapture(30_00);
        update(captured, p -> p.capture(eur(30_00), new PspReference("op_c"), NOW));
        assertIgnored(approved(OperationType.CAPTURE, captured + ":capture:3000", 30_00, "op_c"), captured,
                Reason.ALREADY_RESOLVED);

        PaymentId refunded = withPendingRefund(50_00, 20_00, "refund-0002");
        update(refunded, p -> p.refund(eur(20_00), new PspReference("op_r"), new IdempotencyKey("refund-0002"), NOW));
        assertIgnored(approved(OperationType.REFUND, refunded + ":refund:refund-0002", 20_00, "op_r"), refunded,
                Reason.ALREADY_RESOLVED);
    }

    // ------------------------------------------------------------------ conflicts: never an overwrite

    @Test
    void an_approval_of_an_authorization_failed_here_is_a_conflict_and_changes_nothing() {
        PaymentId id = initiated(PSP, ACCOUNT, 10_00);
        update(id, p -> p.expireAuthorization(NOW)); // reconciliation gave it up

        Result result = service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1"));

        assertThat(result).isEqualTo(new Result(Outcome.CONFLICT, Reason.OUTCOME_MISMATCH, id));
        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(log.recorded).last().satisfies(e -> assertThat(e.outcome()).isEqualTo("CONFLICT"));
    }

    @Test
    void a_decline_of_an_authorization_approved_here_is_a_conflict() {
        PaymentId id = authorized(PSP, ACCOUNT, 10_00);

        assertThat(service.handle(declined(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "card_declined")))
                .isEqualTo(new Result(Outcome.CONFLICT, Reason.OUTCOME_MISMATCH, id));
        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void an_approval_under_another_psp_reference_is_a_conflict() {
        PaymentId id = authorized(PSP, ACCOUNT, 10_00);

        assertThat(service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_OTHER")))
                .isEqualTo(new Result(Outcome.CONFLICT, Reason.OUTCOME_MISMATCH, id));
    }

    @Test
    void an_approved_follow_up_never_recorded_here_is_a_conflict() {
        PaymentId id = authorized(PSP, ACCOUNT, 30_00); // nothing pending, nothing captured

        assertThat(service.handle(approved(OperationType.CAPTURE, id + ":capture:3000", 30_00, "op_c")))
                .isEqualTo(new Result(Outcome.CONFLICT, Reason.APPROVED_NOT_RECORDED, id));
        assertThat(service.handle(approved(OperationType.VOID, id + ":void", 30_00, "op_v")))
                .isEqualTo(new Result(Outcome.CONFLICT, Reason.APPROVED_NOT_RECORDED, id));
        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.AUTHORIZED);
    }

    @Test
    void a_decline_of_a_refund_journaled_as_approved_is_a_conflict() {
        PaymentId id = withPendingRefund(50_00, 20_00, "refund-0003");
        update(id, p -> p.refund(eur(20_00), new PspReference("op_r"), new IdempotencyKey("refund-0003"), NOW));

        assertThat(service.handle(declined(OperationType.REFUND, id + ":refund:refund-0003", 20_00, "psp_refused")))
                .isEqualTo(new Result(Outcome.CONFLICT, Reason.OUTCOME_MISMATCH, id));
        assertThat(payments.rows.get(id).refundedAmount()).isEqualTo(eur(20_00));
    }

    // ------------------------------------------------------------------ optimistic lock

    @Test
    void a_lost_optimistic_lock_is_retried_once_on_the_fresh_payment() {
        PaymentId id = initiated(PSP, ACCOUNT, 10_00);
        log.concurrentUpdates = 1;

        assertThat(service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1")).outcome())
                .isEqualTo(Outcome.APPLIED);
        assertThat(log.recordCalls).isEqualTo(2);
        assertThat(log.recorded).hasSize(1);
    }

    @Test
    void a_second_lost_lock_goes_up_and_records_nothing() {
        PaymentId id = initiated(PSP, ACCOUNT, 10_00);
        log.concurrentUpdates = 2;

        assertThatThrownBy(() -> service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00,
                "pay_1"))).isInstanceOf(ConcurrentPaymentUpdateException.class);
        assertThat(log.recordCalls).isEqualTo(PspEventService.ATTEMPTS);
        assertThat(log.recorded).as("redelivered later, applied then").isEmpty();
        assertThat(payments.rows.get(id).status()).isEqualTo(PaymentStatus.INITIATED);
    }

    @Test
    void a_payment_resolved_between_two_attempts_is_evaluated_again() {
        PaymentId id = initiated(PSP, ACCOUNT, 10_00);
        // The client retry resolved it with the same outcome while this event was being applied.
        log.beforeNextRecord = () -> update(id, p -> p.markAuthorized(new PspReference("pay_1"), NOW));

        assertThat(service.handle(approved(OperationType.AUTHORIZATION, id + ":authorize", 10_00, "pay_1")))
                .isEqualTo(new Result(Outcome.IGNORED, Reason.ALREADY_RESOLVED, id));
        assertThat(payments.operations).as("one authorization journaled, not two").hasSize(1);
    }

    @Test
    void events_are_validated_whatever_the_connector_checked() {
        PaymentId id = PaymentId.newId();
        assertThatThrownBy(() -> new PspEvent(PSP, "evt 1", OperationType.AUTHORIZATION, ACCOUNT, id + ":authorize",
                eur(1), new PspResponse.Approved(new PspReference("p")), NOW)).hasMessageContaining("eventId");
        assertThatThrownBy(() -> new PspEvent(PSP, "evt_1", OperationType.AUTHORIZATION, ACCOUNT, id + ":authorize",
                eur(0), new PspResponse.Approved(new PspReference("p")), NOW)).hasMessageContaining("amount");
        assertThatThrownBy(() -> new PspEvent(PSP, "evt_1", OperationType.AUTHORIZATION, ACCOUNT, id + ":auth orize",
                eur(1), new PspResponse.Approved(new PspReference("p")), NOW)).hasMessageContaining("pspIdempotencyKey");
        assertThatThrownBy(() -> new PspEvent(PSP, "evt_1", OperationType.AUTHORIZATION, ACCOUNT, id + ":authorize",
                eur(1), new PspResponse.Unavailable("x"), NOW)).hasMessageContaining("final outcome");
        assertThatThrownBy(() -> new PspEvent(PSP, "evt_1", OperationType.AUTHORIZATION, ACCOUNT, id + ":authorize",
                eur(1), new PspResponse.Declined("Card Declined!"), NOW)).hasMessageContaining("reasonCode");
    }

    // ------------------------------------------------------------------ helpers

    private void assertIgnored(PspEvent event, PaymentId id, String reason) {
        long version = payments.rows.get(id).version();
        assertThat(service.handle(event)).isEqualTo(new Result(Outcome.IGNORED, reason, id));
        assertThat(payments.rows.get(id).version()).as("payment unchanged").isEqualTo(version);
        assertThat(log.recorded).last().satisfies(e -> {
            assertThat(e.outcome()).isEqualTo("IGNORED");
            assertThat(e.reason()).isEqualTo(reason);
        });
    }

    private PspEvent approved(OperationType type, String key, long amount, String reference) {
        return new PspEvent(PSP, nextEventId(), type, ACCOUNT, key, eur(amount),
                new PspResponse.Approved(new PspReference(reference)), NOW);
    }

    private PspEvent declined(OperationType type, String key, long amount, String code) {
        return new PspEvent(PSP, nextEventId(), type, ACCOUNT, key, eur(amount), new PspResponse.Declined(code), NOW);
    }

    private String nextEventId() {
        return "evt_" + (++events);
    }

    private PaymentId initiated(String psp, String account, long amount) {
        PaymentId id = PaymentId.newId();
        payments.insert(PaymentTransaction.initiate(id, MERCHANT, new IdempotencyKey("order-" + id), "fp",
                eur(amount), psp, account, new PspToken("tok_visa_4242"), new EncryptedPayload(new byte[64], "k1"),
                NOW.minus(Duration.ofMinutes(1))));
        return id;
    }

    private PaymentId authorized(String psp, String account, long amount) {
        PaymentId id = initiated(psp, account, amount);
        update(id, p -> p.markAuthorized(new PspReference("pay_" + id.value()), NOW));
        return id;
    }

    private PaymentId withPendingCapture(long amount) {
        PaymentId id = authorized(PSP, ACCOUNT, amount);
        update(id, p -> p.beginCapture(eur(amount), NOW));
        return id;
    }

    private PaymentId withPendingRefund(long captured, long refund, String key) {
        PaymentId id = withPendingCapture(captured);
        update(id, p -> p.capture(eur(captured), new PspReference("op_cap_" + id.value()), NOW));
        update(id, p -> p.beginRefund(eur(refund), new IdempotencyKey(key), NOW));
        return id;
    }

    private void update(PaymentId id, java.util.function.Consumer<PaymentTransaction> change) {
        PaymentTransaction payment = payments.findById(id).orElseThrow();
        change.accept(payment);
        payments.update(payment);
    }

    private static Money eur(long minor) {
        return Money.of(minor, "EUR");
    }

    /** Same contract as the JPA adapter: duplicate first, then the payment save, both or nothing. */
    private final class InMemoryEventLog implements PspEventLogPort {
        final List<ProcessedEvent> recorded = new ArrayList<>();
        boolean duplicateOnNextRecord;
        int concurrentUpdates;
        int recordCalls;
        Runnable beforeNextRecord;

        @Override
        public boolean exists(String pspCode, String eventId) {
            return recorded.stream().anyMatch(e -> e.pspCode().equals(pspCode) && e.eventId().equals(eventId));
        }

        @Override
        public void record(ProcessedEvent event, PaymentTransaction changedPayment) {
            recordCalls++;
            if (beforeNextRecord != null) {
                Runnable hook = beforeNextRecord;
                beforeNextRecord = null;
                hook.run();
            }
            if (duplicateOnNextRecord || exists(event.pspCode(), event.eventId())) {
                duplicateOnNextRecord = false;
                throw new DuplicatePspEventException(event.pspCode(), event.eventId());
            }
            if (changedPayment != null) {
                if (concurrentUpdates > 0) {
                    concurrentUpdates--;
                    throw new ConcurrentPaymentUpdateException(changedPayment.id());
                }
                payments.update(changedPayment);
            }
            recorded.add(event);
        }
    }
}
