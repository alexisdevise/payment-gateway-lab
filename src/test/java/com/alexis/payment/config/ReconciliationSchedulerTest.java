package com.alexis.payment.config;

import com.alexis.payment.adapter.in.scheduling.ReconciliationProperties;
import com.alexis.payment.adapter.in.scheduling.ReconciliationScheduler;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconciliationReport;
import com.alexis.payment.domain.model.OperationType;
import com.alexis.payment.domain.model.PaymentId;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Outcome;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.Resolution;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The scheduled trigger alone: wiring, on/off switch, Duration formats, and the thresholds handed to the use case. */
class ReconciliationSchedulerTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ReconciliationSchedulingConfiguration.class, RecordingUseCase.class)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(Clock.class, Clock::systemUTC)
            .withPropertyValues(
                    "payment.reconciliation.initial-delay=0s",
                    "payment.reconciliation.fixed-delay=50ms",
                    "payment.reconciliation.min-age=5m",
                    "payment.reconciliation.max-age=24h",
                    "payment.reconciliation.batch-size=7",
                    "payment.reconciliation.lookup-retry-backoff=5m",
                    "payment.reconciliation.manual-review-backoff=1h");

    @Test
    void enabled_job_runs_repeatedly_with_the_configured_thresholds() {
        runner.withPropertyValues("payment.reconciliation.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(ReconciliationScheduler.class);
            RecordingUseCase useCase = context.getBean(RecordingUseCase.class);

            assertThat(useCase.runs.await(5, TimeUnit.SECONDS)).as("two runs, fixed delay").isTrue();
            assertThat(useCase.commands.getFirst())
                    .isEqualTo(new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), 7,
                            Duration.ofMinutes(5), Duration.ofHours(1)));
        });
    }

    @Test
    void disabled_or_unset_means_no_trigger_at_all() {
        runner.withPropertyValues("payment.reconciliation.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ReconciliationScheduler.class));
        runner.run(context -> assertThat(context).doesNotHaveBean(ReconciliationScheduler.class));
    }

    @Test
    void inconsistent_thresholds_fail_the_startup() {
        runner.withPropertyValues("payment.reconciliation.enabled=true", "payment.reconciliation.max-age=1m")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void each_run_records_outcomes_manual_review_backlog_and_last_success() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        Instant end = Instant.parse("2026-11-29T10:00:00Z");
        PaymentId stuck = new PaymentId(UUID.randomUUID());
        List<ReconciliationReport> reports = new ArrayList<>(List.of(
                new ReconciliationReport(List.of(
                        new Outcome(new PaymentId(UUID.randomUUID()), OperationType.REFUND, Resolution.APPROVED, null),
                        new Outcome(new PaymentId(UUID.randomUUID()), OperationType.AUTHORIZATION, Resolution.EXPIRED,
                                null),
                        new Outcome(stuck, OperationType.CAPTURE, Resolution.MANUAL_REVIEW, null)), 12),
                new ReconciliationReport(List.of(), 11)));
        ReconciliationScheduler scheduler = new ReconciliationScheduler(command -> reports.removeFirst(),
                properties(), registry, Clock.fixed(end, ZoneOffset.UTC));

        assertThat(registry.get(ReconciliationScheduler.LAST_SUCCESS).gauge().value()).as("no run yet").isZero();
        scheduler.run();

        assertThat(registry.get(ReconciliationScheduler.OUTCOMES)
                .tags("operation", "REFUND", "resolution", "APPROVED").counter().count()).isEqualTo(1);
        assertThat(registry.get(ReconciliationScheduler.OUTCOMES)
                .tags("operation", "AUTHORIZATION", "resolution", "EXPIRED").counter().count()).isEqualTo(1);
        assertThat(registry.get(ReconciliationScheduler.MANUAL_REVIEW).gauge().value()).isEqualTo(1);
        assertThat(registry.get(ReconciliationScheduler.STALE).gauge().value()).as("whole backlog").isEqualTo(12);
        assertThat(registry.get(ReconciliationScheduler.LAST_SUCCESS).gauge().value())
                .isEqualTo(end.getEpochSecond());
        assertThat(registry.get(ReconciliationScheduler.RUNS).tag("result", "success").timer().count()).isEqualTo(1);
        assertThat(registry.scrape()).as("names queried by the alert rules and the dashboard").contains(
                "payment_reconciliation_outcomes_total{", "payment_reconciliation_runs_seconds_count{",
                "payment_reconciliation_manual_review_payments ", "payment_reconciliation_stale_payments ",
                "payment_reconciliation_last_success_seconds ");
        assertThat(registry.getMeters()).as("no payment id in any tag").allSatisfy(meter ->
                assertThat(meter.getId().getTags().toString()).doesNotContain(stuck.value().toString()));

        scheduler.run();
        assertThat(registry.get(ReconciliationScheduler.MANUAL_REVIEW).gauge().value())
                .as("a gauge of the last run, not a running total").isZero();
        assertThat(registry.get(ReconciliationScheduler.STALE).gauge().value()).isEqualTo(11);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void a_failed_run_is_timed_as_error_logged_by_class_name_and_keeps_the_last_success(CapturedOutput output) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReconciliationScheduler scheduler = new ReconciliationScheduler(command -> {
            throw new IllegalStateException("database down, parameter 'secret-ish'");
        }, properties(), registry, Clock.systemUTC());

        assertThatThrownBy(scheduler::run).as("rethrown for the scheduler").isInstanceOf(IllegalStateException.class);

        assertThat(output.getOut()).contains("Reconciliation run failed: IllegalStateException")
                .doesNotContain("secret-ish");

        assertThat(registry.get(ReconciliationScheduler.RUNS).tag("result", "error").timer().count()).isEqualTo(1);
        assertThat(registry.get(ReconciliationScheduler.LAST_SUCCESS).gauge().value()).isZero();
    }

    private static ReconciliationProperties properties() {
        return new ReconciliationProperties(true, Duration.ZERO, Duration.ofMinutes(1), Duration.ofMinutes(5),
                Duration.ofHours(24), 100, Duration.ofMinutes(5), Duration.ofHours(1));
    }

    @Configuration
    @EnableConfigurationProperties(ReconciliationProperties.class)
    static class RecordingUseCase implements ReconcilePaymentsUseCase {
        final CountDownLatch runs = new CountDownLatch(2);
        final List<ReconcileCommand> commands = new CopyOnWriteArrayList<>();

        @Override
        public ReconciliationReport reconcile(ReconcileCommand command) {
            commands.add(command);
            runs.countDown();
            return new ReconciliationReport(List.of(), 0);
        }
    }
}
