package com.alexis.payment.config;

import com.alexis.payment.adapter.in.scheduling.ReconciliationProperties;
import com.alexis.payment.adapter.in.scheduling.ReconciliationScheduler;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconcileCommand;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase.ReconciliationReport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The scheduled trigger alone: wiring, on/off switch, Duration formats, and the thresholds handed to the use case. */
class ReconciliationSchedulerTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ReconciliationSchedulingConfiguration.class, RecordingUseCase.class)
            .withPropertyValues(
                    "payment.reconciliation.initial-delay=0s",
                    "payment.reconciliation.fixed-delay=50ms",
                    "payment.reconciliation.min-age=5m",
                    "payment.reconciliation.max-age=24h",
                    "payment.reconciliation.batch-size=7");

    @Test
    void enabled_job_runs_repeatedly_with_the_configured_thresholds() {
        runner.withPropertyValues("payment.reconciliation.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(ReconciliationScheduler.class);
            RecordingUseCase useCase = context.getBean(RecordingUseCase.class);

            assertThat(useCase.runs.await(5, TimeUnit.SECONDS)).as("two runs, fixed delay").isTrue();
            assertThat(useCase.commands.getFirst())
                    .isEqualTo(new ReconcileCommand(Duration.ofMinutes(5), Duration.ofHours(24), 7));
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

    @Configuration
    @EnableConfigurationProperties(ReconciliationProperties.class)
    static class RecordingUseCase implements ReconcilePaymentsUseCase {
        final CountDownLatch runs = new CountDownLatch(2);
        final List<ReconcileCommand> commands = new CopyOnWriteArrayList<>();

        @Override
        public ReconciliationReport reconcile(ReconcileCommand command) {
            commands.add(command);
            runs.countDown();
            return new ReconciliationReport(List.of());
        }
    }
}
