package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.platformops.internal.analytics.CommerceAnalyticsBackfillService;
import com.commerceos.platformops.internal.analytics.CommerceAnalyticsIngestionService;
import com.commerceos.platformops.internal.analytics.CommerceEventJdbcRepository;
import com.commerceos.platformops.internal.analytics.CommerceEventRecord;
import com.commerceos.platformops.internal.analytics.CommerceEventType;
import com.commerceos.platformops.internal.notification.NotificationLogJdbcRepository;
import com.commerceos.platformops.internal.notification.NotificationLogRecord;
import com.commerceos.platformops.internal.notification.NotificationStatus;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class CommerceAnalyticsEventIngestionIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7e1B8m4v";
    private static final String MIGRATION_PW = "TestMigPw_7e1R3q7t";
    private static final String RUNTIME_PW = "TestAppPw_7e1J6z2y";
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
        registry.add("commerceos.notifications.sender.from-name", () -> "CommerceOS Mailer");
        registry.add("commerceos.notifications.sender.verified", () -> "true");
    }

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private CommerceEventJdbcRepository commerceEventRepository;

    @Autowired
    private CommerceAnalyticsIngestionService ingestionService;

    @Autowired
    private CommerceAnalyticsBackfillService backfillService;

    @Autowired
    private NotificationLogJdbcRepository notificationLogRepository;

    @Autowired
    private MutableAnalyticsClock testClock;

    @Autowired
    private CapturingEmailProvider emailProvider;

    @BeforeEach
    void resetAll() throws Exception {
        testClock.setInstant(Instant.parse("2026-12-16T18:30:00Z"));
        emailProvider.clear();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void ingestsEligibleFactsExcludesPendingAndTestAndPreservesNotificationCompatibility() throws Exception {
        UUID tenantA = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "7e1-a", "store7e1a", "Store 7E1 A", "Asia/Kolkata", "support@storea.example", "Store A"))
                .tenantId();
        UUID tenantB = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "7e1-b", "store7e1b", "Store 7E1 B", "Asia/Kolkata", "support@storeb.example", "Store B"))
                .tenantId();

        // 1. PENDING_PAYMENT order creates zero sales facts; later confirmation + capture create 1 sale + 1 capture
        // while Notification consumer still delivers exactly 1 customer email without duplicate or conflict.
        UUID pendingOrder = seedOrderWithCatalog(
                tenantA,
                "ORD-2026-10001",
                "PENDING_PAYMENT",
                "PREPAID",
                false,
                null,
                100_000L,
                18_000L,
                "alice.secret@example.org",
                "Alice Secret");
        UUID pendingOutbox = insertOutboxEvent(
                tenantA, "Order", pendingOrder, "orders.created.v1", "{\"orderId\":\"" + pendingOrder + "\"}", null);

        outboxCoordinator.processTenantOnce(tenantA, "worker-1", 20, Duration.ofSeconds(30));
        assertThat(findEventsForOrder(tenantA, pendingOrder)).isEmpty();
        assertThat(fetchOutboxState(tenantA, pendingOutbox)).isEqualTo("PUBLISHED");

        // Promote order to CONFIRMED + PaymentTransaction + outbox events (orders.confirmed.v1 + payments.captured.v1).
        confirmOrderAndSeedCapture(tenantA, pendingOrder, 118_000L);
        UUID outboxConfirmed = insertOutboxEvent(
                tenantA, "Order", pendingOrder, "orders.confirmed.v1", "{\"orderId\":\"" + pendingOrder + "\"}", null);
        UUID txId = findFundingTxId(tenantA, pendingOrder);
        UUID outboxCaptured = insertOutboxEvent(
                tenantA,
                "PaymentTransaction",
                txId,
                "payments.captured.v1",
                "{\"orderId\":\"" + pendingOrder + "\",\"paymentTransactionId\":\"" + txId + "\"}",
                null);

        // 2. Test order + payment + refund + replacement remain 100% excluded from production metrics.
        UUID testOrder = seedOrderWithCatalog(
                tenantA,
                "ORD-2026-10002",
                "CONFIRMED",
                "PREPAID",
                true,
                null,
                50_000L,
                9_000L,
                "tester@example.org",
                "Tester");
        confirmOrderAndSeedCapture(tenantA, testOrder, 59_000L);
        UUID testTx = findFundingTxId(tenantA, testOrder);
        UUID testRefund = seedRefund(tenantA, testOrder, testTx, 59_000L, 29_500L, 0L, "SUCCEEDED");
        insertOutboxEvent(
                tenantA, "Order", testOrder, "orders.confirmed.v1", "{\"orderId\":\"" + testOrder + "\"}", null);
        insertOutboxEvent(
                tenantA,
                "PaymentTransaction",
                testTx,
                "payments.captured.v1",
                "{\"orderId\":\"" + testOrder + "\",\"paymentTransactionId\":\"" + testTx + "\"}",
                null);
        insertOutboxEvent(
                tenantA,
                "Refund",
                testRefund,
                "payments.refund_succeeded.v1",
                "{\"refundId\":\"" + testRefund + "\",\"orderId\":\"" + testOrder + "\"}",
                null);

        // 3. Two distinct legitimate partial refunds on pendingOrder -> both preserved separately.
        UUID ref1 = seedRefund(tenantA, pendingOrder, txId, 23_600L, 23_600L, 0L, "SUCCEEDED");
        UUID ref2 = seedRefund(tenantA, pendingOrder, txId, 35_400L, 35_400L, 0L, "SUCCEEDED");
        UUID pendingRef = seedRefund(tenantA, pendingOrder, txId, 10_000L, 10_000L, 0L, "SUBMITTED");
        insertOutboxEvent(
                tenantA,
                "Refund",
                ref1,
                "payments.refund_succeeded.v1",
                "{\"refundId\":\"" + ref1 + "\",\"orderId\":\"" + pendingOrder + "\"}",
                null);
        insertOutboxEvent(
                tenantA,
                "Refund",
                ref2,
                "payments.refund_succeeded.v1",
                "{\"refundId\":\"" + ref2 + "\",\"orderId\":\"" + pendingOrder + "\"}",
                null);
        insertOutboxEvent(
                tenantA,
                "Refund",
                pendingRef,
                "payments.refund_initiated.v1",
                "{\"refundId\":\"" + pendingRef + "\",\"orderId\":\"" + pendingOrder + "\"}",
                null);

        // 4. Credit note + dispatch do not subtract refunds again or add sales revenue.
        insertOutboxEvent(
                tenantA,
                "CREDIT_NOTE",
                UUID.randomUUID(),
                "orders.credit_note_issued.v1",
                "{\"orderId\":\"" + pendingOrder + "\"}",
                null);
        insertOutboxEvent(
                tenantA,
                "SHIPMENT",
                UUID.randomUUID(),
                "fulfilment.shipment.dispatched.v1",
                "{\"orderId\":\"" + pendingOrder + "\"}",
                null);

        outboxCoordinator.processTenantOnce(tenantA, "worker-2", 50, Duration.ofSeconds(30));

        assertNotificationAndNormalizedFacts(tenantA, pendingOrder, outboxConfirmed, outboxCaptured);
        assertTestOrderExcluded(tenantA, testOrder);
        assertThat(TenantContextHolder.currentTenantId()).isEmpty();
        assertThat(listEventsForTenant(tenantB)).isEmpty();
    }

    private void assertNotificationAndNormalizedFacts(
            UUID tenantA, UUID pendingOrder, UUID outboxConfirmed, UUID outboxCaptured) {
        List<EmailDispatchRequest> aliceEmails = emailProvider.capturedFor("alice.secret@example.org");
        assertThat(aliceEmails.stream().filter(r -> "order.confirmed".equals(r.templateKey())))
                .hasSize(1);
        assertThat(aliceEmails.stream().filter(r -> "refund.completed".equals(r.templateKey())))
                .hasSize(2);
        List<NotificationLogRecord> notifs = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA, () -> notificationLogRepository.findBySourceOutboxId(tenantA, outboxConfirmed));
        List<NotificationLogRecord> notifsAlt = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA, () -> notificationLogRepository.findBySourceOutboxId(tenantA, outboxCaptured));
        assertThat(notifs.size() + notifsAlt.size()).isEqualTo(1);
        NotificationLogRecord delivered = notifs.isEmpty() ? notifsAlt.getFirst() : notifs.getFirst();
        assertThat(delivered.status()).isEqualTo(NotificationStatus.ACCEPTED);

        List<CommerceEventRecord> ordEvents = findEventsForOrder(tenantA, pendingOrder);
        assertThat(ordEvents.stream().filter(e -> e.eventType() == CommerceEventType.ORDER_CONFIRMED))
                .hasSize(1)
                .first()
                .satisfies(e -> {
                    assertThat(e.merchandiseTaxablePaise()).isEqualTo(100_000L);
                    assertThat(e.grandTotalPaise()).isEqualTo(118_000L);
                    assertThat(e.eligibleForMetrics()).isTrue();
                    assertThat(e.testOrder()).isFalse();
                });
        assertThat(ordEvents.stream().filter(e -> e.eventType() == CommerceEventType.PAYMENT_CAPTURED))
                .hasSize(1);
        assertThat(ordEvents.stream().filter(e -> e.eventType() == CommerceEventType.REFUND_SUCCEEDED))
                .hasSize(2);
        assertThat(ordEvents.stream().filter(e -> e.eventType() == CommerceEventType.NON_FINANCIAL_LIFECYCLE))
                .allSatisfy(e -> {
                    assertThat(e.eligibleForMetrics()).isFalse();
                    assertThat(e.refundAmountPaise()).isZero();
                    assertThat(e.grandTotalPaise()).isZero();
                });

        tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantA, () -> {
            List<String> payloads = jdbcClient
                    .sql("SELECT coalesce(facts_payload::text, '') || ' ' || reference_id FROM public.commerce_events")
                    .query(String.class)
                    .list();
            for (String p : payloads) {
                assertThat(p).doesNotContainIgnoringCase("alice").doesNotContain("@example");
            }
            return null;
        });
    }

    private void assertTestOrderExcluded(UUID tenantA, UUID testOrder) {
        List<CommerceEventRecord> testEvents = findEventsForOrder(tenantA, testOrder);
        assertThat(testEvents).hasSize(3).allSatisfy(e -> {
            assertThat(e.testOrder()).isTrue();
            assertThat(e.eligibleForMetrics()).isFalse();
            assertThat(e.exclusionReason()).isEqualTo("TEST_ORDER");
            assertThat(e.grandTotalPaise()).isZero();
            assertThat(e.capturedAmountPaise()).isZero();
            assertThat(e.refundAmountPaise()).isZero();
        });
    }

    @Test
    void enforcesConcurrentIngestionDeduplicationRollbackAtomicityBackfillAndRls() throws Exception {
        UUID tenantA = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "7e1-c1", "conc7e1a", "Conc A", "Asia/Kolkata", "a@conc.example", "Conc A"))
                .tenantId();
        UUID tenantB = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "7e1-c2", "conc7e1b", "Conc B", "Asia/Kolkata", "b@conc.example", "Conc B"))
                .tenantId();

        UUID orderA = seedOrderWithCatalog(
                tenantA,
                "ORD-2026-20001",
                "CONFIRMED",
                "PREPAID",
                false,
                null,
                75_000L,
                13_500L,
                "buyer@conc.example",
                "Buyer");
        // Anonymize order contact snapshot & simulate PII-redacted outbox event (customer-anonymized + redacted).
        anonymizeOrder(tenantA, orderA);

        OutboxClaim c1 = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantA,
                UUID.randomUUID(),
                "Order",
                orderA.toString(),
                2L,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderA + "\"}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(30),
                null);
        OutboxClaim c2 = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantA,
                c1.eventId(),
                "Order",
                orderA.toString(),
                2L,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderA + "\"}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(30),
                null);
        OutboxClaim c3 = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantA,
                UUID.randomUUID(),
                "Order",
                orderA.toString(),
                2L,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderA + "\"}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(30),
                "ALL");

        CountDownLatch barrier = new CountDownLatch(3);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                barrier.countDown();
                barrier.await(5, TimeUnit.SECONDS);
                return ingestionService.ingestOutboxClaim(c1);
            });
            Future<Integer> f2 = pool.submit(() -> {
                barrier.countDown();
                barrier.await(5, TimeUnit.SECONDS);
                return ingestionService.ingestOutboxClaim(c2);
            });
            Future<Integer> f3 = pool.submit(() -> {
                barrier.countDown();
                barrier.await(5, TimeUnit.SECONDS);
                return ingestionService.ingestOutboxClaim(c3);
            });
            assertThat(f1.get(15, TimeUnit.SECONDS) + f2.get(15, TimeUnit.SECONDS) + f3.get(15, TimeUnit.SECONDS))
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
            assertThat(TenantContextHolder.currentTenantId()).isEmpty();
        }

        // Historical backfill across redacted/anonymized historical orders is idempotent and inserts zero duplicates.
        assertThat(backfillService.backfillTenant(tenantA, 10)).isZero();
        assertThat(backfillService.backfillTenant(tenantA, 10)).isZero();
        assertThat(findEventsForOrder(tenantA, orderA)).hasSize(1);

        // Verify dirty watermarks recorded for BOTH UTC (2026-12-16) and Asia/Kolkata (2026-12-17) for 18:30Z!
        Integer watermarkRows = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.analytics_bucket_watermarks WHERE dirty_seq = 1 AND aggregated_seq = 0")
                        .query(Integer.class)
                        .single());
        assertThat(watermarkRows).isEqualTo(2);

        // Verify transaction rollback, backfill, cross-tenant RLS, and append-only runtime privileges.
        assertRollbackBackfillAndRls(tenantA, tenantB);
    }

    private void assertRollbackBackfillAndRls(UUID tenantA, UUID tenantB) throws Exception {
        UUID orderB = seedOrderWithCatalog(
                tenantB,
                "ORD-2026-20002",
                "CONFIRMED",
                "PREPAID",
                false,
                null,
                40_000L,
                0L,
                "b@conc.example",
                "Buyer B");
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(tenantB, () -> {
                    commerceEventRepository.insertIdempotent(directOrderRecord(tenantB, orderB));
                    throw new IllegalStateException("Forced analytics TX rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(listEventsForTenant(tenantB)).isEmpty();
        Integer tenantBWatermarks = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantB,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.analytics_bucket_watermarks")
                        .query(Integer.class)
                        .single());
        assertThat(tenantBWatermarks).isZero();

        assertThat(backfillService.backfillTenant(tenantB, 10)).isEqualTo(1);
        assertThat(backfillService.backfillTenant(tenantB, 10)).isZero();
        assertThat(listEventsForTenant(tenantB)).hasSize(1);

        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (PreparedStatement ps = appConn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantB.toString());
                ps.execute();
            }
            try (Statement st = appConn.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT count(*) FROM public.commerce_events WHERE tenant_id = '" + tenantA + "'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            assertThatThrownBy(() -> {
                        try (Statement st = appConn.createStatement()) {
                            st.executeUpdate("UPDATE public.commerce_events SET grand_total_paise = 999");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
            assertThatThrownBy(() -> {
                        try (Statement st = appConn.createStatement()) {
                            st.executeUpdate("DELETE FROM public.commerce_events");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private CommerceEventRecord directOrderRecord(UUID tenantId, UUID orderId) {
        return new CommerceEventRecord(
                UUID.randomUUID(),
                tenantId,
                UUID.randomUUID(),
                null,
                "ROLLBACK_CHECK:" + orderId,
                CommerceEventType.ORDER_CONFIRMED,
                "orders.confirmed.v1",
                1,
                "DIRECT",
                "Order",
                orderId.toString(),
                orderId,
                orderId.toString(),
                "PREPAID",
                false,
                true,
                null,
                "INR",
                40_000L,
                0L,
                0L,
                0L,
                0L,
                40_000L,
                40_000L,
                0L,
                0L,
                0L,
                0L,
                0L,
                1,
                false,
                testClock.instant(),
                testClock.instant(),
                "{}");
    }

    private UUID seedOrderWithCatalog(
            UUID tenantId,
            String displayNumber,
            String status,
            String paymentMethod,
            boolean isTest,
            UUID exchangeId,
            long subtotalPaise,
            long taxPaise,
            String email,
            String name) {
        UUID orderId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        long grandTotal = subtotalPaise + taxPaise;
        OffsetDateTime ts = OffsetDateTime.ofInstant(testClock.instant(), ZoneOffset.UTC);
        String contact = "{\"recipientName\":\"" + name + "\",\"email\":\"" + email + "\",\"phone\":\"9999999999\"}";
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, cod_allowed,
                                published_at, version, created_at, updated_at
                            ) VALUES (
                                :pid, :tid, 'Prod', :slug, 'PUBLISHED', true,
                                :ts, 1, :ts, :ts
                            )
                            """)
                    .param("pid", productId)
                    .param("tid", tenantId)
                    .param("slug", "p-" + productId.toString().substring(0, 8))
                    .param("ts", ts)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :vid, :tid, :pid, :sku, 'DEFAULT', :sub, 'INR', true, 150, 1, :ts, :ts
                            )
                            """)
                    .param("vid", variantId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", "SKU-" + variantId.toString().substring(0, 8).toUpperCase(Locale.ROOT))
                    .param("sub", subtotalPaise)
                    .param("ts", ts)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.orders (
                                id, tenant_id, display_number, customer_id, quote_id, cart_id, exchange_id,
                                payment_method, is_test, contact_snapshot, address_snapshot, policy_snapshot, currency,
                                subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                                cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                tax_paise, grand_total_paise, status, confirmed_at, version, created_at, updated_at
                            ) VALUES (
                                :oid, :tid, :num, NULL, NULL, NULL, :exId,
                                :pm, :test, CAST(:contact AS jsonb), '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                                :sub, 0, 0, 0,
                                0, :sub, :halfTax, :taxRem, 0, 0,
                                :tax, :grand, :st, :confAt, 2, :ts, :ts
                            )
                            """)
                    .param("oid", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNumber)
                    .param("exId", exchangeId)
                    .param("pm", paymentMethod)
                    .param("test", isTest)
                    .param("contact", contact)
                    .param("sub", subtotalPaise)
                    .param("halfTax", taxPaise / 2L)
                    .param("taxRem", taxPaise - (taxPaise / 2L))
                    .param("tax", taxPaise)
                    .param("grand", grandTotal)
                    .param("st", status)
                    .param("confAt", "PENDING_PAYMENT".equals(status) ? null : ts)
                    .param("ts", ts)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.order_items (
                                id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                                product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                                options_snapshot, tax_class, gst_rate_bps, cod_allowed_snapshot,
                                ordered_qty, allocated_qty, unit_price_paise, addon_unit_total_paise,
                                configured_unit_price_paise, addon_total_paise, line_subtotal_paise, discount_paise,
                                taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                shipping_paise, line_total_paise, has_addons, created_at
                            ) VALUES (
                                :iid, :tid, :oid, :pid, :vid, 'line-1',
                                'prod', 'SKU-1', 'Item Title', 'DEFAULT',
                                '{}'::jsonb, 'STANDARD', 1800, true,
                                1, 1, :sub, 0,
                                :sub, 0, :sub, 0,
                                :sub, :halfTax, :taxRem, 0, 0,
                                0, :grand, false, :ts
                            )
                            """)
                    .param("iid", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("pid", productId)
                    .param("vid", variantId)
                    .param("sub", subtotalPaise)
                    .param("halfTax", taxPaise / 2L)
                    .param("taxRem", taxPaise - (taxPaise / 2L))
                    .param("grand", grandTotal)
                    .param("ts", ts)
                    .update();
            return null;
        });
        return orderId;
    }

    private void confirmOrderAndSeedCapture(UUID tenantId, UUID orderId, long amountPaise) {
        OffsetDateTime ts = OffsetDateTime.ofInstant(testClock.instant(), ZoneOffset.UTC);
        UUID attemptId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.orders SET status = 'CONFIRMED', confirmed_at = :ts WHERE tenant_id = :tid AND id = :oid")
                    .param("ts", ts)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .update();
            UUID existingConnId = jdbcClient
                    .sql(
                            "SELECT id FROM public.payment_connections WHERE tenant_id = :tid AND mode = 'TEST' AND status = 'ACTIVE' LIMIT 1")
                    .param("tid", tenantId)
                    .query(UUID.class)
                    .optional()
                    .orElse(null);
            UUID connId = existingConnId != null ? existingConnId : UUID.randomUUID();
            String connRef = "pconn_" + connId.toString().substring(0, 8);
            if (existingConnId == null) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.payment_connections (
                                    id, tenant_id, connection_ref, provider, mode, external_account_id,
                                    key_id_masked, encrypted_credentials, encryption_key_id, credential_version,
                                    status, validation_status, version, created_at, updated_at
                                ) VALUES (
                                    :cid, :tid, :ref, 'RAZORPAY', 'TEST', 'acc_7e1', 'rzp_test_****',
                                    'env:v1:kek-v1:cipher', 'kek-v1', 1, 'ACTIVE', 'VERIFIED', 1, :ts, :ts
                                )
                                """)
                        .param("cid", connId)
                        .param("tid", tenantId)
                        .param("ref", connRef)
                        .param("ts", ts)
                        .update();
            } else {
                connRef = jdbcClient
                        .sql("SELECT connection_ref FROM public.payment_connections WHERE id = :cid")
                        .param("cid", connId)
                        .query(String.class)
                        .single();
            }
            jdbcClient
                    .sql("""
                            INSERT INTO public.payment_attempts (
                                id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                                provider, mode, expected_external_account_id, attempt_number,
                                local_operation_key, request_hash, state, outcome_uncertainty,
                                expected_amount_paise, currency, expires_at, version, created_at, updated_at
                            ) VALUES (
                                :aid, :tid, :oid, :cid, :ref, 1, 'RAZORPAY', 'TEST', 'acc_7e1', 1,
                                :opKey, repeat('a', 64), 'CAPTURED', 'NONE', :amt, 'INR', :exp, 1, :ts, :ts
                            )
                            """)
                    .param("aid", attemptId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("cid", connId)
                    .param("ref", connRef)
                    .param("opKey", "op_" + attemptId.toString().substring(0, 12))
                    .param("amt", amountPaise)
                    .param("exp", ts.plusMinutes(15))
                    .param("ts", ts)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.payment_transactions (
                                id, tenant_id, order_id, attempt_id, connection_id, expected_external_account_id,
                                mode, provider, provider_order_id, provider_payment_id, type, amount_paise,
                                currency, provider_state, signature_verified, authoritative_source,
                                commercial_status, occurred_at, version, created_at, updated_at
                            ) VALUES (
                                :txId, :tid, :oid, :aid, :cid, 'acc_7e1', 'TEST', 'RAZORPAY',
                                :poId, :ppId, 'CAPTURE', :amt, 'INR', 'captured', true, 'WEBHOOK',
                                'CONFIRMED_ORDER', :ts, 1, :ts, :ts
                            )
                            """)
                    .param("txId", txId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("aid", attemptId)
                    .param("cid", connId)
                    .param("poId", "order_" + orderId.toString().substring(0, 8))
                    .param("ppId", "pay_" + txId.toString().substring(0, 8))
                    .param("amt", amountPaise)
                    .param("ts", ts)
                    .update();
            return null;
        });
    }

    private UUID findFundingTxId(UUID tenantId, UUID orderId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.payment_transactions WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
    }

    private UUID seedRefund(
            UUID tenantId,
            UUID orderId,
            UUID txId,
            long amountPaise,
            long itemAmountPaise,
            long shippingAmountPaise,
            String status) {
        UUID refundId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(testClock.instant(), ZoneOffset.UTC);
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            UUID itemId = jdbcClient
                    .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .query(UUID.class)
                    .single();
            jdbcClient
                    .sql("""
                            INSERT INTO public.refunds (
                                id, tenant_id, order_id, payment_transaction_id,
                                refund_channel, refund_source_type, operation_key, provider_refund_id,
                                amount_paise, currency, status,
                                execution_stage, outcome_uncertainty, reason_code, reason, initiated_by,
                                attempts, max_attempts, resolved_at, version, created_at, updated_at
                            ) VALUES (
                                :rid, :tid, :oid, :txId,
                                'GATEWAY', 'MERCHANT_MANUAL', :opKey, :prId,
                                :amt, 'INR', :st,
                                :stage, 'NONE', 'RETURN', 'Partial return', 'merchant:1',
                                1, 8, :resAt, 1, :ts, :ts
                            )
                            """)
                    .param("rid", refundId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("txId", txId)
                    .param("opKey", "ref_" + refundId.toString().substring(0, 12))
                    .param(
                            "prId",
                            "SUCCEEDED".equals(status)
                                    ? "rfnd_" + refundId.toString().substring(0, 12)
                                    : null)
                    .param("amt", amountPaise)
                    .param("st", status)
                    .param("stage", "SUCCEEDED".equals(status) ? "COMPLETED" : "PROVIDER_PENDING")
                    .param("resAt", "SUCCEEDED".equals(status) ? ts : null)
                    .param("ts", ts)
                    .update();
            if (itemAmountPaise > 0) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.refund_items (
                                    id, tenant_id, refund_id, order_id, order_item_id,
                                    component_type, quantity, amount_paise, created_at
                                ) VALUES (
                                    :id, :tid, :rid, :oid, :oiId,
                                    'ITEM', 1, :amt, :ts
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("rid", refundId)
                        .param("oid", orderId)
                        .param("oiId", itemId)
                        .param("amt", itemAmountPaise)
                        .param("ts", ts)
                        .update();
            }
            if (shippingAmountPaise > 0) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.refund_items (
                                    id, tenant_id, refund_id, order_id, order_item_id,
                                    component_type, quantity, amount_paise, created_at
                                ) VALUES (
                                    :id, :tid, :rid, :oid, NULL,
                                    'SHIPPING', 0, :amt, :ts
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("rid", refundId)
                        .param("oid", orderId)
                        .param("amt", shippingAmountPaise)
                        .param("ts", ts)
                        .update();
            }
            return null;
        });
        return refundId;
    }

    private void anonymizeOrder(UUID tenantId, UUID orderId) {
        OffsetDateTime ts = OffsetDateTime.ofInstant(testClock.instant(), ZoneOffset.UTC);
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.orders
                            SET anonymized_at = :ts,
                                contact_snapshot = '{"anonymized":true}'::jsonb,
                                address_snapshot = '{"anonymized":true,"stateCode":"KA"}'::jsonb
                            WHERE tenant_id = :tid AND id = :oid
                            """)
                    .param("ts", ts)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .update();
            return null;
        });
    }

    private UUID insertOutboxEvent(
            UUID tenantId, String aggType, UUID aggId, String eventType, String payloadJson, String replayTarget) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(testClock.instant(), ZoneOffset.UTC);
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.outbox_events (
                                id, tenant_id, event_id, aggregate_type, aggregate_id,
                                aggregate_version, type, schema_version, safe_payload,
                                created_at, available_at, state, attempts, max_attempts, replay_target_consumer
                            ) VALUES (
                                :id, :tid, :eid, :aggType, :aggId,
                                1, :type, 1, CAST(:payload AS jsonb),
                                :ts, :ts, 'PENDING', 0, 5, :target
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("eid", UUID.randomUUID())
                    .param("aggType", aggType)
                    .param("aggId", aggId.toString())
                    .param("type", eventType)
                    .param("payload", payloadJson)
                    .param("ts", ts)
                    .param("target", replayTarget)
                    .update();
            return null;
        });
        return id;
    }

    private String fetchOutboxState(UUID tenantId, UUID outboxId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.outbox_events WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", outboxId)
                        .query(String.class)
                        .single());
    }

    private List<CommerceEventRecord> findEventsForOrder(UUID tenantId, UUID orderId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> commerceEventRepository.findByOrderId(tenantId, orderId));
    }

    private List<CommerceEventRecord> listEventsForTenant(UUID tenantId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> commerceEventRepository.listByTenant(tenantId));
    }

    @TestConfiguration
    static class AnalyticsTestConfig {

        @Bean
        @Primary
        MutableAnalyticsClock testAnalyticsClock() {
            return new MutableAnalyticsClock(Instant.parse("2026-12-16T18:30:00Z"));
        }

        @Bean
        @Primary
        CapturingEmailProvider testAnalyticsEmailProvider() {
            return new CapturingEmailProvider();
        }
    }

    static class MutableAnalyticsClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableAnalyticsClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void setInstant(Instant instant) {
            current.set(instant);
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

    static class CapturingEmailProvider implements EmailProviderPort {
        private final CopyOnWriteArrayList<EmailDispatchRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public EmailDispatchResult send(EmailDispatchRequest request) {
            requests.add(request);
            return new EmailDispatchResult("msg-" + UUID.randomUUID(), "test-smtp", Instant.now(), true);
        }

        List<EmailDispatchRequest> capturedFor(String email) {
            return requests.stream().filter(r -> email.equals(r.recipientRef())).toList();
        }

        void clear() {
            requests.clear();
        }
    }
}
