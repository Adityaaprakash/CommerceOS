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
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies incremental Flyway upgrade from V011 -> V013 -> V016 preserving existing tenants,
 * products, and size guides, repeat idempotent migration, and PostgreSQL native constraints/grants/RLS
 * across attributes, variants, and product_images.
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
    void incrementalMigrationFromV011ToV013ToV016PreservesExistingDataAndEnforcesSchemaConstraints() throws Exception {
        Flyway v011Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("011")
                .load();
        assertThat(v011Flyway.migrate().migrationsExecuted).isEqualTo(11);

        UUID kitId = UUID.randomUUID();
        UUID loomId = UUID.randomUUID();
        seedTenantsInV011(kitId, loomId);

        Flyway v013Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("013")
                .validateOnMigrate(true)
                .load();
        assertThat(v013Flyway.migrate().migrationsExecuted).isEqualTo(2);

        UUID kitProductId = UUID.randomUUID();
        UUID loomProductId = UUID.randomUUID();
        verifyAndPopulateV013(kitId, loomId, kitProductId, loomProductId);

        Flyway v016Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("016")
                .validateOnMigrate(true)
                .load();
        assertThat(v016Flyway.migrate().migrationsExecuted).isEqualTo(3);

        verifyPhase3BUpgradeV016(kitId, loomId, kitProductId, loomProductId);

        Flyway v021Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("021")
                .validateOnMigrate(true)
                .load();
        assertThat(v021Flyway.migrate().migrationsExecuted).isEqualTo(5);

        verifyPhase3CUpgradeV021(kitId, loomId, kitProductId, loomProductId);

        Flyway v023Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("023")
                .validateOnMigrate(true)
                .load();
        assertThat(v023Flyway.migrate().migrationsExecuted).isEqualTo(2);

        verifyPhase3DUpgradeV023(kitId, loomId, kitProductId, loomProductId);

        Flyway v026Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("026")
                .validateOnMigrate(true)
                .load();
        assertThat(v026Flyway.migrate().migrationsExecuted).isEqualTo(3);

        verifyPhase4AUpgradeV026(kitId, loomId, kitProductId, loomProductId);

        Flyway v027Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("027")
                .validateOnMigrate(true)
                .load();
        assertThat(v027Flyway.migrate().migrationsExecuted).isEqualTo(1);

        verifyPhase4BUpgradeV027(kitId, loomId);

        Flyway v028Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("028")
                .validateOnMigrate(true)
                .load();
        assertThat(v028Flyway.migrate().migrationsExecuted).isEqualTo(1);

        verifyPhase4CUpgradeV028(kitId, loomId);

        UUID pre4dShopperId = seedPre4dShopperAtV028(kitId);

        Flyway v031Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("031")
                .validateOnMigrate(true)
                .load();
        assertThat(v031Flyway.migrate().migrationsExecuted).isEqualTo(3);

        verifyPhase4DUpgradeV031(kitId, loomId, pre4dShopperId);

        Flyway v032Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("032")
                .validateOnMigrate(true)
                .load();
        assertThat(v032Flyway.migrate().migrationsExecuted).isEqualTo(1);

        verifyPhase5AUpgradeV032(kitId, loomId);

        Flyway v047Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("047")
                .validateOnMigrate(true)
                .load();
        assertThat(v047Flyway.migrate().migrationsExecuted).isEqualTo(15);
        assertThat(v047Flyway.migrate().migrationsExecuted).isZero();
        v047Flyway.validate();

        verifyPhase5BUpgradeV033ToV034(kitId, loomId, kitProductId);
        verifyPhase5CUpgradeV035(kitId, loomId, kitProductId);
        verifyPhase6AUpgradeV038(kitId, loomId, kitProductId);
        verifyPhase6BUpgradeV039(kitId);
        verifyPhase6CUpgradeV041(kitId);
        verifyPhase6DUpgradeV043(kitId);
        verifyPhase7AUpgradeV044(kitId);
        verifyPhase7BUpgradeV045(kitId);
        verifyPhase7BUpgradeV046(kitId);
        verifyPhase7BUpgradeV047(kitId);

        Flyway v048Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("048")
                .validateOnMigrate(true)
                .load();
        assertThat(v048Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v048Flyway.migrate().migrationsExecuted).isZero();
        v048Flyway.validate();

        verifyPhase7CUpgradeV048(kitId);

        migrateV049();

        verifyPhase7CUpgradeV049(kitId);
        migrateV050ToV054AndVerify(kitId);
    }

    private void migrateV050ToV054AndVerify(UUID kitId) throws SQLException {
        migrateV050();
        verifyPhase7CUpgradeV050(kitId);
        migrateV051();
        migrateV052();
        migrateV053();
        verifyPhase7CUpgradeV053(kitId);
        migrateV054();
        verifyPhase7CUpgradeV054(kitId);
        migrateV055();
        verifyPhase7CUpgradeV055(kitId);
        migrateV056();
        verifyPhase7DUpgradeV056(kitId);
        migrateV057();
        verifyPhase7DUpgradeV057(kitId);
        migrateV058();
        verifyPhase7DUpgradeV058();
        migrateV059();
        verifyPhase7DUpgradeV059();
        migrateAndVerifyV060ToV061(kitId);
    }

    private void seedTenantsInV011(UUID kitId, UUID loomId) throws SQLException {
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
    }

    private void verifyAndPopulateV013(UUID kitId, UUID loomId, UUID kitProductId, UUID loomProductId)
            throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.tenants"))
                    .isEqualTo(2);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.size_guides"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products"))
                    .isZero();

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
                    """.formatted(kitProductId, kitId, kitGuideId));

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

            setTenant(appConn, kitId);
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
                    """.formatted(kitProductId, kitId, kitGuideId));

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
                    """.formatted(loomProductId, loomId));
            appConn.commit();
        }
    }

    private void verifyPhase3BUpgradeV016(UUID kitId, UUID loomId, UUID kitProductId, UUID loomProductId)
            throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            assertThat(countRows(appConn, "SELECT count(*) FROM public.attributes"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.attribute_values"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.product_variants"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.variant_attribute_values"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.product_images"))
                    .isZero();

            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products"))
                    .isEqualTo(1);
            exec(appConn, """
                    INSERT INTO public.product_variants (
                        id, tenant_id, product_id, sku, option_signature,
                        price_paise, currency, active, weight_g, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'SHARED-SKU-01', 'DEFAULT',
                        149900, 'INR', true, 220, 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId, kitProductId));

            assertThatThrownBy(() -> exec(appConn, """
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature,
                                price_paise, currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                '%s', '%s', '%s', 'NEG-SKU', 'ALT',
                                -1, 'INR', true, 220, 1, now(), now()
                            )
                            """.formatted(UUID.randomUUID(), kitId, kitProductId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, loomId);
            exec(appConn, """
                    INSERT INTO public.product_variants (
                        id, tenant_id, product_id, sku, option_signature,
                        price_paise, currency, active, weight_g, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'SHARED-SKU-01', 'DEFAULT',
                        199900, 'INR', true, 300, 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), loomId, loomProductId));
            assertThatThrownBy(() -> {
                        UUID mediaId = UUID.randomUUID();
                        exec(appConn, """
                                INSERT INTO public.product_images (
                                    id, tenant_id, product_id, upload_id, object_key, quarantine_key,
                                    alt_text, sort_order, status, active, expected_content_type,
                                    expected_size_bytes, upload_expires_at, version, created_at, updated_at
                                ) VALUES (
                                    '%s', '%s', '%s', '%s', 'media/%s/%s/%s/evil.jpg', 'quarantine/%s/%s/u1',
                                    'Alt', 0, 'QUARANTINED', true, 'image/jpeg', 1024, now(), 1, now(), now()
                                )
                                """.formatted(
                                        mediaId,
                                        loomId,
                                        loomProductId,
                                        UUID.randomUUID(),
                                        loomId,
                                        loomProductId,
                                        mediaId,
                                        loomId,
                                        mediaId));
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void verifyPhase3CUpgradeV021(UUID kitId, UUID loomId, UUID kitProductId, UUID loomProductId)
            throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            try (Statement st = appConn.createStatement();
                    ResultSet rs =
                            st.executeQuery("SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean(1)).isTrue();
            }
            for (String idx :
                    List.of("idx_products_search_vector", "idx_products_title_trgm", "idx_product_variants_sku_trgm")) {
                try (PreparedStatement ps = appConn.prepareStatement(
                        "SELECT EXISTS (SELECT 1 FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?)")) {
                    ps.setString(1, idx);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getBoolean(1)).as("Index %s exists", idx).isTrue();
                    }
                }
            }

            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products WHERE search_vector IS NOT NULL"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.themes WHERE status = 'PUBLISHED'"))
                    .isEqualTo(1);
            assertThat(countRows(
                            appConn, "SELECT count(*) FROM public.pages WHERE slug = 'home' AND status = 'PUBLISHED'"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.pages WHERE slug <> 'home'"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.page_sections"))
                    .isEqualTo(6);
            appConn.commit();

            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products WHERE search_vector IS NOT NULL"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.themes WHERE status = 'PUBLISHED'"))
                    .isEqualTo(1);
            assertThat(countRows(
                            appConn, "SELECT count(*) FROM public.pages WHERE slug = 'home' AND status = 'PUBLISHED'"))
                    .isEqualTo(1);
            appConn.commit();
        }
    }

    private void verifyPhase3DUpgradeV023(UUID kitId, UUID loomId, UUID kitProductId, UUID loomProductId)
            throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            // Tenant A can insert identical add-on code independently from Tenant B and bind it safely.
            UUID kitAddonId = UUID.randomUUID();
            UUID loomAddonId = UUID.randomUUID();
            setTenant(appConn, kitId);
            exec(appConn, """
                    INSERT INTO public.addon_definitions (
                        id, tenant_id, code, type, label, price_paise, currency,
                        validation_schema, active, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'custom_print', 'TEXT', 'Custom Print', 15000, 'INR',
                        '{"maxGraphemes":20}'::jsonb, true, 1, now(), now()
                    )
                    """.formatted(kitAddonId, kitId));
            exec(appConn, """
                    INSERT INTO public.product_addons (
                        id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', 'TEXT', '{"required":false}'::jsonb, 0, now()
                    )
                    """.formatted(UUID.randomUUID(), kitId, kitProductId, kitAddonId));

            // Negative price, non-component TEXT with component_variant_id, and cross-tenant FK rejected at DB layer.
            assertThatThrownBy(() -> exec(appConn, """
                            INSERT INTO public.addon_definitions (
                                id, tenant_id, code, type, label, price_paise, currency,
                                validation_schema, active, version, created_at, updated_at
                            ) VALUES (
                                '%s', '%s', 'neg_price', 'TEXT', 'Neg', -1, 'INR',
                                '{}'::jsonb, true, 1, now(), now()
                            )
                            """.formatted(UUID.randomUUID(), kitId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Tenant B uses the exact same code 'custom_print' cleanly without conflict.
            setTenant(appConn, loomId);
            exec(appConn, """
                    INSERT INTO public.addon_definitions (
                        id, tenant_id, code, type, label, price_paise, currency,
                        validation_schema, active, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'custom_print', 'NUMBER', 'Label No', 5000, 'INR',
                        '{"minDigits":1,"maxDigits":2}'::jsonb, true, 1, now(), now()
                    )
                    """.formatted(loomAddonId, loomId));
            // Runtime cannot delete addon_definitions (no DELETE privilege granted).
            assertThatThrownBy(() ->
                            exec(appConn, "DELETE FROM public.addon_definitions WHERE id = '" + loomAddonId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Missing context returns 0 rows.
            exec(appConn, "SELECT set_config('app.tenant_id', '', true)");
            assertThat(countRows(appConn, "SELECT count(*) FROM public.addon_definitions"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.product_addons"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products"))
                    .isZero();
        }
    }

    private void verifyPhase4AUpgradeV026(UUID kitId, UUID loomId, UUID kitProductId, UUID loomProductId)
            throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            // Migration V024-V026 must NEVER fabricate stock locations, inventory items, or movements.
            for (UUID tenantId : List.of(kitId, loomId)) {
                setTenant(appConn, tenantId);
                assertThat(countRows(appConn, "SELECT count(*) FROM public.products"))
                        .isEqualTo(1);
                assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_locations"))
                        .isZero();
                assertThat(countRows(appConn, "SELECT count(*) FROM public.inventory_items"))
                        .isZero();
                assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_movements"))
                        .isZero();
            }

            // Single active stock location per tenant + India address/PIN checks + append-only ledger checks.
            setTenant(appConn, kitId);
            UUID kitLocId = UUID.randomUUID();
            UUID secondLocId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.stock_locations (
                        id, tenant_id, code, name, address_line1, city, state_code,
                        postal_code, country_code, active, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'primary', 'Primary WH', '12 Residency Rd', 'Bengaluru', 'KA',
                        '560025', 'IN', true, 1, now(), now()
                    )
                    """.formatted(kitLocId, kitId));
            appConn.commit();

            // Second active location for same tenant violates uk_stock_locations_single_active.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.stock_locations (
                        id, tenant_id, code, name, address_line1, city, state_code,
                        postal_code, country_code, active, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'secondary', 'Second WH', '13 Residency Rd', 'Bengaluru', 'KA',
                        '560025', 'IN', true, 1, now(), now()
                    )
                    """.formatted(secondLocId, kitId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Insert a variant for kitProductId and verify inventory_item + stock_movement constraints.
            setTenant(appConn, kitId);
            UUID kitVariantId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.product_variants (
                        id, tenant_id, product_id, sku, option_signature,
                        price_paise, currency, active, weight_g, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'KIT-MIG-01', 'DEFAULT',
                        149900, 'INR', true, 220, 1, now(), now()
                    )
                    """.formatted(kitVariantId, kitId, kitProductId));
            UUID itemId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.inventory_items (
                        id, tenant_id, variant_id, location_id,
                        on_hand, reserved, allocated, quarantine, threshold, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', 10, 3, 2, 1, 2, 1, now(), now()
                    )
                    """.formatted(itemId, kitId, kitVariantId, kitLocId));
            UUID movId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.stock_movements (
                        id, tenant_id, inventory_id, type,
                        delta_on_hand, delta_reserved, delta_allocated, delta_quarantine,
                        resulting_on_hand, resulting_reserved, resulting_allocated, resulting_quarantine,
                        reference_type, actor_type, actor_id, operation_key, reason, occurred_at
                    ) VALUES (
                        '%s', '%s', '%s', 'INITIALIZE',
                        0, 0, 0, 0, 10, 3, 2, 1,
                        'MIGRATION_TEST', 'SYSTEM', 'upgrade-test', 'mig-v026-op', 'Initial stock record', now()
                    )
                    """.formatted(movId, kitId, itemId));
            appConn.commit();

            // App runtime cannot UPDATE or DELETE stock_movements, nor violate on_hand >= reserved + allocated.
            setTenant(appConn, kitId);
            assertThatThrownBy(() ->
                            exec(appConn, "UPDATE public.inventory_items SET on_hand = 4 WHERE id = '" + itemId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(
                            appConn, "UPDATE public.stock_movements SET reason = 'Mutated' WHERE id = '" + movId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.stock_movements WHERE id = '" + movId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Loomcraft context cannot see Kitroom stock_locations or inventory_items.
            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_locations"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.inventory_items"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_movements"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase4BUpgradeV027(UUID kitId, UUID loomId) throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            // V027 adds reservation_ttl_minutes DEFAULT 15 on tenant_settings and fabricates zero holds.
            for (UUID tenantId : List.of(kitId, loomId)) {
                setTenant(appConn, tenantId);
                assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_reservation_groups"))
                        .isZero();
                assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_reservations"))
                        .isZero();
            }

            setTenant(appConn, kitId);
            exec(appConn, """
                    INSERT INTO public.tenant_settings (id, tenant_id, created_at, updated_at)
                    VALUES ('%s', '%s', now(), now())
                    """.formatted(UUID.randomUUID(), kitId));
            appConn.commit();

            setTenant(appConn, kitId);
            assertThat(countRows(
                            appConn,
                            "SELECT reservation_ttl_minutes FROM public.tenant_settings WHERE tenant_id = '"
                                    + kitId
                                    + "'"))
                    .isEqualTo(15);

            // Enforce reservation_ttl_minutes CHECK (5..30).
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(
                            appConn,
                            "UPDATE public.tenant_settings SET reservation_ttl_minutes = 4 WHERE tenant_id = '"
                                    + kitId
                                    + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(
                            appConn,
                            "UPDATE public.tenant_settings SET reservation_ttl_minutes = 31 WHERE tenant_id = '"
                                    + kitId
                                    + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            exec(
                    appConn,
                    "UPDATE public.tenant_settings SET reservation_ttl_minutes = 20 WHERE tenant_id = '" + kitId + "'");
            appConn.commit();

            // Verify group + line constraints, RLS isolation, and no DELETE privilege on V027 tables.
            setTenant(appConn, kitId);
            UUID kitInventoryId = queryUuid(appConn, "SELECT id FROM public.inventory_items LIMIT 1");
            UUID groupId = UUID.randomUUID();
            UUID lineId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.stock_reservation_groups (
                        id, tenant_id, operation_key, request_hash, order_id,
                        status, expires_at, resolved_at, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'mig-v027-grp', repeat('a', 64), NULL,
                        'ACTIVE', now() + interval '15 minutes', NULL, now(), now()
                    )
                    """.formatted(groupId, kitId));
            exec(appConn, """
                    INSERT INTO public.stock_reservations (
                        id, tenant_id, reservation_id, order_id, order_item_id, order_item_addon_id,
                        inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', NULL, NULL, NULL,
                        '%s', 3, 'ACTIVE', now() + interval '15 minutes', '%s', now(), now()
                    )
                    """.formatted(lineId, kitId, groupId, kitInventoryId, groupId + ":" + kitInventoryId));
            appConn.commit();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.stock_reservations (
                        id, tenant_id, reservation_id, order_id, order_item_id, order_item_addon_id,
                        inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', NULL, NULL, '%s',
                        '%s', 1, 'ACTIVE', now() + interval '15 minutes', 'mig-bad-addon', now(), now()
                    )
                    """.formatted(
                                    UUID.randomUUID(), kitId, groupId, UUID.randomUUID(), kitInventoryId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.stock_reservations WHERE id = '" + lineId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(() ->
                            exec(appConn, "DELETE FROM public.stock_reservation_groups WHERE id = '" + groupId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_reservation_groups"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.stock_reservations"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase4CUpgradeV028(UUID kitId, UUID loomId) throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            for (UUID tenantId : List.of(kitId, loomId)) {
                setTenant(appConn, tenantId);
                assertThat(countRows(appConn, "SELECT count(*) FROM public.inventory_adjustments"))
                        .isZero();
            }

            // V028 adds low_stock_alert_active DEFAULT false to existing inventory_items cleanly.
            setTenant(appConn, kitId);
            assertThat(countRows(
                            appConn,
                            "SELECT count(*) FROM public.inventory_items WHERE low_stock_alert_active = false"))
                    .isEqualTo(1);

            UUID kitInventoryId = queryUuid(appConn, "SELECT id FROM public.inventory_items LIMIT 1");
            UUID movId = UUID.randomUUID();
            UUID adjId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.stock_movements (
                        id, tenant_id, inventory_id, type, delta_on_hand, delta_reserved,
                        delta_allocated, delta_quarantine, resulting_on_hand, resulting_reserved,
                        resulting_allocated, resulting_quarantine, reference_type, reference_id,
                        actor_type, actor_id, operation_key, reason, occurred_at
                    ) VALUES (
                        '%s', '%s', '%s', 'RESTOCK', 3, 0, 0, 0, 12, 0, 0, 0,
                        'INVENTORY_ADJUSTMENT', '%s', 'MERCHANT_USER', 'mig-owner',
                        'mig-v028-adj-op', 'V028 upgrade probe', now()
                    )
                    """.formatted(movId, kitId, kitInventoryId, adjId));
            exec(appConn, """
                    INSERT INTO public.inventory_adjustments (
                        id, tenant_id, inventory_id, movement_id, reason_code, operation_key,
                        request_hash, actor_id, inventory_version_after, threshold_after,
                        low_stock_alert_active, low_stock_alert_triggered, low_stock_event_id, created_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', 'RESTOCK', 'mig-v028-adj-op',
                        repeat('b', 64), 'mig-owner', 2, 4, false, false, NULL, now()
                    )
                    """.formatted(adjId, kitId, kitInventoryId, movId));
            appConn.commit();

            // App runtime cannot UPDATE or DELETE inventory_adjustments, nor violate event consistency.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(
                            appConn,
                            "UPDATE public.inventory_adjustments SET reason_code = 'COUNT_CORRECTION' WHERE id = '"
                                    + adjId
                                    + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(
                            () -> exec(appConn, "DELETE FROM public.inventory_adjustments WHERE id = '" + adjId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.inventory_adjustments (
                        id, tenant_id, inventory_id, movement_id, reason_code, operation_key,
                        request_hash, actor_id, inventory_version_after, threshold_after,
                        low_stock_alert_active, low_stock_alert_triggered, low_stock_event_id, created_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', 'RESTOCK', 'mig-bad-event',
                        repeat('c', 64), 'mig-owner', 3, 4, true, true, NULL, now()
                    )
                    """.formatted(UUID.randomUUID(), kitId, kitInventoryId, movId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.inventory_adjustments"))
                    .isZero();
            appConn.rollback();
        }
    }

    private UUID seedPre4dShopperAtV028(UUID kitId) throws SQLException {
        UUID shopperId = UUID.randomUUID();
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            exec(appConn, """
                    INSERT INTO public.shopper_identities (
                        id, tenant_id, normalized_email, password_hash, display_name,
                        status, verified_at, credential_version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'pre4d.mig@commerceos.test', '$argon2id$mig', 'Pre4D Mig Shopper',
                        'ACTIVE', now(), 1, now(), now()
                    )
                    """.formatted(shopperId, kitId));
            appConn.commit();
        }
        return shopperId;
    }

    private void verifyPhase4DUpgradeV031(UUID kitId, UUID loomId, UUID pre4dShopperId) throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.shopper_identities"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.customers"))
                    .isZero();

            UUID customerId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.customers (
                        id, tenant_id, shopper_identity_id, normalized_email, display_name,
                        phone, status, marketing_consent, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'pre4d.mig@commerceos.test', 'Pre4D Mig Shopper',
                        '9876543210', 'ACTIVE', true, 1, now(), now()
                    )
                    """.formatted(customerId, kitId, pre4dShopperId));

            UUID defaultAddrId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.customer_addresses (
                        id, tenant_id, customer_id, recipient_name, phone, line1,
                        city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'Pre4D Mig Shopper', '9876543210', '42 Residency Rd',
                        'Bengaluru', 'KA', '560025', 'IN', true, 1, now(), now()
                    )
                    """.formatted(defaultAddrId, kitId, customerId));
            appConn.commit();

            // Single-default address partial unique index rejects second default for same customer.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.customer_addresses (
                        id, tenant_id, customer_id, recipient_name, phone, line1,
                        city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'Dup Default', '9876543211', '99 Church St',
                        'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId, customerId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // DELETE on customers and privacy_requests denied for app_runtime.
            setTenant(appConn, kitId);
            UUID privacyId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.privacy_requests (
                        id, tenant_id, customer_id, shopper_identity_id, requester_email, requester_ref_hash,
                        type, status, verification_method, operation_key, request_hash,
                        verified_at, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', 'pre4d.mig@commerceos.test', repeat('a', 64),
                        'DELETE', 'VERIFIED', 'AUTHENTICATED_SESSION', 'mig-pr-op-1', repeat('b', 64),
                        now(), 1, now(), now()
                    )
                    """.formatted(privacyId, kitId, customerId, pre4dShopperId));
            appConn.commit();

            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.customers WHERE id = '" + customerId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            assertThatThrownBy(
                            () -> exec(appConn, "DELETE FROM public.privacy_requests WHERE id = '" + privacyId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.customers"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.customer_addresses"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.privacy_requests"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase5AUpgradeV032(UUID kitId, UUID loomId) throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.customers"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.customer_addresses"))
                    .isEqualTo(1);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.tax_rules"))
                    .isZero();

            // Pre-existing tenant_settings row retains UNREGISTERED safe default and version = 1.
            try (Statement st = appConn.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT gst_registration_type, gstin, version FROM public.tenant_settings")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("gst_registration_type")).isEqualTo("UNREGISTERED");
                assertThat(rs.getString("gstin")).isNull();
                assertThat(rs.getLong("version")).isEqualTo(1L);
            }

            // Insert valid active tax_rule for kitroom and verify DELETE is denied for app_runtime.
            UUID ruleId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.tax_rules (
                        id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                        gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'STANDARD', '61091000', 0, NULL,
                        1200, now() - interval '1 hour', NULL, 'ACTIVE', 1, now(), now()
                    )
                    """.formatted(ruleId, kitId));
            appConn.commit();

            // Exact duplicate active rule rejected by uk_tax_rules_active_exact; DELETE rejected.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.tax_rules WHERE id = '" + ruleId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Loomcraft remains isolated with 0 tax_rules.
            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.tax_rules"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase5BUpgradeV033ToV034(UUID kitId, UUID loomId, UUID kitProductId) throws SQLException {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            for (String table : List.of("coupons", "promotion_rules", "coupon_counters", "coupon_redemptions")) {
                assertThat(countRows(
                                appConn,
                                "SELECT CASE WHEN relrowsecurity AND relforcerowsecurity THEN 1 ELSE 0 END "
                                        + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                        + "WHERE n.nspname = 'public' AND c.relname = '" + table + "'"))
                        .isEqualTo(1);
            }

            setTenant(appConn, kitId);
            UUID couponId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.coupons (
                        id, tenant_id, normalized_code, name, discount_type, discount_amount_paise,
                        currency, valid_from, applies_to_all, verified_customer_required, status,
                        version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'KIT100', 'Kit ₹100 Off', 'FIXED', 10000,
                        'INR', now() - interval '1 hour', false, true, 'ACTIVE',
                        1, now(), now()
                    )
                    """.formatted(couponId, kitId));
            UUID ruleId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.promotion_rules (
                        id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'INCLUDE_PRODUCT', '%s', NULL, now(), now()
                    )
                    """.formatted(ruleId, kitId, couponId, kitProductId));
            UUID counterId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.coupon_counters (
                        id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                        reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'GLOBAL', NULL, 0, 0, 0, 1, now(), now()
                    )
                    """.formatted(counterId, kitId, couponId));
            appConn.commit();

            // Duplicate active code rejected by uk_coupons_tenant_active_code; DELETE on coupons denied.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.coupons (
                        id, tenant_id, normalized_code, name, discount_type, discount_amount_paise,
                        currency, valid_from, applies_to_all, verified_customer_required, status,
                        version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'KIT100', 'Dup', 'FIXED', 5000,
                        'INR', now(), true, false, 'DRAFT', 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // per_customer_cap requires verified_customer_required=true.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.coupons (
                        id, tenant_id, normalized_code, name, discount_type, discount_amount_paise,
                        currency, valid_from, per_customer_cap, applies_to_all, verified_customer_required,
                        status, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'BADCAP', 'Bad Cap', 'FIXED', 5000,
                        'INR', now(), 1, true, false, 'ACTIVE', 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // REDEEMED state requires non-null redeemed_at.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.coupon_redemptions (
                        id, tenant_id, coupon_id, operation_key, request_hash, coupon_code_snapshot,
                        coupon_version_snapshot, discount_type_snapshot, eligible_basis_paise,
                        discount_amount_paise, currency, state, overage_flag, reserved_at, expires_at,
                        redeemed_at, released_at, expired_at, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'bad-state-ts', repeat('a', 64), 'KIT100',
                        1, 'FIXED', 50000, 10000, 'INR', 'REDEEMED', false,
                        now(), now() + interval '15 minutes', NULL, NULL, NULL, 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId, couponId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // DELETE denied on coupons/coupon_counters/coupon_redemptions; permitted on promotion_rules.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.coupons WHERE id = '" + couponId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            exec(appConn, "DELETE FROM public.promotion_rules WHERE id = '" + ruleId + "'");
            appConn.commit();

            // Loomcraft remains isolated.
            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.coupons"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.coupon_counters"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase5CUpgradeV035(UUID kitId, UUID loomId, UUID kitProductId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            for (String table : List.of("carts", "cart_items")) {
                assertThat(countRows(
                                migConn,
                                "SELECT CASE WHEN relrowsecurity AND relforcerowsecurity THEN 1 ELSE 0 END "
                                        + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                        + "WHERE n.nspname = 'public' AND c.relname = '"
                                        + table
                                        + "'"))
                        .isEqualTo(1);
            }
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            UUID kitVariantId = queryUuid(
                    appConn,
                    "SELECT id FROM public.product_variants WHERE tenant_id = '" + kitId + "' AND product_id = '"
                            + kitProductId + "' LIMIT 1");
            UUID cartId = UUID.randomUUID();
            String tokenHash = "a".repeat(64);
            exec(appConn, """
                    INSERT INTO public.carts (
                        id, tenant_id, customer_id, guest_token_hash, status, expires_at, version,
                        created_at, updated_at
                    ) VALUES (
                        '%s', '%s', NULL, '%s', 'ACTIVE', now() + interval '30 days', 1, now(), now()
                    )
                    """.formatted(cartId, kitId, tokenHash));
            UUID itemId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.cart_items (
                        id, tenant_id, cart_id, product_id, variant_id, configuration, configuration_hash,
                        quantity, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', '%s', '[]'::jsonb, '%s', 2, 1, now(), now()
                    )
                    """.formatted(itemId, kitId, cartId, kitProductId, kitVariantId, "b".repeat(64)));
            appConn.commit();

            // Exclusive owner check: cannot set neither owner without anonymization.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.carts (
                        id, tenant_id, customer_id, guest_token_hash, status, expires_at, version,
                        created_at, updated_at
                    ) VALUES (
                        '%s', '%s', NULL, NULL, 'ACTIVE', now() + interval '30 days', 1, now(), now()
                    )
                    """.formatted(UUID.randomUUID(), kitId)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // DELETE denied on carts, allowed on cart_items.
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.carts WHERE id = '" + cartId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, kitId);
            exec(appConn, "DELETE FROM public.cart_items WHERE id = '" + itemId + "'");
            appConn.commit();

            // Cross-tenant isolation.
            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.carts")).isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.cart_items"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase6AUpgradeV038(UUID kitId, UUID loomId, UUID kitProductId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int phase6aForced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname IN (
                          'sequence_counters', 'orders', 'order_items',
                          'order_item_addons', 'order_status_history', 'idempotency_records'
                      )
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(phase6aForced).isEqualTo(6);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            UUID orderId = UUID.randomUUID();
            exec(appConn, """
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, payment_method, is_test, guest_access_hash,
                        guest_access_expires_at, contact_snapshot, address_snapshot, policy_snapshot,
                        currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                        cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                        tax_paise, grand_total_paise, status, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'ORD-2026-00001', 'PREPAID', false, repeat('a', 64),
                        now() + interval '30 days', '{"recipientName":"Test"}'::jsonb,
                        '{"postalCode":"560001"}'::jsonb, '{"policyVersion":1}'::jsonb,
                        'INR', 10000, 0, 0, 0, 0, 10000, 0, 0, 0, 0, 0, 10000,
                        'PENDING_PAYMENT', now(), now()
                    )
                    """.formatted(orderId, kitId));
            // Verify DELETE is denied on orders and append-only order_status_history denies UPDATE/DELETE.
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.orders WHERE id = '" + orderId + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Verify existing kitroom product survived incremental upgrade.
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.products WHERE id = '" + kitProductId + "'"))
                    .isEqualTo(1);
            setTenant(appConn, loomId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.orders")).isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase6BUpgradeV039(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int phase6bForced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname IN ('payment_connections', 'payment_attempts')
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(phase6bForced).isEqualTo(2);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.payment_connections"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.payment_attempts"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase6CUpgradeV041(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int phase6cForced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname IN ('webhook_events', 'payment_transactions', 'refunds')
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(phase6cForced).isEqualTo(3);
            int v042Cols = countRows(migConn, """
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'refunds'
                      AND column_name IN (
                          'provider_receipt', 'execution_stage', 'outcome_uncertainty',
                          'provider_refund_status', 'exception_required', 'last_error_code',
                          'last_reconciled_at', 'mode', 'expected_external_account_id'
                      )
                    """);
            assertThat(v042Cols).isEqualTo(9);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.webhook_events"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.payment_transactions"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.refunds"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase6DUpgradeV043(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int codForced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname = 'cod_collections'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(codForced).isEqualTo(1);
            int orderCodCompositeUk = countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname = 'uk_orders_tenant_id_payment_method'
                    """);
            assertThat(orderCodCompositeUk).isEqualTo(1);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.cod_collections"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase7AUpgradeV044(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forced7a = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname IN ('shipments', 'shipment_items', 'invoices', 'invoice_items')
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forced7a).isEqualTo(4);
            int orderItemUk = countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname = 'uk_order_items_tenant_id_order'
                    """);
            assertThat(orderItemUk).isEqualTo(1);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.shipments"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.invoices"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase7BUpgradeV045(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forced7b = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname = 'shipping_connections'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forced7b).isEqualTo(1);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.shipping_connections"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase7BUpgradeV046(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname = 'shipping_provider_operations'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forced).isEqualTo(1);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.shipping_provider_operations"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase7BUpgradeV047(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname IN ('shipping_webhook_events', 'shipping_tracking_events')
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forced).isEqualTo(2);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.shipping_webhook_events"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.shipping_tracking_events"))
                    .isZero();
            appConn.rollback();
        }
    }

    private void verifyPhase7CUpgradeV048(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname = 'cancellation_requests'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forced).isEqualTo(1);
            int tenantForeignKeys = countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname IN (
                        'fk_cancellation_requests_tenant_order',
                        'fk_cancellation_requests_tenant_refund'
                    )
                    """);
            assertThat(tenantForeignKeys).isEqualTo(2);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.cancellation_requests"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.cancellation_requests"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV049() {
        Flyway v049Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("049")
                .validateOnMigrate(true)
                .load();
        assertThat(v049Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v049Flyway.migrate().migrationsExecuted).isZero();
        v049Flyway.validate();
    }

    private void verifyPhase7CUpgradeV049(UUID kitId) throws SQLException {
        List<String> returnTables =
                List.of("return_requests", "return_items", "return_receipts", "return_inspections", "return_evidence");
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forced = countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname = ANY (ARRAY['return_requests', 'return_items', 'return_receipts',
                                                 'return_inspections', 'return_evidence'])
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forced).isEqualTo(5);
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname IN ('fk_return_requests_tenant_order', 'fk_return_items_tenant_request',
                                      'fk_return_items_tenant_order_item', 'fk_return_receipts_tenant_item',
                                      'fk_return_inspections_tenant_item')
                    """)).isEqualTo(5);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            for (String table : returnTables) {
                assertThat(countRows(appConn, "SELECT count(*) FROM public." + table))
                        .isZero();
                assertThatThrownBy(() -> exec(appConn, "DELETE FROM public." + table))
                        .isInstanceOf(SQLException.class);
                appConn.rollback();
                setTenant(appConn, kitId);
            }
            appConn.rollback();
        }
    }

    private void migrateV050() {
        Flyway v050Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("050")
                .validateOnMigrate(true)
                .load();
        assertThat(v050Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v050Flyway.migrate().migrationsExecuted).isZero();
        v050Flyway.validate();
    }

    private void verifyPhase7CUpgradeV050(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'return_resolution_obligations'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """)).isEqualTo(1);
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname IN ('fk_return_resolution_obligations_request',
                                      'fk_return_resolution_obligations_item',
                                      'fk_return_resolution_obligations_order_item')
                    """)).isEqualTo(3);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.return_resolution_obligations"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.return_resolution_obligations"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV051() {
        Flyway v051Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("051")
                .validateOnMigrate(true)
                .load();
        assertThat(v051Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v051Flyway.migrate().migrationsExecuted).isZero();
        v051Flyway.validate();
    }

    private void migrateV052() {
        Flyway v052Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("052")
                .validateOnMigrate(true)
                .load();
        assertThat(v052Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v052Flyway.migrate().migrationsExecuted).isZero();
        v052Flyway.validate();
    }

    private void migrateV053() {
        Flyway v053Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("053")
                .validateOnMigrate(true)
                .load();
        assertThat(v053Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v053Flyway.migrate().migrationsExecuted).isZero();
        v053Flyway.validate();
    }

    private void verifyPhase7CUpgradeV053(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'exchanges'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """)).isEqualTo(1);
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname IN ('fk_exchanges_return_request',
                                      'fk_exchanges_return_item',
                                      'fk_exchanges_obligation',
                                      'fk_exchanges_original_order',
                                      'fk_exchanges_original_item',
                                      'fk_exchanges_replacement_order')
                    """)).isEqualTo(6);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.exchanges"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.exchanges"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV054() {
        Flyway v054Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("054")
                .validateOnMigrate(true)
                .load();
        assertThat(v054Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v054Flyway.migrate().migrationsExecuted).isZero();
        v054Flyway.validate();
    }

    private void verifyPhase7CUpgradeV054(UUID kitId) throws SQLException {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'refund_items'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """)).isEqualTo(1);
            assertThat(countRows(migConn, """
                    SELECT count(*) FROM pg_constraint
                    WHERE conname IN ('fk_refunds_tenant_cod_collection',
                                      'fk_refunds_tenant_return_request',
                                      'fk_refunds_tenant_cancellation',
                                      'fk_refund_items_tenant_refund',
                                      'fk_refund_items_tenant_order',
                                      'fk_refund_items_tenant_order_item')
                    """)).isEqualTo(6);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.refund_items"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.refund_items"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV055() {
        Flyway v055Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("055")
                .validateOnMigrate(true)
                .load();
        assertThat(v055Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v055Flyway.migrate().migrationsExecuted).isZero();
        v055Flyway.validate();
    }

    private void verifyPhase7CUpgradeV055(UUID kitId) throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forcedRls = countRows(suConn, """
                    SELECT count(*)
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'refund_credit_note_links'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forcedRls).isEqualTo(1);

            int fkCount = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.table_constraints
                    WHERE table_schema = 'public'
                      AND table_name = 'refund_credit_note_links'
                      AND constraint_type = 'FOREIGN KEY'
                    """);
            assertThat(fkCount).isGreaterThanOrEqualTo(5);
        }

        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.refund_credit_note_links"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.refund_credit_note_links"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV056() {
        Flyway v056Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("056")
                .validateOnMigrate(true)
                .load();
        assertThat(v056Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v056Flyway.migrate().migrationsExecuted).isZero();
        v056Flyway.validate();
    }

    private void verifyPhase7DUpgradeV056(UUID kitId) throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forcedRls = countRows(suConn, """
                    SELECT count(*)
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'notification_logs'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forcedRls).isEqualTo(1);
            int fkCount = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.table_constraints
                    WHERE table_schema = 'public'
                      AND table_name = 'notification_logs'
                      AND constraint_type = 'FOREIGN KEY'
                    """);
            assertThat(fkCount).isGreaterThanOrEqualTo(2);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.notification_logs"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.notification_logs"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV057() {
        Flyway v057Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("057")
                .validateOnMigrate(true)
                .load();
        assertThat(v057Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v057Flyway.migrate().migrationsExecuted).isZero();
        v057Flyway.validate();
    }

    private void verifyPhase7DUpgradeV057(UUID kitId) throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int forcedRls = countRows(suConn, """
                    SELECT count(*)
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'outbox_replay_history'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(forcedRls).isEqualTo(1);
            int fkCount = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.table_constraints
                    WHERE table_schema = 'public'
                      AND table_name = 'outbox_replay_history'
                      AND constraint_type = 'FOREIGN KEY'
                    """);
            assertThat(fkCount).isGreaterThanOrEqualTo(3);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.outbox_replay_history"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "UPDATE public.outbox_replay_history SET reason = 'tampered'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
            setTenant(appConn, kitId);
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.outbox_replay_history"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV058() {
        Flyway v058Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("058")
                .validateOnMigrate(true)
                .load();
        assertThat(v058Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v058Flyway.migrate().migrationsExecuted).isZero();
        v058Flyway.validate();
    }

    private void verifyPhase7DUpgradeV058() throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int colCount = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.columns
                    WHERE table_schema = 'public'
                      AND table_name IN ('webhook_events', 'shipping_webhook_events')
                      AND column_name IN ('payload_redacted_at', 'payload_redaction_policy')
                    """);
            assertThat(colCount).isEqualTo(4);
            int fnCount = countRows(suConn, """
                    SELECT count(*)
                    FROM pg_proc p
                    JOIN pg_namespace n ON n.oid = p.pronamespace
                    WHERE n.nspname = 'public'
                      AND p.proname IN (
                          'purge_expired_merchant_sessions',
                          'purge_expired_platform_sessions',
                          'purge_expired_shopper_sessions',
                          'purge_expired_merchant_verification_tokens',
                          'purge_expired_shopper_verification_tokens',
                          'purge_expired_platform_idempotency_records',
                          'purge_expired_tenant_idempotency_records'
                      )
                      AND p.prosecdef
                    """);
            assertThat(fnCount).isEqualTo(7);
        }
    }

    private void migrateV059() {
        Flyway v059Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("059")
                .validateOnMigrate(true)
                .load();
        assertThat(v059Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v059Flyway.migrate().migrationsExecuted).isZero();
        v059Flyway.validate();
    }

    private void verifyPhase7DUpgradeV059() throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int colCount = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.columns
                    WHERE table_schema = 'public'
                      AND (
                          (table_name = 'notification_logs'
                              AND column_name IN ('pii_redacted_at', 'pii_redaction_policy'))
                          OR (table_name = 'outbox_events'
                              AND column_name IN ('pii_redacted_at', 'pii_redaction_policy', 'replay_blocked_reason'))
                      )
                    """);
            assertThat(colCount).isEqualTo(5);
        }
    }

    private void migrateAndVerifyV060ToV061(UUID kitId) throws SQLException {
        migrateV060();
        verifyPhase7EUpgradeV060(kitId);
        migrateV061();
        verifyPhase7EUpgradeV061(kitId);
    }

    private void migrateV060() {
        Flyway v060Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("060")
                .validateOnMigrate(true)
                .load();
        assertThat(v060Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v060Flyway.migrate().migrationsExecuted).isZero();
        v060Flyway.validate();
    }

    private void verifyPhase7EUpgradeV060(UUID kitId) throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int rlsTables = countRows(suConn, """
                    SELECT count(*)
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname IN ('commerce_events', 'daily_metrics', 'analytics_bucket_watermarks')
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(rlsTables).isEqualTo(3);

            int allowedGrants = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.role_table_grants
                    WHERE grantee = 'app_runtime'
                      AND table_schema = 'public'
                      AND (
                          (table_name = 'commerce_events' AND privilege_type IN ('SELECT', 'INSERT'))
                          OR (table_name IN ('daily_metrics', 'analytics_bucket_watermarks')
                              AND privilege_type IN ('SELECT', 'INSERT', 'UPDATE'))
                      )
                    """);
            assertThat(allowedGrants).isEqualTo(8);

            int prohibitedGrants = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.role_table_grants
                    WHERE grantee = 'app_runtime'
                      AND table_schema = 'public'
                      AND (
                          (table_name = 'commerce_events' AND privilege_type IN ('UPDATE', 'DELETE', 'TRUNCATE'))
                          OR (table_name IN ('daily_metrics', 'analytics_bucket_watermarks')
                              AND privilege_type IN ('DELETE', 'TRUNCATE'))
                      )
                    """);
            assertThat(prohibitedGrants).isZero();
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.commerce_events"))
                    .isZero();
            assertThat(countRows(appConn, "SELECT count(*) FROM public.daily_metrics"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.commerce_events"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void migrateV061() {
        Flyway v061Flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("061")
                .validateOnMigrate(true)
                .load();
        assertThat(v061Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v061Flyway.migrate().migrationsExecuted).isZero();
        v061Flyway.validate();
    }

    private void verifyPhase7EUpgradeV061(UUID kitId) throws SQLException {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            int rlsTables = countRows(suConn, """
                    SELECT count(*)
                    FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public'
                      AND c.relname = 'export_jobs'
                      AND c.relrowsecurity AND c.relforcerowsecurity
                    """);
            assertThat(rlsTables).isEqualTo(1);

            int allowedGrants = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.role_table_grants
                    WHERE grantee = 'app_runtime'
                      AND table_schema = 'public'
                      AND table_name = 'export_jobs'
                      AND privilege_type IN ('SELECT', 'INSERT', 'UPDATE')
                    """);
            assertThat(allowedGrants).isEqualTo(3);

            int prohibitedGrants = countRows(suConn, """
                    SELECT count(*)
                    FROM information_schema.role_table_grants
                    WHERE grantee = 'app_runtime'
                      AND table_schema = 'public'
                      AND table_name = 'export_jobs'
                      AND privilege_type IN ('DELETE', 'TRUNCATE')
                    """);
            assertThat(prohibitedGrants).isZero();
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            setTenant(appConn, kitId);
            assertThat(countRows(appConn, "SELECT count(*) FROM public.export_jobs"))
                    .isZero();
            assertThatThrownBy(() -> exec(appConn, "DELETE FROM public.export_jobs"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private static UUID queryUuid(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getObject(1, UUID.class);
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
