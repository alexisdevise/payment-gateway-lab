package com.alexis.payment.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Arrays;
import java.util.Map;

/**
 * "Migrate-only" mode ({@code payment.migrate-only=true}): applies the Flyway migrations, then exits with 0 (or 1 on
 * failure). Used by the Helm migrations Job, which holds the DDL credentials so the app pods never do.
 *
 * <p>Deliberately a separate, minimal Spring Boot context: only the DataSource and Flyway auto-configurations, no
 * component scanning. No web server, controller, payload cipher, consumer registry or PSP connector is created, so
 * this mode needs neither crypto keys nor API key hashes. Not annotated with {@code @Configuration}: the component
 * scan of {@code PaymentGatewayApplication} must not pick it up.
 */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public final class MigrateOnlyApplication {

    public static final String PROPERTY = "payment.migrate-only";
    static final String ENV_VARIABLE = "PAYMENT_MIGRATE_ONLY";

    private static final Logger log = LoggerFactory.getLogger(MigrateOnlyApplication.class);

    private MigrateOnlyApplication() {
    }

    /**
     * Decided before any Spring context exists: command-line argument {@code --payment.migrate-only=true}, system
     * property {@code payment.migrate-only} or environment variable {@code PAYMENT_MIGRATE_ONLY}.
     */
    public static boolean requested(String[] args, Map<String, String> env) {
        boolean fromArgs = Arrays.stream(args).anyMatch(a -> a.equalsIgnoreCase("--" + PROPERTY + "=true"));
        return fromArgs
                || Boolean.parseBoolean(System.getProperty(PROPERTY))
                || Boolean.parseBoolean(env.get(ENV_VARIABLE));
    }

    /** @return the process exit code: 0 when the schema is up to date, 1 otherwise. */
    public static int run(String... args) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(MigrateOnlyApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .run(args)) {
            // FlywayMigrationInitializer has already migrated while the context started.
            MigrationInfo current = context.getBean(Flyway.class).info().current();
            log.info("Migrate-only: schema up to date, version {}", current == null ? "none" : current.getVersion());
            return 0;
        } catch (RuntimeException e) {
            // SpringApplication has already logged the full stack trace ("Application run failed"). Nothing secret in
            // it: pgjdbc / Hikari / Flyway errors carry the JDBC URL, the user name and SQL, never the password (and
            // the URL holds no credential). This line only gives the Job log a one-line verdict.
            log.error("Migrate-only: migration failed ({}: {})", e.getClass().getSimpleName(), e.getMessage());
            return 1;
        }
    }
}
