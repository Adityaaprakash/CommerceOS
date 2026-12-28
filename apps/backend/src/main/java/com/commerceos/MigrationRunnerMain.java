package com.commerceos;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deterministic one-shot production schema migration entrypoint backed by the authoritative
 * classpath Flyway resources ({@code classpath:db/migration}) without starting Spring web servers,
 * Redis/S3 clients, or background worker schedulers.
 *
 * <p>Exit codes: {@code 0} success, {@code 1} migration/database failure, {@code 2} invalid
 * configuration or forbidden role identity, {@code 124} bounded timeout exceeded.
 */
public final class MigrationRunnerMain {

    static final String DEFAULT_MIGRATION_USER = "migration_owner";
    static final String FORBIDDEN_RUNTIME_USER = "app_runtime";
    static final int DEFAULT_TIMEOUT_SECONDS = 300;
    static final int MAX_TIMEOUT_SECONDS = 1800;
    static final int DEFAULT_LOCK_RETRY_COUNT = 60;
    static final int MAX_LOCK_RETRY_COUNT = 600;

    static final int EXIT_OK = 0;
    static final int EXIT_FAILURE = 1;
    static final int EXIT_INVALID_CONFIG = 2;
    static final int EXIT_TIMEOUT = 124;

    private static final Logger LOG = LoggerFactory.getLogger(MigrationRunnerMain.class);
    private static final String ROLE_CHECK_SQL =
            "SELECT current_user, r.rolsuper, r.rolbypassrls FROM pg_roles r WHERE r.rolname = current_user";

