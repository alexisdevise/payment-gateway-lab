package com.alexis.payment.config;

import com.alexis.payment.adapter.in.scheduling.ReconciliationProperties;
import com.alexis.payment.adapter.in.scheduling.ReconciliationScheduler;
import com.alexis.payment.domain.port.in.ReconcilePaymentsUseCase;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

/**
 * Scheduling exists only when {@code payment.reconciliation.enabled=true} (application.yml default). A missing
 * property means disabled. Migrate-only mode never loads this class (no component scan there).
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "payment.reconciliation", name = "enabled", havingValue = "true")
class ReconciliationSchedulingConfiguration {

    @Bean
    ReconciliationScheduler reconciliationScheduler(ReconcilePaymentsUseCase reconciliation,
                                                    ReconciliationProperties properties, MeterRegistry meterRegistry,
                                                    Clock clock) {
        return new ReconciliationScheduler(reconciliation, properties, meterRegistry, clock);
    }
}
