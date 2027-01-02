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
import java.time.temporal.ChronoUnit;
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

    public static Instant currentTestSecond() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS);
    }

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

    @SuppressWarnings("resource")
    public static GenericContainer<?> createS3Container(String accessKey, String secretKey) {
        return new GenericContainer<>("pgsty/silo:RELEASE.2026-11-12T00-00-00Z")
                .withExposedPorts(9000)
                .withEnv("MINIO_ROOT_USER", accessKey)
                .withEnv("MINIO_ROOT_PASSWORD", secretKey)
                .withCommand("server", "/data")
                .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forHttp("/minio/health/live")
                        .forPort(9000)
                        .forStatusCode(200)
                        .withStartupTimeout(java.time.Duration.ofSeconds(90)));
    }

    @SuppressWarnings("resource")
    public static GenericContainer<?> createClamAvContainer() {
        return new GenericContainer<>("clamav/clamav:1.5.5-debian13-slim")
                .withExposedPorts(3310)
                // The pinned 1.5.5 image bundles signed bytecode/daily/main databases; keep tests hermetic
                // and avoid background freshclam reloads interfering with live INSTREAM scans.
                .withEnv("CLAMAV_NO_FRESHCLAM", "true")
                .withEnv("CLAMD_STARTUP_TIMEOUT", "180")
                .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forLogMessage(
                                ".*socket found, clamd started.*", 1)
                        .withStartupTimeout(java.time.Duration.ofMinutes(4)));
    }

    public static void ensurePrivateBucketsExist(
            String endpoint, String accessKey, String secretKey, String... buckets) {
        try (software.amazon.awssdk.services.s3.S3Client s3 = buildTestS3Client(endpoint, accessKey, secretKey)) {
            for (String bucket : buckets) {
                try {
                    s3.headBucket(software.amazon.awssdk.services.s3.model.HeadBucketRequest.builder()
                            .bucket(bucket)
                            .build());
                } catch (software.amazon.awssdk.services.s3.model.NoSuchBucketException ex) {
                    s3.createBucket(software.amazon.awssdk.services.s3.model.CreateBucketRequest.builder()
                            .bucket(bucket)
                            .build());
                }
            }
        }
    }

    public static void clearS3Bucket(String endpoint, String accessKey, String secretKey, String bucket) {
        try (software.amazon.awssdk.services.s3.S3Client s3 = buildTestS3Client(endpoint, accessKey, secretKey)) {
            var list = s3.listObjectsV2(software.amazon.awssdk.services.s3.model.ListObjectsV2Request.builder()
                    .bucket(bucket)
                    .build());
            for (var obj : list.contents()) {
                s3.deleteObject(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.builder()
                        .bucket(bucket)
                        .key(obj.key())
                        .build());
            }
        }
    }

    public static software.amazon.awssdk.services.s3.S3Client buildTestS3Client(
            String endpoint, String accessKey, String secretKey) {
        return software.amazon.awssdk.services.s3.S3Client.builder()
                .endpointOverride(java.net.URI.create(endpoint))
                .region(software.amazon.awssdk.regions.Region.of("ap-south-1"))
                .credentialsProvider(software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                        software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create(accessKey, secretKey)))
                .serviceConfiguration(software.amazon.awssdk.services.s3.S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .build())
                .httpClientBuilder(software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient.builder())
                .build();
    }

    public static void resetAllPhase1And2Tables(String jdbcUrl, String migrationPassword) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, MIGRATION_USER, migrationPassword);
                Statement st = conn.createStatement()) {
            st.execute("""
                    TRUNCATE TABLE
                        public.usage_counters,
                        public.export_jobs,
                        public.analytics_bucket_watermarks,
                        public.daily_metrics,
                        public.commerce_events,
                        public.refund_credit_note_links,
                        public.refund_items,
                        public.refunds,
                        public.payment_transactions,
                        public.webhook_events,
                        public.payment_attempts,
                        public.payment_connections,
                        public.shipping_tracking_events,
                        public.shipping_webhook_events,
                        public.shipping_provider_operations,
                        public.shipment_items,
                        public.shipments,
                        public.invoice_items,
                        public.invoices,
                        public.shipping_connections,
                        public.order_status_history,
                        public.stock_reservations,
                        public.stock_reservation_groups,
                        public.coupon_redemptions,
                        public.order_item_addons,
                        public.order_items,
                        public.orders,
                        public.sequence_counters,
                        public.idempotency_records,
                        public.checkout_quotes,
                        public.shipping_zones,
                        public.cart_items,
                        public.carts,
                        public.coupon_counters,
                        public.promotion_rules,
                        public.coupons,
                        public.tax_rules,
                        public.privacy_requests,
                        public.customer_addresses,
                        public.customers,
                        public.inventory_adjustments,
                        public.stock_movements,
                        public.inventory_items,
                        public.stock_locations,
                        public.product_addons,
                        public.addon_definitions,
                        public.page_sections,
                        public.pages,
                        public.themes,
                        public.collection_products,
                        public.collections,
                        public.product_categories,
                        public.categories,
                        public.product_attribute_values,
                        public.product_images,
                        public.variant_attribute_values,
                        public.product_variants,
                        public.attribute_values,
                        public.attributes,
                        public.products,
                        public.size_guides,
                        public.audit_logs,
                        public.platform_audit_logs,
                        public.outbox_replay_history,
                        public.notification_logs,
                        public.outbox_events,
                        public.platform_outbox_events,
                        public.staff_invitations,
                        public.memberships,
                        public.support_grants,
                        public.tenant_settings,
                        public.onboarding_states,
                        public.tenant_domains,
                        public.subscriptions,
                        public.merchant_signup_intents,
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
            return new MutableIsolationClock(currentTestSecond());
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
