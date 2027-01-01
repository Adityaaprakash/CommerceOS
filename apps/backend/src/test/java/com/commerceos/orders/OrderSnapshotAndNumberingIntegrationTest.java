package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogVariantDtos.UpdateVariantRequest;
import com.commerceos.catalog.application.VariantService;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerDtos.UpdateCustomerAddressRequest;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderPlacementPort;
import com.commerceos.orders.application.OrderPlacementPort.CreateOrderCommand;
import com.commerceos.orders.application.OrderPlacementPort.CreatedOrderDraft;
import com.commerceos.orders.application.OrderPlacementPort.FinalizeOrderCommand;
import com.commerceos.orders.application.OrderPlacementPort.OrderAddonSnapshotInput;
import com.commerceos.orders.application.OrderPlacementPort.OrderLineSnapshotInput;
import com.commerceos.orders.application.OrderReadService;
import com.commerceos.orders.application.OrderReadService.OrderDetailProjection;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderSequenceType;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.internal.persistence.SequenceCounterJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers
class OrderSnapshotAndNumberingIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6A2_4mK9x";
    private static final String MIGRATION_PW = "TestMig6A2_7qL2v";
    private static final String RUNTIME_PW = "TestApp6A2_9tR5w";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.catalog.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private OrderPlacementPort orderPlacementPort;

    @Autowired
    private OrderReadService orderReadService;

    @Autowired
    private SequenceCounterJdbcRepository sequenceRepository;

    @Autowired
    private VariantService variantService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private CustomerReadFacade customerReadFacade;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void concurrentOrderNumberGenerationIsUniqueAcrossTenantsWithoutTouchingInvoiceSeries() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("seq.shopper@commerceos.test");
        StoreFixture storeA = scenario.kitroom();
        StoreFixture storeB = scenario.loomcraft();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                UUID tenantId = (i % 2 == 0) ? storeA.tenantId() : storeB.tenantId();
                Callable<String> task = () -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return allocateWithRetry(tenantId, 2026);
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Set<String> storeANumbers = new HashSet<>();
            Set<String> storeBNumbers = new HashSet<>();
            for (int i = 0; i < threads; i++) {
                String num = futures.get(i).get(15, TimeUnit.SECONDS);
                if (i % 2 == 0) {
                    storeANumbers.add(num);
                } else {
                    storeBNumbers.add(num);
                }
            }
            assertThat(storeANumbers)
                    .containsExactlyInAnyOrder("ORD-2026-00001", "ORD-2026-00002", "ORD-2026-00003", "ORD-2026-00004");
            assertThat(storeBNumbers)
                    .containsExactlyInAnyOrder("ORD-2026-00001", "ORD-2026-00002", "ORD-2026-00003", "ORD-2026-00004");
        } finally {
            pool.shutdownNow();
        }

        tenantTxExecutor.executeInTenantReadOnlyTransaction(storeA.tenantId(), () -> {
            assertThat(sequenceRepository.findNextNumber(storeA.tenantId(), OrderSequenceType.INVOICE, "INV-2026"))
                    .isEmpty();
            assertThat(sequenceRepository.findNextNumber(storeA.tenantId(), OrderSequenceType.CREDIT_NOTE, "CN-2026"))
                    .isEmpty();
            return null;
        });
    }

    @Test
    void immutableOrderSnapshotsSurviveCatalogEditsArchivalAndAddressUpdates() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("snap.shopper@commerceos.test");
        StoreFixture storeA = scenario.kitroom();
        StoreFixture storeB = scenario.loomcraft();
        var shopper = scenario.kitroomShopper();
        AuthenticatedActor ownerActor = merchantActor(scenario.kitroomOwner().userId());
        AuthenticatedActor shopperActor = shopperActor(storeA.tenantId(), shopper.userId());

        var customerAddr = addressService.createAddress(
                shopperActor,
                storeA.tenantId(),
                new CreateCustomerAddressRequest(
                        "Asha Rao", "9876543210", "42 MG Road", null, "Bengaluru", "KA", "560001", "IN", true));

        SnapshotFixtures fx = seedCatalogFixtures(storeA.tenantId());

        UUID customerId = customerReadFacade
                .findActiveCustomerForShopper(storeA.tenantId(), shopper.userId())
                .orElseThrow()
                .customerId();
        AtomicInteger expectedFiscalYear = new AtomicInteger();
        UUID orderId = tenantTxExecutor.executeInTenantTransaction(storeA.tenantId(), () -> {
            CreateOrderCommand cmd = buildSnapshotOrderCommand(
                    storeA.tenantId(),
                    customerId,
                    shopper.userId(),
                    fx.jerseyProdId(),
                    fx.jerseyVarId(),
                    fx.numDefId(),
                    fx.patchDefId(),
                    fx.patchVarId());
            CreatedOrderDraft draft = orderPlacementPort.createPendingPrepaidOrder(cmd);
            expectedFiscalYear.set(ZonedDateTime.ofInstant(draft.dbNow(), ZoneId.of("Asia/Kolkata"))
                    .getYear());
            UUID resGroupId = UUID.randomUUID();
            Instant exp = draft.dbNow().plusSeconds(900);
            jdbcClient
                    .sql("INSERT INTO public.stock_reservation_groups "
                            + "(id, tenant_id, operation_key, request_hash, order_id, status, expires_at, created_at, updated_at) "
                            + "VALUES (:id, :tid, :op, repeat('b', 64), :oid, 'ACTIVE', :exp, :now, :now)")
                    .param("id", resGroupId)
                    .param("tid", storeA.tenantId())
                    .param("op", "snap-res-" + draft.order().id())
                    .param("oid", draft.order().id())
                    .param("exp", OffsetDateTime.ofInstant(exp, ZoneOffset.UTC))
                    .param("now", OffsetDateTime.ofInstant(draft.dbNow(), ZoneOffset.UTC))
                    .update();
            orderPlacementPort.finalizeOrderPlacement(new FinalizeOrderCommand(
                    storeA.tenantId(),
                    draft.order().id(),
                    resGroupId,
                    exp,
                    null,
                    "shopper:" + shopper.userId(),
                    ActorType.SHOPPER,
                    "trace-snap"));
            return draft.order().id();
        });

        mutateCatalogAndAddress(ownerActor, shopperActor, storeA.tenantId(), customerAddr, fx);

        OrderDetailProjection detail = orderReadService.getOrderDetail(storeA.tenantId(), orderId);
        assertThat(detail.order().displayNumber().value())
                .isEqualTo(String.format("ORD-%04d-00001", expectedFiscalYear.get()));
        assertThat(detail.order().status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(detail.order().addressSnapshotJson()).contains("42 MG Road").contains("560001");
        assertThat(detail.order().grandTotalPaise()).isEqualTo(134_400L);
        assertThat(detail.items()).hasSize(1);
        assertThat(detail.items().get(0).titleSnapshot()).isEqualTo("Kitroom 26 Home");
        assertThat(detail.items().get(0).unitPricePaise()).isEqualTo(100_000L);
        List<OrderItemAddonSnapshotView> checkAddons = detail
                .addonsByItemId()
                .get(detail.items().get(0).id())
                .stream()
                .map(a -> new OrderItemAddonSnapshotView(a.inputValue(), a.componentVariantIdSnapshot()))
                .toList();
        assertThat(checkAddons)
                .containsExactlyInAnyOrder(
                        new OrderItemAddonSnapshotView("07", null),
                        new OrderItemAddonSnapshotView("UCL", fx.patchVarId()));
        assertThat(detail.history()).hasSize(1);
        assertThat(detail.history().get(0).newStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThatThrownBy(() -> orderReadService.getOrderDetail(storeB.tenantId(), orderId))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void failedOrderCreationRollsBackAllTablesIncludingSequenceCounters() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("rb.shopper@commerceos.test");
        StoreFixture storeB = scenario.loomcraft();

        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(storeB.tenantId(), () -> {
                    orderPlacementPort.createPendingPrepaidOrder(new CreateOrderCommand(
                            null,
                            storeB.tenantId(),
                            null,
                            null,
                            null,
                            null,
                            false,
                            "c".repeat(64),
                            Instant.now().plusSeconds(3600),
                            "{}",
                            "{}",
                            "{}",
                            10_000L,
                            0L,
                            0L,
                            0L,
                            10_000L,
                            0L,
                            0L,
                            0L,
                            0L,
                            0L,
                            10_000L,
                            List.of(),
                            "guest",
                            ActorType.SHOPPER,
                            "rb"));
                    return null;
                }))
                .isInstanceOf(IllegalArgumentException.class);

        String currentIstYear =
                Integer.toString(ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).getYear());
        tenantTxExecutor.executeInTenantReadOnlyTransaction(storeB.tenantId(), () -> {
            assertThat(sequenceRepository.findNextNumber(storeB.tenantId(), OrderSequenceType.ORDER, currentIstYear))
                    .isEmpty();
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.orders WHERE tenant_id = :tid")
                            .param("tid", storeB.tenantId())
                            .query(Integer.class)
                            .single())
                    .isZero();
            return null;
        });
    }

    private SnapshotFixtures seedCatalogFixtures(UUID tenantId) {
        UUID patchProdId = UUID.randomUUID();
        UUID patchVarId = UUID.randomUUID();
        UUID jerseyProdId = UUID.randomUUID();
        UUID jerseyVarId = UUID.randomUUID();
        UUID numDefId = UUID.randomUUID();
        UUID patchDefId = UUID.randomUUID();

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:pid, :tid, :title, :slug, 'PUBLISHED', 'STANDARD', :hsn, 'IN', true, now(), 1, now(), now())")
                    .param("pid", patchProdId)
                    .param("tid", tenantId)
                    .param("title", "Sleeve Badge")
                    .param("slug", "sleeve-badge")
                    .param("hsn", "6217")
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:vid, :tid, :pid, 'BADGE-01', 'PATCH:UCL', 5000, 'INR', true, 20, 1, now(), now())")
                    .param("vid", patchVarId)
                    .param("tid", tenantId)
                    .param("pid", patchProdId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:pid, :tid, :title, :slug, 'PUBLISHED', 'STANDARD', :hsn, 'IN', true, now(), 1, now(), now())")
                    .param("pid", jerseyProdId)
                    .param("tid", tenantId)
                    .param("title", "Kitroom 26 Home")
                    .param("slug", "kit-26-home")
                    .param("hsn", "6109")
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:vid, :tid, :pid, 'KIT-26-M', 'SIZE:M', 100000, 'INR', true, 250, 1, now(), now())")
                    .param("vid", jerseyVarId)
                    .param("tid", tenantId)
                    .param("pid", jerseyProdId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, "
                                    + "validation_schema, active, created_at, updated_at) VALUES "
                                    + "(:id, :tid, 'squad_no', 'NUMBER', 'Squad Number', 15000, '{}'::jsonb, true, now(), now())")
                    .param("id", numDefId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, "
                                    + "component_variant_id, active, created_at, updated_at) VALUES "
                                    + "(:id, :tid, 'ucl_patch', 'OPTION_COMPONENT', 'UCL Patch', 5000, :cv, true, now(), now())")
                    .param("id", patchDefId)
                    .param("tid", tenantId)
                    .param("cv", patchVarId)
                    .update();
            return null;
        });
        return new SnapshotFixtures(patchProdId, patchVarId, jerseyProdId, jerseyVarId, numDefId, patchDefId);
    }

    private void mutateCatalogAndAddress(
            AuthenticatedActor ownerActor,
            AuthenticatedActor shopperActor,
            UUID tenantId,
            com.commerceos.customers.application.CustomerDtos.CustomerAddressResponse customerAddr,
            SnapshotFixtures fx) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.products SET title = 'Renamed Product', version = version + 1 "
                            + "WHERE tenant_id = :tid AND id = :pid")
                    .param("tid", tenantId)
                    .param("pid", fx.jerseyProdId())
                    .update();
            return null;
        });
        variantService.updateVariant(
                ownerActor,
                tenantId,
                fx.jerseyProdId(),
                fx.jerseyVarId(),
                1L,
                new UpdateVariantRequest(null, 250_000L, null, false, null, null, null, false, null, null));
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.products SET status = 'ARCHIVED', version = version + 1 "
                            + "WHERE tenant_id = :tid AND id = :pid")
                    .param("tid", tenantId)
                    .param("pid", fx.jerseyProdId())
                    .update();
            return null;
        });
        addressService.updateAddress(
                shopperActor,
                tenantId,
                customerAddr.id(),
                customerAddr.version(),
                new UpdateCustomerAddressRequest(
                        "Changed Person",
                        "9999999999",
                        "99 Other Street",
                        null,
                        false,
                        "Mumbai",
                        "MH",
                        "400001",
                        "IN",
                        null));
    }

    private static CreateOrderCommand buildSnapshotOrderCommand(
            UUID tenantId,
            UUID customerId,
            UUID shopperUserId,
            UUID jerseyProdId,
            UUID jerseyVarId,
            UUID numDefId,
            UUID patchDefId,
            UUID patchVarId) {
        return new CreateOrderCommand(
                null,
                tenantId,
                customerId,
                null,
                null,
                null,
                false,
                null,
                null,
                "{\"recipientName\":\"Asha Rao\",\"phone\":\"9876543210\"}",
                "{\"line1\":\"42 MG Road\",\"postalCode\":\"560001\"}",
                "{\"policyVersion\":1,\"shippingMethod\":\"FLAT\"}",
                120_000L,
                0L,
                0L,
                0L,
                120_000L,
                7_200L,
                7_200L,
                0L,
                0L,
                14_400L,
                134_400L,
                List.of(new OrderLineSnapshotInput(
                        jerseyProdId,
                        jerseyVarId,
                        "line-1",
                        "kit-26-home",
                        "KIT-26-M",
                        "Kitroom 26 Home",
                        "SIZE:M",
                        "{\"size\":\"M\"}",
                        "6109",
                        "STANDARD",
                        null,
                        null,
                        1200,
                        true,
                        1,
                        100_000L,
                        20_000L,
                        120_000L,
                        20_000L,
                        120_000L,
                        0L,
                        120_000L,
                        7_200L,
                        7_200L,
                        0L,
                        0L,
                        0L,
                        134_400L,
                        List.of(
                                new OrderAddonSnapshotInput(
                                        numDefId,
                                        "SQUAD_NO",
                                        OrderAddonType.NUMBER,
                                        "Squad Number",
                                        "07",
                                        "a".repeat(64),
                                        1,
                                        15_000L,
                                        1_800L,
                                        null,
                                        0),
                                new OrderAddonSnapshotInput(
                                        patchDefId,
                                        "UCL_PATCH",
                                        OrderAddonType.OPTION_COMPONENT,
                                        "UCL Patch",
                                        "UCL",
                                        "a".repeat(64),
                                        1,
                                        5_000L,
                                        600L,
                                        patchVarId,
                                        1)))),
                "shopper:" + shopperUserId,
                ActorType.SHOPPER,
                "trace-snap");
    }

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                Instant.now(),
                true);
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID userId) {
        return new AuthenticatedActor(
                userId, AuthAudience.SHOPPER, AuthSessionState.AUTHENTICATED, tenantId, UUID.randomUUID(), null, false);
    }

    private record SnapshotFixtures(
            UUID patchProdId, UUID patchVarId, UUID jerseyProdId, UUID jerseyVarId, UUID numDefId, UUID patchDefId) {}

    private record OrderItemAddonSnapshotView(String inputValue, UUID componentVariantId) {}

    private String allocateWithRetry(UUID tenantId, int year) {
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                return tenantTxExecutor.executeInTenantTransaction(
                        tenantId,
                        () -> sequenceRepository
                                .nextOrderDisplayNumber(tenantId, year, Instant.now())
                                .value());
            } catch (TransientDataAccessException ex) {
                if (attempt == 9) {
                    throw ex;
                }
            }
        }
        throw new IllegalStateException("Exhausted retries");
    }
}
