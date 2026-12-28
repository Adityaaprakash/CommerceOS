package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class MigrationRunnerMainUnitTests {

    @Test
    void parseConfigAcceptsValidMigrationOwnerConfigAndDefaults() {
        MigrationRunnerMain.MigrationConfig cfg = MigrationRunnerMain.parseConfig(Map.of(
                "COMMERCEOS_DB_URL",
                "jdbc:postgresql://pg:5432/commerceos",
                "COMMERCEOS_FLYWAY_PASSWORD",
                "p".repeat(16)));
        assertThat(cfg.user()).isEqualTo("migration_owner");
        assertThat(cfg.timeoutSeconds()).isEqualTo(300);
        assertThat(cfg.lockRetryCount()).isEqualTo(60);
        assertThat(cfg.toString()).doesNotContain("p".repeat(16));
    }

    @Test
    void parseConfigRejectsMissingUrlPasswordRuntimeRoleAndBadBounds() {
        assertThat(MigrationRunnerMain.execute(Map.of())).isEqualTo(MigrationRunnerMain.EXIT_INVALID_CONFIG);

        assertThatThrownBy(() -> MigrationRunnerMain.parseConfig(Map.of(
                        "COMMERCEOS_DB_URL",
                        "jdbc:mysql://pg:3306/commerceos",
                        "COMMERCEOS_FLYWAY_PASSWORD",
                        "p".repeat(16))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jdbc:postgresql://");

        assertThatThrownBy(() -> MigrationRunnerMain.parseConfig(Map.of(
                        "COMMERCEOS_DB_URL", "jdbc:postgresql://pg:5432/commerceos",
                        "COMMERCEOS_FLYWAY_USER", "app_runtime",
                        "COMMERCEOS_FLYWAY_PASSWORD", "p".repeat(16))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app_runtime");

        assertThatThrownBy(() -> MigrationRunnerMain.parseConfig(Map.of(
                        "COMMERCEOS_DB_URL", "jdbc:postgresql://pg:5432/commerceos",
                        "COMMERCEOS_FLYWAY_PASSWORD", "p".repeat(16),
                        "COMMERCEOS_MIGRATION_TIMEOUT_SECONDS", "9999")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("COMMERCEOS_MIGRATION_TIMEOUT_SECONDS");
    }

    @Test
    void sanitizeMessageRedactsPasswordAndTruncates() {
        String secret = "s".repeat(14);
        assertThat(MigrationRunnerMain.sanitizeMessage("auth failed for " + secret + "\nline2", secret))
                .isEqualTo("auth failed for [REDACTED] line2");
        assertThat(MigrationRunnerMain.sanitizeMessage("x".repeat(400), secret)).hasSize(300);
    }
}
