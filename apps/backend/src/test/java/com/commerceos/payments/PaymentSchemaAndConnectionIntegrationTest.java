package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.MerchantPaymentDtos.PaymentConnectionView;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentReceiptPolicy;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Integration tests verifying Batch 6B.1 PostgreSQL payment schema, authorization/step-up MFA,
 * TEST/LIVE isolation, secret redaction, credential rotation, and cross-tenant isolation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentSchemaAndConnectionIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6B1_4mK9x";
    private static final String MIGRATION_PW = "TestMig6B1_7qL2v";
    private static final String RUNTIME_PW = "TestApp6B1_9tR5w";
    private static final String KEK_V1_B64 = IsolationTestSupport.randomSecretBase64();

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
        registry.add("commerceos.payments.master-encryption-key", () -> KEK_V1_B64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private MerchantPaymentConnectionService connectionService;

    @Autowired
    private PaymentConnectionJdbcRepository connectionRepository;

    @Autowired
    private PaymentAttemptJdbcRepository attemptRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void merchantOwnerWithFreshStepUpManagesIsolatedTestAndLiveConnectionsAndSafeRotation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pay6b1.shopper@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        AuthenticatedActor ownerWithFreshStepUp = merchantActor(s.kitroomOwner().userId(), clock.instant());
        AuthenticatedActor ownerStaleStepUp =
                merchantActor(s.kitroomOwner().userId(), clock.instant().minusSeconds(1200));
        AuthenticatedActor kitroomSupport = merchantActor(s.kitroomSupport().userId(), clock.instant());

        // Non-OWNER roles and stale step-up rejected fail-closed.
        assertThatThrownBy(() -> connectionService.configureOrRotateConnection(
                        ownerStaleStepUp,
                        kitId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.TEST,
                                "acc_kit_test_01",
                                "rzp_test_kit123456",
                                "sec_kit_test_secret_99",
                                "whsec_kit_test_99"),
                        null))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.MFA_STEP_UP_REQUIRED);

        assertThatThrownBy(() -> connectionService.configureOrRotateConnection(
                        kitroomSupport,
                        kitId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.TEST,
                                "acc_kit_test_01",
                                "rzp_test_kit123456",
                                "sec_kit_test_secret_99",
                                "whsec_kit_test_99"),
                        null))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.FORBIDDEN);

        // Cross-tenant operator rejected.
        AuthenticatedActor loomOwnerFresh = merchantActor(s.loomcraftOwner().userId(), clock.instant());
        assertThatThrownBy(() -> connectionService.configureOrRotateConnection(
                        loomOwnerFresh,
                        kitId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.TEST,
                                "acc_kit_test_01",
                                "rzp_test_kit123456",
                                "sec_kit_test_secret_99",
                                "whsec_kit_test_99"),
                        null))
                .isInstanceOf(CommerceOsException.class);

        // Configure TEST & LIVE separately for Kitroom.
        PaymentConnectionView testConn = connectionService.configureOrRotateConnection(
                ownerWithFreshStepUp,
                kitId,
                new ConfigurePaymentConnectionRequest(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.TEST,
                        "acc_kit_test_01",
                        "rzp_test_kit123456",
                        "sec_kit_test_secret_99",
                        "whsec_kit_test_99"),
                null);
        PaymentConnectionView liveConn = connectionService.configureOrRotateConnection(
                ownerWithFreshStepUp,
                kitId,
                new ConfigurePaymentConnectionRequest(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.LIVE,
                        "acc_kit_live_01",
                        "rzp_live_kit654321",
                        "sec_kit_live_secret_88",
                        "whsec_kit_live_88"),
                null);

        assertThat(testConn.connectionRef()).startsWith("pconn_").isNotEqualTo(liveConn.connectionRef());
        assertThat(testConn.keyIdMasked()).isEqualTo("rzp_test_****3456");
        assertThat(liveConn.keyIdMasked()).isEqualTo("rzp_live_****4321");
        assertThat(testConn.credentialVersion()).isEqualTo(1L);

        // Plaintext secret must never appear in persisted columns, view DTOs, or audit logs.
        suite.executeInTrustedTenantTx(kitId, () -> {
            PaymentConnection stored =
                    connectionRepository.findById(kitId, testConn.id()).orElseThrow();
            assertThat(stored.encryptedCredentials())
                    .doesNotContain("sec_kit_test_secret_99")
                    .doesNotContain("rzp_test_kit123456")
                    .startsWith("env:v1:kek-v1:");
            assertThat(stored.encryptedWebhookSecret()).doesNotContain("whsec_kit_test_99");

            List<String> audits = jdbcClient
                    .sql("SELECT safe_diff::text FROM public.audit_logs WHERE tenant_id = :tid")
                    .param("tid", kitId)
                    .query(String.class)
                    .list();
            assertThat(audits.toString())
                    .doesNotContain("sec_kit_test_secret_99")
                    .doesNotContain("whsec_kit_test_99");
            return null;
        });

        // Loomcraft cannot read Kitroom connection.
        assertThatThrownBy(() -> connectionService.getConnection(loomOwnerFresh, loomId, testConn.id()))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);
    }

    @Test
    void rotationPreservesConnectionRefAndBlocksAccountSwapWhenUnresolvedAttemptsExist() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pay6b1rot.shopper@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        AuthenticatedActor ownerWithFreshStepUp = merchantActor(s.kitroomOwner().userId(), clock.instant());

        PaymentConnectionView testConn = connectionService.configureOrRotateConnection(
                ownerWithFreshStepUp,
                kitId,
                new ConfigurePaymentConnectionRequest(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.TEST,
                        "acc_kit_test_01",
                        "rzp_test_kit123456",
                        "sec_kit_test_secret_99",
                        "whsec_kit_test_99"),
                null);

        // Stale ETag on rotation rejected 412; valid ETag increments credentialVersion preserving ref & id.
        assertThatThrownBy(() -> connectionService.configureOrRotateConnection(
                        ownerWithFreshStepUp,
                        kitId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.TEST,
                                "acc_kit_test_01",
                                "rzp_test_kit777888",
                                "sec_kit_rotated_secret_77",
                                null),
                        999L))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PRECONDITION_FAILED);

        PaymentConnectionView rotated = connectionService.configureOrRotateConnection(
                ownerWithFreshStepUp,
                kitId,
                new ConfigurePaymentConnectionRequest(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.TEST,
                        "acc_kit_test_01",
                        "rzp_test_kit777888",
                        "sec_kit_rotated_secret_77",
                        null),
                testConn.version());
        assertThat(rotated.id()).isEqualTo(testConn.id());
        assertThat(rotated.connectionRef()).isEqualTo(testConn.connectionRef());
        assertThat(rotated.credentialVersion()).isEqualTo(2L);
        assertThat(rotated.version()).isEqualTo(2L);
        assertThat(rotated.keyIdMasked()).isEqualTo("rzp_test_****7888");
        assertThat(rotated.webhookSecretConfigured()).isTrue();

        // While unresolved attempt exists, changing externalAccountId or disabling connection is blocked.
        UUID stubOrder = suite.createStubOrder(kitId);
        insertStubCreatedAttempt(kitId, stubOrder, rotated, 1, "a".repeat(64));

        assertThatThrownBy(() -> connectionService.configureOrRotateConnection(
                        ownerWithFreshStepUp,
                        kitId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.TEST,
                                "acc_DIFFERENT_99",
                                "rzp_test_kit999000",
                                "sec_kit_diff_secret_66",
                                null),
                        rotated.version()))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);

        assertThatThrownBy(() -> connectionService.disableConnection(
                        ownerWithFreshStepUp, kitId, rotated.id(), rotated.version()))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);

        // Active order uniqueness rejects duplicate active attempt on same order at DB level.
        assertThatThrownBy(() -> insertStubCreatedAttempt(kitId, stubOrder, rotated, 2, "b".repeat(64)))
                .hasRootCauseInstanceOf(SQLException.class);
    }

    private AuthenticatedActor merchantActor(UUID userId, Instant stepUpAt) {
        return new AuthenticatedActor(
                userId, AuthAudience.MERCHANT, AuthSessionState.AUTHENTICATED, null, UUID.randomUUID(), stepUpAt, true);
    }

    private void insertStubCreatedAttempt(
            UUID tenantId, UUID orderId, PaymentConnectionView conn, int attemptNum, String reqHash) {
        Instant now = clock.instant();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            attemptRepository.insert(new PaymentAttempt(
                    UUID.randomUUID(),
                    tenantId,
                    orderId,
                    conn.id(),
                    conn.connectionRef(),
                    conn.credentialVersion(),
                    PaymentProvider.RAZORPAY,
                    PaymentMode.TEST,
                    conn.externalAccountId(),
                    attemptNum,
                    PaymentReceiptPolicy.deriveLocalOperationKey(tenantId, orderId, attemptNum),
                    reqHash,
                    null,
                    null,
                    null,
                    false,
                    null,
                    PaymentAttemptState.CREATED,
                    PaymentOutcomeUncertainty.NONE,
                    10_000L,
                    "INR",
                    null,
                    0L,
                    null,
                    0,
                    false,
                    null,
                    null,
                    now.plusSeconds(900),
                    1L,
                    now,
                    now));
            return null;
        });
    }
}
