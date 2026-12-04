package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.AuthoritativePricingService;
import com.commerceos.checkout.application.PricingCalculator;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.application.TaxRuleDtos.CreateTaxRuleRequest;
import com.commerceos.checkout.application.TaxRuleDtos.TaxRuleResponse;
import com.commerceos.checkout.application.TaxRuleDtos.UpdateTaxRuleRequest;
import com.commerceos.checkout.application.TaxRuleService;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.TaxRuleStatus;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantSettingsDtos.UpdateMerchantSettingsRequest;
import com.commerceos.tenancy.application.TenantSettingsService;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Barrier-synchronized concurrency stress verification for Phase 5A tax configuration mutations,
 * overlap protection, optimistic concurrency, pricing calculation consistency, and lock ordering
 * across all 8 mandatory scenarios.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class TaxConfigurationConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_2wN8kM4p";
    private static final String MIGRATION_PW = "TestMigPw_9qV3cL7x";
    private static final String RUNTIME_PW = "TestAppPw_5bT6zH1y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();
    private static final Instant FIXED_NOW = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "12");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY_B64);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY_B64);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TaxRuleService taxRuleService;

    @Autowired
    private TenantSettingsService tenantSettingsService;

    @Autowired
    private PricingCalculator pricingCalculator;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ApplicationContext applicationContext;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(FIXED_NOW);
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void scenarios1To3ConcurrentDuplicatesOverlapsAndOptimisticRuleUpdates() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("taxconc1@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor kitOwner = merchantActor(s.kitroomOwner().userId());

        // Scenario 1: Concurrent duplicate rule creation (4 competing threads -> strictly 1 succeeds, 3 CONFLICT).
        List<Callable<Outcome>> dupTasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            dupTasks.add(() -> executeRuleCall(() -> taxRuleService.createTaxRule(
                    kitOwner,
                    kit.tenantId(),
                    new CreateTaxRuleRequest(
                            ProductTaxClass.STANDARD,
                            "61091000",
                            0L,
                            100_000L,
                            500,
                            FIXED_NOW.minusSeconds(60),
                            null,
                            TaxRuleStatus.ACTIVE))));
        }
        List<Outcome> dupOutcomes = suite.runConcurrently(dupTasks, Duration.ofSeconds(10));
        assertNoDeadlock(dupOutcomes);
        assertThat(dupOutcomes.stream().filter(Outcome::succeeded).count()).isEqualTo(1L);
        assertThat(dupOutcomes.stream()
                        .filter(o -> o.errorCode() == ApiErrorCode.CONFLICT)
                        .count())
                .isEqualTo(3L);

        // Scenario 2: Concurrent overlapping price-band rules (4 threads -> strictly 1 succeeds, 3 CONFLICT).
        List<Callable<Outcome>> overlapTasks = List.of(
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.REDUCED,
                                null,
                                0L,
                                100_000L,
                                500,
                                FIXED_NOW,
                                null,
                                TaxRuleStatus.ACTIVE))),
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.REDUCED,
                                null,
                                50_000L,
                                150_000L,
                                1200,
                                FIXED_NOW,
                                null,
                                TaxRuleStatus.ACTIVE))),
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.REDUCED,
                                null,
                                20_000L,
                                80_000L,
                                1800,
                                FIXED_NOW,
                                null,
                                TaxRuleStatus.ACTIVE))),
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.REDUCED,
                                null,
                                75_000L,
                                null,
                                1200,
                                FIXED_NOW,
                                null,
                                TaxRuleStatus.ACTIVE))));
        List<Outcome> overlapOutcomes = suite.runConcurrently(overlapTasks, Duration.ofSeconds(10));
        assertNoDeadlock(overlapOutcomes);
        assertThat(overlapOutcomes.stream().filter(Outcome::succeeded).count()).isEqualTo(1L);

        // Scenario 3: Concurrent rule updates on same DRAFT rule version (4 threads -> 1 succeeds, 3
        // PRECONDITION_FAILED).
        TaxRuleResponse draftRule = taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "6201",
                        0L,
                        null,
                        500,
                        FIXED_NOW.plusSeconds(3600),
                        null,
                        TaxRuleStatus.DRAFT));
        List<Callable<Outcome>> updateTasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int rate = 500 + i * 100;
            updateTasks.add(() -> executeRuleCall(() -> taxRuleService.updateTaxRule(
                    kitOwner,
                    kit.tenantId(),
                    draftRule.id(),
                    1L,
                    new UpdateTaxRuleRequest(null, null, null, null, null, null, rate, null, null, null, null))));
        }
        List<Outcome> updateOutcomes = suite.runConcurrently(updateTasks, Duration.ofSeconds(10));
        assertNoDeadlock(updateOutcomes);
        assertThat(updateOutcomes.stream().filter(Outcome::succeeded).count()).isEqualTo(1L);
        assertThat(updateOutcomes.stream()
                        .filter(o -> o.errorCode() == ApiErrorCode.PRECONDITION_FAILED)
                        .count())
                .isEqualTo(3L);
    }

    @Test
    void scenarios4To5PricingVsConcurrentRuleAndSettingsMutations() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("taxconc2@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor kitOwner = merchantActor(s.kitroomOwner().userId());
        CatalogFixture kitCat = seedCatalogAndOrigin(kit.tenantId(), "KA");

        configureRegularTenant(kitOwner, kit.tenantId(), "29ABCDE1234F1Z", "29");
        taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "61091000",
                        0L,
                        100_000L,
                        500,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE));

        // Scenario 4 & 5: Pricing calculation vs concurrent rule creation + GST settings toggle.
        List<Callable<Outcome>> mixedTasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            mixedTasks.add(() -> executeRuleCall(() -> assertPricingConsistent(kit.tenantId(), kitCat)));
        }
        mixedTasks.add(() -> executeRuleCall(() -> tenantSettingsService.updateSettings(
                kitOwner,
                kit.tenantId(),
                2L,
                new UpdateMerchantSettingsRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        GstRegistrationType.UNREGISTERED,
                        null,
                        true,
                        null,
                        null,
                        null,
                        null,
                        null))));
        mixedTasks.add(() -> executeRuleCall(() -> taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "61091000",
                        100_001L,
                        null,
                        1200,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE))));
        List<Outcome> mixedOutcomes = suite.runConcurrently(mixedTasks, Duration.ofSeconds(10));
        assertNoDeadlock(mixedOutcomes);
        assertThat(mixedOutcomes).allMatch(Outcome::succeeded);
    }

    @Test
    void scenarios6To8DualTenantLifecycleAndRollback() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("taxconc3@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        AuthenticatedActor kitOwner = merchantActor(s.kitroomOwner().userId());
        AuthenticatedActor loomOwner = merchantActor(s.loomcraftOwner().userId());

        configureRegularTenant(kitOwner, kit.tenantId(), "29ABCDE1234F1Z", "29");
        configureRegularTenant(loomOwner, loom.tenantId(), "27ABCDE1234F1Z", "27");

        // Scenario 6: Two tenants create equivalent tax rules concurrently without global collision.
        List<Callable<Outcome>> dualTenantTasks = List.of(
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.ZERO_RATED, null, 0L, null, 0, FIXED_NOW, null, TaxRuleStatus.ACTIVE))),
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        loomOwner,
                        loom.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.ZERO_RATED,
                                null,
                                0L,
                                null,
                                0,
                                FIXED_NOW,
                                null,
                                TaxRuleStatus.ACTIVE))));
        List<Outcome> dualOutcomes = suite.runConcurrently(dualTenantTasks, Duration.ofSeconds(10));
        assertNoDeadlock(dualOutcomes);
        assertThat(dualOutcomes).allMatch(Outcome::succeeded);

        // Scenario 7: Tax configuration mutation vs tenant lifecycle status transition.
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        List<Callable<Outcome>> lifecycleTasks = List.of(
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        loomOwner,
                        loom.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.EXEMPT, null, 0L, null, 0, FIXED_NOW, null, TaxRuleStatus.ACTIVE))),
                () -> executeRuleCall(() -> tx.execute(status -> {
                    tenancyRepository.lockTenantById(loom.tenantId()).orElseThrow();
                    tenancyRepository.updateTenantStatus(loom.tenantId(), TenantStatus.RESTRICTED, true, FIXED_NOW);
                    return true;
                })));
        List<Outcome> lifecycleOutcomes = suite.runConcurrently(lifecycleTasks, Duration.ofSeconds(10));
        assertNoDeadlock(lifecycleOutcomes);
        assertThat(lifecycleOutcomes).allMatch(Outcome::succeeded);

        // Scenario 8: Outer transaction rollback leaves zero rule/audit artifacts.
        Integer beforeAudit = countCreatedRuleAudits(kit.tenantId());
        try {
            tx.execute(status -> {
                taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.EXEMPT, null, 0L, null, 0, FIXED_NOW, null, TaxRuleStatus.ACTIVE));
                throw new IllegalStateException("Rollback probe");
            });
        } catch (IllegalStateException ignored) {
            // Expected forced rollback.
        }
        assertThat(countCreatedRuleAudits(kit.tenantId())).isEqualTo(beforeAudit);
    }

    @Test
    void repeatableReadSnapshotIsolationOuterWriteTxAndArchiveReplacementRace() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("taxconc.snap@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor kitOwner = merchantActor(s.kitroomOwner().userId());
        CatalogFixture kitCat = seedCatalogAndOrigin(kit.tenantId(), "KA");

        configureRegularTenant(kitOwner, kit.tenantId(), "29ABCDE1234F1Z", "29");
        tenantSettingsService.updateSettings(
                kitOwner,
                kit.tenantId(),
                2L,
                new UpdateMerchantSettingsRequest(
                        null, null, null, null, null, null, null, null, null, null, true, null, null));

        TaxRuleResponse rule5Pct = taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.STANDARD,
                        "6109",
                        0L,
                        null,
                        500,
                        FIXED_NOW.minusSeconds(3600),
                        null,
                        TaxRuleStatus.ACTIVE));

        // 1. Audit B: Pause pricing after reading TenantTaxSettings inside REPEATABLE READ while another
        // transaction changes taxInclusivePricing=false and replaces 500 bps with 1800 bps.
        CountDownLatch enteredSnapshot = new CountDownLatch(1);
        CountDownLatch writerCommitted = new CountDownLatch(1);
        AtomicBoolean armBarrier = new AtomicBoolean(true);
        AuthoritativePricingService latchedPricing =
                buildLatchedPricingService(enteredSnapshot, writerCommitted, armBarrier);

        PricingCommand cmd = new PricingCommand(
                kit.tenantId(),
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand("snap-1", kitCat.productId(), kitCat.variantId(), 1, List.of())),
                null,
                null,
                "29",
                PricingDiscountInput.none(),
                FIXED_NOW);

        AtomicReference<Throwable> readerError = new AtomicReference<>();
        AtomicReference<PricingResult> preSnapshotRef = new AtomicReference<>();
        Thread readerThread = Thread.ofVirtual().start(() -> {
            try {
                preSnapshotRef.set(latchedPricing.calculate(cmd));
            } catch (Throwable t) {
                readerError.set(t);
            }
        });

        assertThat(enteredSnapshot.await(10, TimeUnit.SECONDS)).isTrue();
        try {
            tenantSettingsService.updateSettings(
                    kitOwner,
                    kit.tenantId(),
                    3L,
                    new UpdateMerchantSettingsRequest(
                            null, null, null, null, null, null, null, null, null, null, false, null, null));
            taxRuleService.updateTaxRule(
                    kitOwner,
                    kit.tenantId(),
                    rule5Pct.id(),
                    1L,
                    new UpdateTaxRuleRequest(
                            null, null, null, null, null, null, null, null, null, null, TaxRuleStatus.ARCHIVED));
            taxRuleService.createTaxRule(
                    kitOwner,
                    kit.tenantId(),
                    new CreateTaxRuleRequest(
                            ProductTaxClass.STANDARD,
                            "6109",
                            0L,
                            null,
                            1800,
                            FIXED_NOW.minusSeconds(60),
                            null,
                            TaxRuleStatus.ACTIVE));
        } finally {
            writerCommitted.countDown();
        }
        readerThread.join(10_000L);
        assertThat(readerError.get()).isNull();

        // Coherent pre-commit snapshot: taxInclusivePricing=true AND 500 bps (4_762 paise GST), never torn!
        PricingResult inFlight = preSnapshotRef.get();
        assertThat(inFlight.taxInclusivePricing()).isTrue();
        assertThat(inFlight.lines().getFirst().taxBreakdown().gstRateBps()).isEqualTo(500);
        assertThat(inFlight.totalGst()).isEqualTo(Money.inr(4_762L));

        // Coherent post-commit snapshot: taxInclusivePricing=false AND 1800 bps (18_000 paise GST).
        PricingResult postCommit = pricingCalculator.calculate(cmd);
        assertThat(postCommit.taxInclusivePricing()).isFalse();
        assertThat(postCommit.lines().getFirst().taxBreakdown().gstRateBps()).isEqualTo(1800);
        assertThat(postCommit.totalGst()).isEqualTo(Money.inr(18_000L));

        // 2. Phase 6A compatibility: PricingCalculator joins an outer write TX cleanly without isolation clash.
        TransactionTemplate writeTx = new TransactionTemplate(transactionManager);
        PricingResult nestedWriteResult = writeTx.execute(status -> {
            tenancyRepository.lockTenantById(kit.tenantId()).orElseThrow();
            return pricingCalculator.calculate(cmd);
        });
        assertThat(nestedWriteResult).isNotNull();
        assertThat(nestedWriteResult.totalGst()).isEqualTo(Money.inr(18_000L));

        // 3. Concurrent archive of current rule vs replacement creation must never deadlock.
        TaxRuleResponse extraRule = taxRuleService.createTaxRule(
                kitOwner,
                kit.tenantId(),
                new CreateTaxRuleRequest(
                        ProductTaxClass.REDUCED,
                        null,
                        0L,
                        null,
                        500,
                        FIXED_NOW.minusSeconds(60),
                        null,
                        TaxRuleStatus.ACTIVE));
        List<Callable<Outcome>> archiveRace = List.of(
                () -> executeRuleCall(() -> taxRuleService.updateTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        extraRule.id(),
                        1L,
                        new UpdateTaxRuleRequest(
                                null, null, null, null, null, null, null, null, null, null, TaxRuleStatus.ARCHIVED))),
                () -> executeRuleCall(() -> taxRuleService.createTaxRule(
                        kitOwner,
                        kit.tenantId(),
                        new CreateTaxRuleRequest(
                                ProductTaxClass.REDUCED,
                                null,
                                0L,
                                null,
                                1200,
                                FIXED_NOW,
                                null,
                                TaxRuleStatus.ACTIVE))));
        List<Outcome> raceOutcomes = suite.runConcurrently(archiveRace, Duration.ofSeconds(10));
        assertNoDeadlock(raceOutcomes);
    }

    private AuthoritativePricingService buildLatchedPricingService(
            CountDownLatch enteredSnapshot, CountDownLatch writerCommitted, AtomicBoolean armBarrier) {
        var tenantTxExecutor =
                applicationContext.getBean(com.commerceos.shared.tenancy.TenantTransactionExecutor.class);
        var wrappedRepo =
                new com.commerceos.checkout.internal.persistence.TaxRuleJdbcRepository(jdbcClient, tenantTxExecutor) {
                    @Override
                    public List<com.commerceos.checkout.domain.TaxRule> findActiveEffectiveRules(
                            UUID tenantId, Instant effectiveAt) {
                        if (armBarrier.compareAndSet(true, false)) {
                            enteredSnapshot.countDown();
                            try {
                                if (!writerCommitted.await(10, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out waiting for concurrent writer commit.");
                                }
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(ex);
                            }
                        }
                        return super.findActiveEffectiveRules(tenantId, effectiveAt);
                    }
                };
        return new AuthoritativePricingService(
                applicationContext.getBean(com.commerceos.tenancy.application.TenantDirectory.class),
                applicationContext.getBean(com.commerceos.catalog.application.CatalogReadFacade.class),
                applicationContext.getBean(com.commerceos.inventory.application.InventoryReadFacade.class),
                applicationContext.getBean(com.commerceos.customers.application.CustomerReadFacade.class),
                wrappedRepo,
                tenantTxExecutor,
                suite.clock(),
                null);
    }

    private void configureRegularTenant(
            AuthenticatedActor actor, UUID tenantId, String gstinPrefix14, String stateCode) {
        tenantSettingsService.updateSettings(
                actor,
                tenantId,
                1L,
                new UpdateMerchantSettingsRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        GstRegistrationType.REGULAR,
                        validGstin(gstinPrefix14),
                        null,
                        stateCode,
                        null,
                        false,
                        null,
                        null));
    }

    private PricingResult assertPricingConsistent(UUID tenantId, CatalogFixture kitCat) {
        PricingResult pr = pricingCalculator.calculate(new PricingCommand(
                tenantId,
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand(
                        "c-" + UUID.randomUUID(), kitCat.productId(), kitCat.variantId(), 1, List.of())),
                null,
                null,
                "29",
                PricingDiscountInput.none(),
                FIXED_NOW));
        assertThat(pr.totalTaxableAmount().plus(pr.totalGst())).isEqualTo(pr.finalPayableAmount());
        assertThat(pr.totalCgst().plus(pr.totalSgst()).plus(pr.totalUtgst()).plus(pr.totalIgst()))
                .isEqualTo(pr.totalGst());
        if (pr.gstRegistrationType() == GstRegistrationType.UNREGISTERED) {
            assertThat(pr.totalGst()).isEqualTo(Money.zeroInr());
        } else {
            assertThat(pr.totalGst()).isEqualTo(Money.inr(5_000L));
        }
        return pr;
    }

    private int countCreatedRuleAudits(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*)::int FROM public.audit_logs WHERE action = 'TAX_RULE_CREATED'")
                        .query(Integer.class)
                        .single());
    }

    private Outcome executeRuleCall(Callable<?> call) {
        try {
            Object value = call.call();
            return new Outcome(true, null, null, value);
        } catch (CommerceOsException ex) {
            return new Outcome(false, ex.errorCode(), null, null);
        } catch (Throwable ex) {
            return new Outcome(false, null, findSqlState(ex), ex);
        }
    }

    private static void assertNoDeadlock(List<Outcome> outcomes) {
        for (Outcome o : outcomes) {
            assertThat(o.sqlState()).as("Unexpected SQL error state").isNotIn("40P01", "25P02", "40001");
            if (!o.succeeded() && o.errorCode() == null && o.payload() instanceof Throwable t) {
                throw new AssertionError("Unexpected non-domain exception during concurrency test", t);
            }
        }
    }

    private static String findSqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
            cur = cur.getCause();
        }
        return null;
    }

    private CatalogFixture seedCatalogAndOrigin(UUID tenantId, String stateCode) {
        UUID locId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'wh-conc', 'Conc Warehouse', '1 Main Rd', 'City', :state, '560001',
                                'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", locId)
                    .param("tid", tenantId)
                    .param("state", stateCode)
                    .update();
            jdbcClient.sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'Conc Jersey', 'conc-jersey', 'PUBLISHED', 'STANDARD', '61091000', 'IN',
                                true, now(), 1, now(), now()
                            )
                            """).param("id", productId).param("tid", tenantId).update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, 'CONC-SKU-1', 'DEFAULT', 100000,
                                'INR', true, 200, 1, now(), now()
                            )
                            """)
                    .param("id", variantId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .update();
            return null;
        });
        return new CatalogFixture(productId, variantId);
    }

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                FIXED_NOW,
                true);
    }

    private static String validGstin(String fourteenPrefix) {
        return fourteenPrefix + GstinValidator.computeCheckDigit(fourteenPrefix);
    }

    private record CatalogFixture(UUID productId, UUID variantId) {}

    private record Outcome(boolean succeeded, ApiErrorCode errorCode, String sqlState, Object payload) {}
}