    private MigrationRunnerMain() {}

    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
        int exitCode = execute(System.getenv());
        System.exit(exitCode);
    }

    static int execute(Map<String, String> env) {
        long startNanos = System.nanoTime();
        MigrationConfig config;
        try {
            config = parseConfig(env);
        } catch (IllegalArgumentException ex) {
            LOG.error("MIGRATION_CONFIG_INVALID message={}", ex.getMessage());
            return EXIT_INVALID_CONFIG;
        }

        Thread watchdog = startWatchdog(config.timeoutSeconds());
        try {
            int roleExit = verifyMigrationRole(config);
            if (roleExit != EXIT_OK) {
                return roleExit;
            }
            return runFlyway(config, startNanos);
        } catch (Exception ex) {
            long elapsedMs = elapsedMillis(startNanos);
            LOG.error(
                    "MIGRATION_FAILED error_class={} elapsed_ms={} message={}",
                    ex.getClass().getSimpleName(),
                    elapsedMs,
                    sanitizeMessage(ex.getMessage(), config.password()));
            return EXIT_FAILURE;
        } finally {
            watchdog.interrupt();
        }
    }

    static MigrationConfig parseConfig(Map<String, String> env) {
        String dbUrl = requireText(env.get("COMMERCEOS_DB_URL"), "COMMERCEOS_DB_URL");
        if (!dbUrl.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException("COMMERCEOS_DB_URL must use jdbc:postgresql://");
        }
        String rawUser = env.get("COMMERCEOS_FLYWAY_USER");
        String user = (rawUser == null || rawUser.isBlank()) ? DEFAULT_MIGRATION_USER : rawUser.trim();
        if (FORBIDDEN_RUNTIME_USER.equalsIgnoreCase(user)) {
            throw new IllegalArgumentException("COMMERCEOS_FLYWAY_USER must not be app_runtime");
        }
        String password = requireText(env.get("COMMERCEOS_FLYWAY_PASSWORD"), "COMMERCEOS_FLYWAY_PASSWORD");
        int timeoutSeconds = parseBoundedInt(
                env.get("COMMERCEOS_MIGRATION_TIMEOUT_SECONDS"),
                DEFAULT_TIMEOUT_SECONDS,
                1,
                MAX_TIMEOUT_SECONDS,
                "COMMERCEOS_MIGRATION_TIMEOUT_SECONDS");
        int lockRetryCount = parseBoundedInt(
                env.get("COMMERCEOS_MIGRATION_LOCK_RETRY_COUNT"),
                DEFAULT_LOCK_RETRY_COUNT,
                0,
                MAX_LOCK_RETRY_COUNT,
                "COMMERCEOS_MIGRATION_LOCK_RETRY_COUNT");
        return new MigrationConfig(dbUrl, user, password, timeoutSeconds, lockRetryCount);
    }

    private static int verifyMigrationRole(MigrationConfig config) throws Exception {
        DriverManager.setLoginTimeout(10);
        try (Connection conn = DriverManager.getConnection(config.dbUrl(), config.user(), config.password());
                PreparedStatement ps = conn.prepareStatement(ROLE_CHECK_SQL);
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                LOG.error("MIGRATION_ROLE_REJECTED message=Unable to inspect current PostgreSQL role");
                return EXIT_INVALID_CONFIG;
            }
            String currentUser = rs.getString(1);
            boolean rolSuper = rs.getBoolean(2);
            boolean rolBypassRls = rs.getBoolean(3);
            if (FORBIDDEN_RUNTIME_USER.equalsIgnoreCase(currentUser) || rolSuper || rolBypassRls) {
                LOG.error(
                        "MIGRATION_ROLE_REJECTED user={} rolsuper={} rolbypassrls={}",
                        currentUser,
                        rolSuper,
                        rolBypassRls);
                return EXIT_INVALID_CONFIG;
            }
        }
        return EXIT_OK;
    }

    private static int runFlyway(MigrationConfig config, long startNanos) {
        long flywayStart = System.nanoTime();
        LOG.info("MIGRATION_START user={} timeout_s={}", config.user(), config.timeoutSeconds());
        Flyway flyway = Flyway.configure()
                .dataSource(config.dbUrl(), config.user(), config.password())
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .validateOnMigrate(true)
                .lockRetryCount(config.lockRetryCount())
                .load();
        MigrateResult result = flyway.migrate();
        long flywayElapsedMs = elapsedMillis(flywayStart);
        long totalElapsedMs = elapsedMillis(startNanos);
        String targetVersion = result.targetSchemaVersion != null
                ? result.targetSchemaVersion
                : (result.initialSchemaVersion != null ? result.initialSchemaVersion : "none");
        if (!result.success) {
            LOG.error(
                    "MIGRATION_FAILED version={} applied={} flyway_elapsed_ms={} elapsed_ms={}",
                    targetVersion,
                    result.migrationsExecuted,
                    flywayElapsedMs,
                    totalElapsedMs);
            return EXIT_FAILURE;
        }
        LOG.info(
                "MIGRATION_OK version={} applied={} flyway_elapsed_ms={} elapsed_ms={}",
                targetVersion,
                result.migrationsExecuted,
                flywayElapsedMs,
                totalElapsedMs);
        return EXIT_OK;
    }

    private static Thread startWatchdog(int timeoutSeconds) {
        Thread watchdog = new Thread(
                () -> {
                    try {
                        TimeUnit.SECONDS.sleep(timeoutSeconds);
                        LOG.error("MIGRATION_TIMEOUT timeout_s={}", timeoutSeconds);
                        Runtime.getRuntime().halt(EXIT_TIMEOUT);
                    } catch (InterruptedException ignored) {
                        // Migration finished before timeout elapsed.
                    }
                },
                "migration-timeout-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        return watchdog;
    }

    static String sanitizeMessage(String raw, String secret) {
        if (raw == null || raw.isBlank()) {
            return "none";
        }
        String sanitized = raw.replace('\n', ' ').replace('\r', ' ');
        if (secret != null && !secret.isEmpty()) {
            sanitized = sanitized.replace(secret, "[REDACTED]");
        }
        return sanitized.length() > 300 ? sanitized.substring(0, 300) : sanitized;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must be set");
        }
        return value.trim();
    }

    private static int parseBoundedInt(String raw, int defaultVal, int min, int max, String name) {
        if (raw == null || raw.isBlank()) {
            return defaultVal;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return parsed;
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    record MigrationConfig(String dbUrl, String user, String password, int timeoutSeconds, int lockRetryCount) {
        @Override
        public String toString() {
            return "MigrationConfig[user="
                    + user
                    + ", timeoutSeconds="
                    + timeoutSeconds
                    + ", lockRetryCount="
                    + lockRetryCount
                    + ", password=REDACTED]";
        }
    }
}
