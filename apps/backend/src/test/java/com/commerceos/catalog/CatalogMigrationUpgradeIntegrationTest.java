package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.IsolationTestSupport;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies incremental Flyway upgrade from V011 -> V013 preserving existing tenants,
 * repeat idempotent migration, and PostgreSQL native constraints/grants/RLS on size_guides and products.
 */
@Testcontainers
class CatalogMigrationUpgradeIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_9aX4mL2v";
    private static final String MIGRATION_PW = "TestMigPw_5cR8wN3k";
    private static final String RUNTIME_PW = "TestAppPw_2zH6tB8y";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Test
    void incrementalMigrationFromV011ToV013PreservesExistingTenantsAndEnforcesSchemaConstraints() throws Exception {
        // 1. Migrate up to V011 (Milestone I baseline).
        Flyway v011Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("011")
                .load();
        assertThat(v011Flyway.migrate().migrationsExecuted).isEqualTo(11);

        // Seed pre-existing tenant rows prior to V012/V013 upgrade.
        UUID kitId = UUID.randomUUID();
        UUID loomId = UUID.randomUUID();
        try (Connection migConn = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                Statement st = migConn.createStatement()) {
            st.execute("""
                    INSERT INTO public.tenants (
                        id, slug, name, status, storefront_published, timezone,
                        currency, provision_key, created_at, updated_at
                    ) VALUES
                        ('%s', 'kitroom', 'Kitroom', 'ACTIVE', true, 'Asia/Kolkata', 'INR', 'k-v011', now(), now()),
                        ('%s', 'loomcraft', 'Loomcraft', 'ACTIVE', true, 'Asia/Kolkata', 'INR', 'l-v011', now(), now())
                    """.formatted(kitId, loomId));
        }

        // 2. Apply incremental upgrade V012..V013 + repeat migration check.
        Flyway latestFlyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .validateOnMigrate(true)
                .load();
        assertThat(latestFlyway.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(latestFlyway.migrate().migrationsExecuted).isZero();
        latestFlyway.validate();

        // 3. Verify existing tenants preserved and both new tables have FORCE RLS + app_runtime constraints.
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (PreparedStatement ps = appConn.prepareStatement("SELECT count(*) FROM public.tenants")) {
                ResultSet rs = ps.executeQuery();
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
            }

            // Missing tenant context sees 0 rows in size_guides and products.
            assertThat(countRows(appConn, "SELECT count(*) FROM public.size_guides"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products"))
                    .isZero();

            // Bind Kitroom: insert guide & product with same code/slug allowed later in Loomcraft.
            setTenant(appConn, kitId);
            UUID kitGuideId = UUID.randomUUID();
            String kitMeasurements = "{\"columns\":[{\"key\":\"chest\",\"label\":\"Chest\"}],"
                    + "\"rows\":[{\"label\":\"M\",\"values\":{\"chest\":100}}]}";
            exec(appConn, """
                    INSERT INTO public.size_guides (
                        id, tenant_id, code, title, unit_default, measurements,
                        active, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'shared-code', 'Kit Guide', 'CM', '%s'::jsonb,
                        true, 1, now(), now()
                    )
                    """.formatted(kitGuideId, kitId, kitMeasurements));
            exec(appConn, """
                    INSERT INTO public.products (
                        id, tenant_id, title, slug, status, cod_allowed,
                        size_guide_id, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'Kit Item', 'shared-slug', 'DRAFT', false,
                        '%s', 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId, kitGuideId));

            // Duplicate slug in same tenant rejected by uk_products_tenant_slug.
            assertThatThrownBy(() -> exec(appConn, """
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, cod_allowed,
                                version, created_at, updated_at
                            ) VALUES (
                                '%s', '%s', 'Kit Dup', 'shared-slug', 'DRAFT', false,
                                1, now(), now()
                            )
                            """.formatted(UUID.randomUUID(), kitId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Bind Loomcraft: same code and same slug succeed independently!
            setTenant(appConn, loomId);
            String loomMeasurements = "{\"columns\":[{\"key\":\"width\",\"label\":\"Width\"}],"
                    + "\"rows\":[{\"label\":\"Std\",\"values\":{\"width\":16}}]}";
            exec(appConn, """
                    INSERT INTO public.size_guides (
                        id, tenant_id, code, title, unit_default, measurements,
                        active, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'shared-code', 'Loom Guide', 'IN', '%s'::jsonb,
                        true, 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), loomId, loomMeasurements));
            exec(appConn, """
                    INSERT INTO public.products (
                        id, tenant_id, title, slug, status, cod_allowed,
                        version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'Loom Item', 'shared-slug', 'DRAFT', false,
                        1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), loomId));
            appConn.commit();
        }
    }

    private static void setTenant(Connection conn, UUID tenantId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            ps.setString(1, tenantId.toString());
            ps.execute();
        }
    }

    private static int countRows(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }
}
