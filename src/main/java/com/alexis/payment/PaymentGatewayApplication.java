package com.alexis.payment;

import com.alexis.payment.config.MigrateOnlyApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class PaymentGatewayApplication {

    public static void main(String[] args) {
        // Helm migrations Job: Flyway only, then exit (no web server, no keys, no consumers needed).
        if (MigrateOnlyApplication.requested(args, System.getenv())) {
            System.exit(MigrateOnlyApplication.run(args));
        }
        SpringApplication.run(PaymentGatewayApplication.class, args);
    }
}
