package com.alexis.payment.config;

import com.alexis.payment.PaymentGatewayApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Migrate-only mode (Helm migrations Job) against a real PostgreSQL, and the fail-fast of the normal mode.
 * No crypto key and no consumer are configured here on purpose.
 */
@Testcontainers
class MigrateOnlyApplicationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String AES_KEY = "OR+gyWqOKMP+WybfmCTzFW1LYLAZ6u2d5zCW46iv4fI=";

    private static String[] datasource(String password) {
        return new String[]{
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + password,
                "--spring.datasource.hikari.connection-timeout=3000"};
    }

    @Test
    void migrate_only_creates_the_schema_and_exits_zero_without_keys_nor_consumers() throws SQLException {
        int exitCode = MigrateOnlyApplication.run(datasource(POSTGRES.getPassword()));

        assertThat(exitCode).isZero();
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var rs = connection.createStatement().executeQuery(
                     "select count(*) from information_schema.tables where table_name in "
                             + "('payment_transaction', 'payment_operation', 'psp_contract', 'flyway_schema_history')")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(4);
        }
        // Rerun: nothing left to migrate, still a success (idempotent Job on every helm upgrade).
        assertThat(MigrateOnlyApplication.run(datasource(POSTGRES.getPassword()))).isZero();
    }

    @Test
    void after_migrate_callback_revokes_the_flyway_history_from_payment_app() throws SQLException {
        assertThat(MigrateOnlyApplication.run(datasource(POSTGRES.getPassword()))).isZero(); // history table exists
        try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var st = admin.createStatement()) {
            st.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'payment_app') THEN "
                    + "CREATE ROLE payment_app NOLOGIN; END IF; END $$");
            // What the default privileges of 001-app-roles.sql do when the migrator creates the table.
            st.execute("GRANT ALL ON flyway_schema_history TO payment_app");
        }

        // Nothing pending: afterMigrate still runs and removes every privilege of payment_app on the history.
        assertThat(MigrateOnlyApplication.run(datasource(POSTGRES.getPassword()))).isZero();
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var rs = connection.createStatement().executeQuery(
                     "select count(*) from information_schema.role_table_grants "
                             + "where grantee = 'payment_app' and table_name = 'flyway_schema_history'")) {
            rs.next();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void migrate_only_exits_non_zero_when_the_database_refuses_the_connection() {
        assertThat(MigrateOnlyApplication.run(datasource("wrong-password"))).isEqualTo(1);
    }

    @Test
    void migrate_only_is_requested_by_argument_or_environment_variable() {
        assertThat(MigrateOnlyApplication.requested(new String[]{"--payment.migrate-only=true"}, Map.of())).isTrue();
        assertThat(MigrateOnlyApplication.requested(new String[0], Map.of("PAYMENT_MIGRATE_ONLY", "true"))).isTrue();
        assertThat(MigrateOnlyApplication.requested(new String[0], Map.of("PAYMENT_MIGRATE_ONLY", "false"))).isFalse();
        assertThat(MigrateOnlyApplication.requested(new String[]{"--server.port=8080"}, Map.of())).isFalse();
    }

    @Test
    void normal_mode_fails_fast_without_crypto_keys() {
        assertThatThrownBy(() -> startNormalMode().run(datasource(POSTGRES.getPassword())).close())
                .hasRootCauseMessage("payment.crypto.keys must define at least one key");
    }

    @Test
    void normal_mode_fails_fast_without_consumers() {
        String[] args = append(datasource(POSTGRES.getPassword()), "--payment.crypto.keys.k1=" + AES_KEY);
        assertThatThrownBy(() -> startNormalMode().run(args).close())
                .hasRootCauseMessage("payment.consumers must define at least one consumer");
    }

    private static SpringApplicationBuilder startNormalMode() {
        // No profile: neither "local" (keys / consumers declared there) nor "azure".
        return new SpringApplicationBuilder(PaymentGatewayApplication.class).web(WebApplicationType.NONE);
    }

    private static String[] append(String[] args, String extra) {
        String[] all = java.util.Arrays.copyOf(args, args.length + 1);
        all[args.length] = extra;
        return all;
    }
}
