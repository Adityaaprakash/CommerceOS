package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.RequiresTenantTransaction;
import com.commerceos.shared.tenancy.TenantContext;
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
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Verifies PostgreSQL FORCE ROW LEVEL SECURITY, composite tenant foreign keys,
 * HikariCP single-connection pool reuse cleanup, REQUIRED/REQUIRES_NEW propagation,
 * rollback cleanup, and {@code rls_lookup_owner SECURITY DEFINER} catalog hardening.
 */
@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
@Import(TenantRlsAndPoolReuseIntegrationTest.RlsProbeConfig.class)
class TenantRlsAndPoolReuseIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4tN9vR2m";
    private static final String MIGRATION_PW = "TestMigPw_8xQ1cL6z";
    private static final String RUNTIME_PW = "TestAppPw_5wK3bH7p";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.15-alpine")
            .withDatabaseName("commerceos")
            .withUsername("commerceos_admin")
            .withPassword(BOOTSTRAP_PW)
            .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
            .withEnv("COMMERCEOS_MIGRATION_USER", "migration_owner")
            .withEnv("COMMERCEOS_MIGRATION_PASSWORD", MIGRATION_PW)
            .withEnv("COMMERCEOS_RUNTIME_USER", "app_runtime")
            .withEnv("COMMERCEOS_RUNTIME_PASSWORD", RUNTIME_PW)
            .withEnv("COMMERCEOS_LOOKUP_USER", "rls_lookup_owner")
            .withCopyFileToContainer(
                    MountableFile.forHostPath(CommerceOsApplicationTests.resolveBootstrapScript(), 0755),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "app_runtime");
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "1");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> "migration_owner");
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
    }

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private DeclarativeTenantProbe declarativeProbe;

    @Test
    void forceRlsBlocksUnguardedReadsWritesAndCrossTenantCompositeFks() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rls1-tenant-a-" + UUID.randomUUID(), "rls1a-store", "RLSA Store", "Asia/Kolkata", null, null))
                .tenantId();
        UUID tenantB = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rls1-tenant-b-" + UUID.randomUUID(), "rls1b-store", "RLSB Store", "Asia/Kolkata", null, null))
                .tenantId();

        assertThatThrownBy(() -> tenantTxExecutor.bindCurrentTransactionToTenant(tenantA))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> declarativeProbe.countVisibleSettings())
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));

        // Without app.tenant_id set in PostgreSQL, app_runtime sees ZERO rows across all 7 RLS tables.
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM public.tenant_settings")
                        .query(Integer.class)
                        .single())
                .isZero();
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM public.onboarding_states")
                        .query(Integer.class)
                        .single())
                .isZero();
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs")
                        .query(Integer.class)
                        .single())
                .isZero();
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM public.outbox_events")
                        .query(Integer.class)
                        .single())
                .isZero();

        // Even table owner (migration_owner) is subject to FORCE ROW LEVEL SECURITY without app.tenant_id.
        try (Connection migConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                Statement st = migConn.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM public.tenant_settings")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }

        // Even when bound to tenantA, reading or inserting for tenantB fails FORCE RLS.
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantA, () -> {
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.tenant_settings")
                            .query(Integer.class)
                            .single())
                    .isEqualTo(1);
            assertThat(jdbcClient
                            .sql("SELECT tenant_id FROM public.tenant_settings")
                            .query(UUID.class)
                            .single())
                    .isEqualTo(tenantA);

            assertThatThrownBy(() -> jdbcClient
                            .sql("""
                                    INSERT INTO public.audit_logs (
                                        id, tenant_id, actor_id, actor_type, action, resource,
                                        result, safe_diff, occurred_at
                                    ) VALUES (
                                        :id, :tenantId, 'attacker', 'MERCHANT_USER', 'CROSS_TENANT',
                                        'tenant:b', 'SUCCESS', '{}'::jsonb, now()
                                    )
                                    """)
                            .param("id", UUID.randomUUID())
                            .param("tenantId", tenantB)
                            .update())
                    .isInstanceOf(DataAccessException.class);
        });

        // Composite FK prevents linking Tenant A shopper_identity inside Tenant B shopper_session.
        UUID shopperA = UUID.randomUUID();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantA,
                () -> jdbcClient
                        .sql("""
                        INSERT INTO public.shopper_identities (
                            id, tenant_id, normalized_email, password_hash, display_name, status,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, 'fkcheck@example.com', 'hash', 'Buyer A', 'ACTIVE', now(), now()
                        )
                        """)
                        .param("id", shopperA)
                        .param("tenantId", tenantA)
                        .update());

        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransactionWithoutResult(
                        tenantB,
                        () -> jdbcClient
                                .sql("""
                        INSERT INTO public.shopper_sessions (
                            id, tenant_id, shopper_identity_id, token_hash, csrf_token_hash, auth_state,
                            last_seen_at, expires_at, absolute_expires_at, rotation_family, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :shopperId, :th, :ch, 'AUTHENTICATED',
                            now(), now() + interval '1 day', now() + interval '30 day', :rf, now(), now()
                        )
                        """)
                                .param("id", UUID.randomUUID())
                                .param("tenantId", tenantB)
                                .param("shopperId", shopperA)
                                .param("th", "a".repeat(64))
                                .param("ch", "b".repeat(64))
                                .param("rf", UUID.randomUUID())
                                .update()))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void tenantTransactionPropagationRollbackAndSingleConnectionPoolReuseClearContext() {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rls2-tenant-a-" + UUID.randomUUID(), "rls2a-store", "RLS2A Store", "Asia/Kolkata", null, null))
                .tenantId();
        UUID tenantB = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rls2-tenant-b-" + UUID.randomUUID(), "rls2b-store", "RLS2B Store", "Asia/Kolkata", null, null))
                .tenantId();

        TenantContextHolder.Scope scope = TenantContextHolder.open(TenantContext.ofId(tenantA));
        try {
            assertThat(declarativeProbe.countVisibleSettings()).isEqualTo(1);
            assertThat(declarativeProbe.readOnlySettingsTenantId()).isEqualTo(tenantA);
        } finally {
            scope.close();
        }

        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantA, () -> {
                    assertThatThrownBy(() -> TenantContextHolder.open(TenantContext.ofId(tenantB)))
                            .isInstanceOf(CommerceOsException.class);
                    tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantB, () -> {});
                }))
                .isInstanceOf(CommerceOsException.class);

        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantA, () -> {
                    auditRecorder.recordTenant(new TenantAuditEntry(
                            tenantA,
                            "actor-a",
                            ActorType.MERCHANT_USER,
                            null,
                            "OUTER_ROLLED_BACK_AUDIT",
                            "order:1",
                            AuditResult.FAILURE,
                            Map.of(),
                            null,
                            null));
                    throw new IllegalStateException("Rollback tenantA TX");
                }))
                .hasMessageContaining("Rollback tenantA TX");

        // Immediately after rollback on the EXACT SAME single Hikari connection (maximumPoolSize=1):
        String leftoverSetting = jdbcClient
                .sql("SELECT COALESCE(current_setting('app.tenant_id', true), '')")
                .query(String.class)
                .single();
        assertThat(leftoverSetting).isEmpty();
        assertThat(jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs")
                        .query(Integer.class)
                        .single())
                .isZero();

        // Sequential reuse for Tenant B sees Tenant B only and zero Tenant A rows.
        tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantB, () -> {
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.audit_logs WHERE action = 'OUTER_ROLLED_BACK_AUDIT'")
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT tenant_id FROM public.tenant_settings")
                            .query(UUID.class)
                            .single())
                    .isEqualTo(tenantB);
            return null;
        });
    }

    @Test
    void securityDefinerLookupIgnoresCallerSearchPathAndExcludesPendingDomains() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rls3-tenant-a-" + UUID.randomUUID(), "rls3a-store", "RLS3A Store", "Asia/Kolkata", null, null))
                .tenantId();
        provisioningService.registerCustomDomain(tenantA, "pending.custom-probe.example");

        try (Connection appConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (Statement st = appConn.createStatement()) {
                st.execute("SET LOCAL search_path = pg_temp");
                assertThat(lookupVerifiedTenantId(appConn, "pending.custom-probe.example"))
                        .isNull();
                assertThat(lookupVerifiedTenantId(appConn, "RLS3A-STORE.commerceos.test"))
                        .isEqualTo(tenantA);
                appConn.commit();
            } catch (SQLException ex) {
                appConn.rollback();
                throw ex;
            }
        }
    }

    private static UUID lookupVerifiedTenantId(Connection conn, String host) throws SQLException {
        try (PreparedStatement ps =
                conn.prepareStatement("SELECT tenant_id, domain_status FROM public.resolve_verified_domain(?)")) {
            ps.setString(1, host);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                assertThat(rs.getString("domain_status")).isEqualTo("VERIFIED");
                return rs.getObject("tenant_id", UUID.class);
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RlsProbeConfig {
        @Bean
        DeclarativeTenantProbe declarativeTenantProbe(JdbcClient jdbcClient) {
            return new DeclarativeTenantProbe(jdbcClient);
        }
    }

    @Component
    static class DeclarativeTenantProbe {
        private final JdbcClient jdbcClient;

        DeclarativeTenantProbe(JdbcClient jdbcClient) {
            this.jdbcClient = jdbcClient;
        }

        @RequiresTenantTransaction
        public int countVisibleSettings() {
            return jdbcClient
                    .sql("SELECT count(*) FROM public.tenant_settings")
                    .query(Integer.class)
                    .single();
        }

        @RequiresTenantTransaction(readOnly = true)
        public UUID readOnlySettingsTenantId() {
            return jdbcClient
                    .sql("SELECT tenant_id FROM public.tenant_settings")
                    .query(UUID.class)
                    .single();
        }
    }
}
