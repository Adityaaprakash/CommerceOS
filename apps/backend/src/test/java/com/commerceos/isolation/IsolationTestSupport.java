package com.commerceos.isolation;

import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.tenancy.internal.notification.StaffInvitationEmailPort;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Shared Testcontainers, deterministic clock, and capturing email bus infrastructure for
 * {@link TenantIsolationSuite} without relying on inheritance hierarchies or mock security bypasses.
 */
public final class IsolationTestSupport {

    public static final String MIGRATION_USER = "migration_owner";
    public static final String RUNTIME_USER = "app_runtime";
    public static final String LOOKUP_USER = "rls_lookup_owner";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private IsolationTestSupport() {}

    public static String randomSecretBase64() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    public static PostgreSQLContainer createPostgresContainer(
            String bootstrapPassword, String migrationPassword, String runtimePassword) {
        return new PostgreSQLContainer("postgres:16.15-alpine")
                .withDatabaseName("commerceos")
                .withUsername("commerceos_admin")
                .withPassword(bootstrapPassword)
                .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
                .withEnv("COMMERCEOS_MIGRATION_USER", MIGRATION_USER)
                .withEnv("COMMERCEOS_MIGRATION_PASSWORD", migrationPassword)
                .withEnv("COMMERCEOS_RUNTIME_USER", RUNTIME_USER)
                .withEnv("COMMERCEOS_RUNTIME_PASSWORD", runtimePassword)
                .withEnv("COMMERCEOS_LOOKUP_USER", LOOKUP_USER)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(resolveBootstrapScript(), 0755),
                        "/docker-entrypoint-initdb.d/01-init-roles.sh");
    }

    public static Path resolveBootstrapScript() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++) {
            Path candidate = dir.resolve("infrastructure/docker/postgres/01-init-roles.sh");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not locate infrastructure/docker/postgres/01-init-roles.sh");
    }

    @SuppressWarnings("resource")
    public static GenericContainer<?> createRedisContainer() {
        return new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);
    }

    public static void resetAllPhase1And2Tables(String jdbcUrl, String migrationPassword) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, MIGRATION_USER, migrationPassword);
                Statement st = conn.createStatement()) {
            st.execute("""
                    TRUNCATE TABLE
                        public.products,
                        public.size_guides,
                        public.audit_logs,
                        public.platform_audit_logs,
                        public.outbox_events,
                        public.platform_outbox_events,
                        public.staff_invitations,
                        public.memberships,
                        public.support_grants,
                        public.tenant_settings,
                        public.onboarding_states,
                        public.tenant_domains,
                        public.platform_idempotency_records,
                        public.shopper_sessions,
                        public.shopper_verification_tokens,
                        public.shopper_identities,
                        public.merchant_sessions,
                        public.merchant_mfa_factors,
                        public.merchant_verification_tokens,
                        public.platform_sessions,
                        public.platform_mfa_factors
                    CASCADE
                    """);
            st.execute("DELETE FROM public.reserved_subdomains WHERE original_tenant_id IS NOT NULL");
            st.execute("DELETE FROM public.tenants");
            st.execute("DELETE FROM public.merchant_users");
            st.execute("DELETE FROM public.platform_users");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class HarnessBeansConfig {

        @Bean
        @Primary
        public MutableIsolationClock mutableIsolationClock() {
            return new MutableIsolationClock(Instant.parse("2026-11-30T10:00:00Z"));
        }

        @Bean
        @Primary
        public CapturingAuthEmailBus capturingAuthEmailBus() {
            return new CapturingAuthEmailBus();
        }

        @Bean
        @Primary
        public CapturingInvitationEmailBus capturingInvitationEmailBus() {
            return new CapturingInvitationEmailBus();
        }
    }

    public static final class MutableIsolationClock extends Clock {
        private final AtomicReference<Instant> current;

        public MutableIsolationClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        public void setInstant(Instant instant) {
            this.current.set(instant);
        }

        public void advance(Duration delta) {
            this.current.updateAndGet(now -> now.plus(delta));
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
            return current.get();
        }
    }

    public static final class CapturingAuthEmailBus implements AuthEmailDeliveryPort {
        private final CopyOnWriteArrayList<AuthEmailMessage> messages = new CopyOnWriteArrayList<>();

        @Override
        public boolean dispatchAuthEmail(AuthEmailMessage message) {
            messages.add(message);
            return true;
        }

        public List<AuthEmailMessage> all() {
            return List.copyOf(messages);
        }

        public AuthEmailMessage lastFor(String email) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                AuthEmailMessage msg = messages.get(i);
                if (msg.recipientEmail().equalsIgnoreCase(email)) {
                    return msg;
                }
            }
            throw new IllegalStateException("No captured auth email for " + email);
        }

        public AuthEmailMessage lastFor(String email, UUID tenantId) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                AuthEmailMessage msg = messages.get(i);
                if (msg.recipientEmail().equalsIgnoreCase(email)
                        && (tenantId == null ? msg.tenantId() == null : tenantId.equals(msg.tenantId()))) {
                    return msg;
                }
            }
            throw new IllegalStateException("No captured auth email for " + email + " tenant=" + tenantId);
        }

        public void clear() {
            messages.clear();
        }
    }

    public static final class CapturingInvitationEmailBus implements StaffInvitationEmailPort {
        private final CopyOnWriteArrayList<StaffInvitationEmail> emails = new CopyOnWriteArrayList<>();

        @Override
        public boolean dispatchInvitation(StaffInvitationEmail email) {
            emails.add(email);
            return true;
        }

        public List<StaffInvitationEmail> all() {
            return List.copyOf(emails);
        }

        public StaffInvitationEmail lastFor(String recipientEmail) {
            for (int i = emails.size() - 1; i >= 0; i--) {
                StaffInvitationEmail email = emails.get(i);
                if (email.recipientEmail().equalsIgnoreCase(recipientEmail)) {
                    return email;
                }
            }
            throw new IllegalStateException("No captured invitation email for " + recipientEmail);
        }

        public void clear() {
            emails.clear();
        }
    }
}
