package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.platformops.internal.notification.NotificationLogJdbcRepository;
import com.commerceos.platformops.internal.notification.NotificationLogJdbcRepository.RegisterResult;
import com.commerceos.platformops.internal.notification.NotificationStatus;
import com.commerceos.platformops.internal.notification.TransactionalNotificationComposer;
import com.commerceos.platformops.internal.notification.TransactionalNotificationComposer.ComposedNotification;
import com.commerceos.platformops.internal.notification.TransactionalNotificationComposer.CompositionOutcome;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.NotificationPublisher;
import com.commerceos.shared.notification.NotificationRequest;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class NotificationInfrastructureIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7d1N2k8v";
    private static final String MIGRATION_PW = "TestMigPw_7d1Q5m9r";
    private static final String RUNTIME_PW = "TestAppPw_7d1Z4x6y";
    private static final String MFA_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CTRL_TOKEN = IsolationTestSupport.randomSecretBase64();

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_KEY);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CTRL_TOKEN);
        registry.add("commerceos.notifications.sender.from-address", () -> "noreply@platform.commerceos.in");
        registry.add("commerceos.notifications.sender.from-name", () -> "CommerceOS Notifications");
        registry.add("commerceos.notifications.sender.verified", () -> "true");
    }

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TransactionalNotificationComposer composer;

    @Autowired
    private NotificationLogJdbcRepository notificationLogRepository;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private NotificationPublisher notificationPublisher;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void cleanDatabase() throws Exception {
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void composesMerchantIsolatedNotificationsAndDeduplicatesConfirmationEvents() {
        UUID tenantA = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "notif-a-key",
                        "storealpha",
                        "Store Alpha",
                        "Asia/Kolkata",
                        "support@alpha-shop.in",
                        "Alpha Pvt"))
                .tenantId();
        UUID tenantB = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "notif-b-key", "storebeta", "Store Beta", "Asia/Kolkata", "help@beta-shop.in", "Beta Pvt"))
                .tenantId();

        UUID orderA = seedOrderWithItem(
                tenantA,
                "ORD-2026-00101",
                "aarti@buyer.example",
                "Aarti",
                "<img src=x onerror=alert(1)> Ceramic Vase",
                249900L,
                false);
        UUID orderB = seedOrderWithItem(
                tenantB, "ORD-2026-00202", "vikram@buyer.example", "Vikram", "Cotton Tote", 79900L, false);

        UUID eventConfirmed = UUID.randomUUID();
        ComposedNotification composedA = composer.composeFromClaim(
                        orderClaim(tenantA, eventConfirmed, orderA, "orders.confirmed.v1"))
                .orElseThrow();
        assertThat(composedA.outcome()).isEqualTo(CompositionOutcome.READY);
        assertThat(composedA.fromAddress()).isEqualTo("noreply@platform.commerceos.in");
        assertThat(composedA.replyToAddress()).isEqualTo("support@alpha-shop.in");
        assertThat(composedA.rendered().htmlBody())
                .contains("https://storealpha.commerceos.test/track?order=ORD-2026-00101")
                .contains("INR 2,499.00")
                .contains("&lt;img src=x onerror=alert(1)&gt; Ceramic Vase")
                .doesNotContain("<img");
        assertThat(composedA.recipientIdentity().recipientRef())
                .startsWith("email-hmac:")
                .doesNotContain("aarti");

        EmailDispatchRequest dispatchRequestA = composer.toDispatchRequest(composedA, "idem-1", "corr-1");
        assertThat(dispatchRequestA.fromAddress()).isEqualTo("noreply@platform.commerceos.in");
        assertThat(dispatchRequestA.replyToAddress()).isEqualTo("support@alpha-shop.in");

        ComposedNotification composedB = composer.composeFromClaim(
                        orderClaim(tenantB, UUID.randomUUID(), orderB, "orders.confirmed.v1"))
                .orElseThrow();
        assertThat(composedB.replyToAddress()).isEqualTo("help@beta-shop.in");
        assertThat(composedB.fromAddress()).isEqualTo("noreply@platform.commerceos.in");
        assertThat(composedB.rendered().textBody()).contains("https://storebeta.commerceos.test/track");

        Instant now = Instant.now();
        RegisterResult reg1 = registerPending(tenantA, eventConfirmed, "orders.confirmed.v1", composedA, "corr-1", now);
        assertThat(reg1.created()).isTrue();
        assertThat(reg1.record().status()).isEqualTo(NotificationStatus.PENDING);

        UUID captureEventId = UUID.randomUUID();
        ComposedNotification composedCap = composer.composeFromClaim(
                        orderClaim(tenantA, captureEventId, orderA, "payments.captured.v1"))
                .orElseThrow();
        assertThat(composedCap.dedupKey()).isEqualTo(composedA.dedupKey());

        RegisterResult regDup =
                registerPending(tenantA, captureEventId, "payments.captured.v1", composedCap, "corr-2", now);
        assertThat(regDup.created()).isFalse();
        assertThat(regDup.record().id()).isEqualTo(reg1.record().id());
    }

    @Test
    void anonymizedOrderSkipsDeliveryAndAcceptedLogRemainsImmutable() throws Exception {
        UUID tenantA = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "notif-anon-key", "anonstore", "Anon Store", "Asia/Kolkata", "help@anon.in", "Anon Pvt"))
                .tenantId();
        UUID orderA = seedOrderWithItem(
                tenantA, "ORD-2026-00101", "aarti@buyer.example", "Aarti", "Ceramic Vase", 249900L, false);
        UUID anonOrder = seedOrderWithItem(
                tenantA, "ORD-2026-00102", "erased@buyer.example", "Erased", "Steel Flask", 99900L, true);

        ComposedNotification composedAnon = composer.composeFromClaim(
                        orderClaim(tenantA, UUID.randomUUID(), anonOrder, "orders.confirmed.v1"))
                .orElseThrow();
        assertThat(composedAnon.outcome()).isEqualTo(CompositionOutcome.SKIP);
        assertThat(composedAnon.skipReasonCode()).isEqualTo("CUSTOMER_ANONYMIZED");

        UUID eventId = UUID.randomUUID();
        ComposedNotification composed = composer.composeFromClaim(
                        orderClaim(tenantA, eventId, orderA, "orders.confirmed.v1"))
                .orElseThrow();
        Instant now = Instant.now();
        RegisterResult reg = registerPending(tenantA, eventId, "orders.confirmed.v1", composed, "corr-imm", now);

        tenantTxExecutor.executeInTenantTransaction(tenantA, () -> {
            var claimed = notificationLogRepository
                    .tryAcquireClaim(tenantA, reg.record().id(), "w-1", now, now.plusSeconds(30))
                    .orElseThrow();
            int updated = notificationLogRepository.markAccepted(
                    tenantA, claimed.id(), claimed.claimToken(), "test-smtp", "msg-123", now);
            assertThat(updated).isEqualTo(1);
            return null;
        });

        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(
                        tenantA,
                        () -> jdbcClient
                                .sql("UPDATE public.notification_logs SET status = 'PENDING' WHERE id = :id")
                                .param("id", reg.record().id())
                                .update()))
                .isInstanceOf(DataAccessException.class);

        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (var ps = appConn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantA.toString());
                ps.execute();
            }
            assertThatThrownBy(() -> {
                        try (var st = appConn.createStatement()) {
                            st.execute("DELETE FROM public.notification_logs");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    @Test
    void existingOutboxConsumersAndUnknownEventDeadLetterRemainCompatible() {
        UUID tenantId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "notif-compat-key", "compatstore", "Compat Store", "Asia/Kolkata", null, null))
                .tenantId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        UUID lowStockEventId = UUID.randomUUID();
        UUID unknownEventId = UUID.randomUUID();

        tx.executeWithoutResult(status -> {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            jdbcClient
                    .sql("""
                            INSERT INTO public.outbox_events (
                                id, tenant_id, event_id, aggregate_type, aggregate_id,
                                aggregate_version, type, schema_version, safe_payload,
                                created_at, available_at, state, attempts, max_attempts
                            ) VALUES (
                                :id1, :tid, :eid1, 'INVENTORY_ITEM', :agg1,
                                1, 'inventory.low_stock.v1', 1, '{"available":1,"threshold":5}'::jsonb,
                                now(), now(), 'PENDING', 0, 2
                            ), (
                                :id2, :tid, :eid2, 'Custom', :agg2,
                                1, 'unknown.unmapped.v1', 1, '{}'::jsonb,
                                now(), now(), 'PENDING', 0, 1
                            )
                            """)
                    .param("id1", UUID.randomUUID())
                    .param("id2", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("eid1", lowStockEventId)
                    .param("eid2", unknownEventId)
                    .param("agg1", UUID.randomUUID().toString())
                    .param("agg2", UUID.randomUUID().toString())
                    .update();

            notificationPublisher.publishTenantNotification(new NotificationRequest(
                    tenantId, UUID.randomUUID(), "Order", "ord-1", "test.passthrough", "shopper:1", Map.of()));
        });

        int processed = outboxCoordinator.processTenantOnce(tenantId, "compat-worker", 10, Duration.ofSeconds(30));
        assertThat(processed).isGreaterThanOrEqualTo(2);

        String lowStockState = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.outbox_events WHERE event_id = :eid")
                        .param("eid", lowStockEventId)
                        .query(String.class)
                        .single());
        String unknownState = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.outbox_events WHERE event_id = :eid")
                        .param("eid", unknownEventId)
                        .query(String.class)
                        .single());
        assertThat(lowStockState).isEqualTo("PUBLISHED");
        assertThat(unknownState).isEqualTo("DEAD_LETTER");
    }

    private RegisterResult registerPending(
            UUID tenantId,
            UUID eventId,
            String eventType,
            ComposedNotification composed,
            String correlationId,
            Instant now) {
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> notificationLogRepository.registerOrFindExisting(
                        tenantId,
                        eventId,
                        null,
                        eventType,
                        1,
                        composed.templateKey(),
                        composed.templateVersion(),
                        composed.dedupKey(),
                        composed.recipientIdentity().recipientRef(),
                        composed.recipientIdentity().maskedHint(),
                        5,
                        composed.fromAddress(),
                        composed.replyToDomain(),
                        correlationId,
                        now));
    }

    private static OutboxClaim orderClaim(UUID tenantId, UUID eventId, UUID orderId, String eventType) {
        return new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantId,
                eventId,
                "Order",
                orderId.toString(),
                2L,
                eventType,
                1,
                "{\"orderId\":\"" + orderId + "\"}",
                1,
                5,
                UUID.randomUUID(),
                Instant.now().plusSeconds(30));
    }

    private UUID seedOrderWithItem(
            UUID tenantId,
            String displayNumber,
            String email,
            String recipientName,
            String itemTitle,
            long amountPaise,
            boolean anonymized) {
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        String contactJson = anonymized
                ? "{\"recipientName\":\"Anonymized Customer\",\"phone\":\"0000000000\"}"
                : "{\"recipientName\":\"" + recipientName + "\",\"email\":\"" + email + "\",\"phone\":\"9999999999\"}";
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, cod_allowed,
                                published_at, version, created_at, updated_at
                            ) VALUES (
                                :pid, :tid, 'Prod', :slug, 'PUBLISHED', false,
                                now(), 1, now(), now()
                            )
                            """)
                    .param("pid", productId)
                    .param("tid", tenantId)
                    .param("slug", "slug-" + productId.toString().substring(0, 8))
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :vid, :tid, :pid, :sku, 'DEFAULT', :amt,
                                'INR', true, 200, 1, now(), now()
                            )
                            """)
                    .param("vid", variantId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", "SKU-" + variantId.toString().substring(0, 8).toUpperCase(Locale.ROOT))
                    .param("amt", amountPaise)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.orders (
                                id, tenant_id, display_number, customer_id, quote_id, cart_id, payment_method,
                                contact_snapshot, address_snapshot, policy_snapshot, currency,
                                subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                                cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                tax_paise, grand_total_paise, status, anonymized_at, version, created_at, updated_at
                            ) VALUES (
                                :oid, :tid, :num, NULL, NULL, NULL, 'PREPAID',
                                CAST(:contact AS jsonb), '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                                :amt, 0, 0, 0, 0,
                                :amt, 0, 0, 0, 0, 0, :amt,
                                'CONFIRMED', :anonAt, 2, now(), now()
                            )
                            """)
                    .param("oid", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNumber)
                    .param("contact", contactJson)
                    .param("amt", amountPaise)
                    .param("anonAt", anonymized ? OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC) : null)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.order_items (
                                id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                                product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                                options_snapshot, tax_class, gst_rate_bps, cod_allowed_snapshot, ordered_qty,
                                unit_price_paise, addon_unit_total_paise, configured_unit_price_paise,
                                addon_total_paise, line_subtotal_paise, discount_paise, taxable_paise,
                                cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise,
                                line_total_paise, has_addons, created_at
                            ) VALUES (
                                :iid, :tid, :oid, :pid, :vid, 'line-1',
                                'prod', 'SKU-1', :title, 'DEFAULT',
                                '{}'::jsonb, 'STANDARD', 0, false, 1,
                                :amt, 0, :amt, 0, :amt,
                                0, :amt, 0, 0, 0, 0, 0,
                                :amt, false, now()
                            )
                            """)
                    .param("iid", itemId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("pid", productId)
                    .param("vid", variantId)
                    .param("title", itemTitle)
                    .param("amt", amountPaise)
                    .update();
            return null;
        });
        return orderId;
    }
}
