package com.commerceos.orders;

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
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class OrderSchemaAndRlsIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6A_4mK9xP";
    private static final String MIGRATION_PW = "TestMig6A_7qL2vN";
    private static final String RUNTIME_PW = "TestApp6A_9tR5wB";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID TENANT_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID PROD_A = UUID.fromString("11111111-aaaa-1111-aaaa-111111111111");
    private static final UUID VAR_A = UUID.fromString("22222222-aaaa-2222-aaaa-222222222222");
    private static final UUID CUST_B = UUID.fromString("33333333-bbbb-3333-bbbb-333333333333");

    @BeforeAll
    static void migrateSchemaAndSeedFixtures() throws SQLException {
        Flyway flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("038")
                .cleanDisabled(true)
                .validateOnMigrate(true)
                .load();
        MigrateResult initial = flyway.migrate();
        assertThat(initial.migrationsExecuted).isEqualTo(38);
        assertThat(initial.targetSchemaVersion).isEqualTo("038");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();

        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            migConn.setAutoCommit(false);
            exec(migConn, """
                    INSERT INTO public.tenants (
                        id, slug, name, status, storefront_published, timezone,
                        currency, provision_key, created_at, updated_at
                    ) VALUES
                        ('%s', 'store-a', 'Store A', 'ACTIVE', true, 'Asia/Kolkata', 'INR', 'prov-a', now(), now()),
                        ('%s', 'store-b', 'Store B', 'ACTIVE', true, 'Asia/Kolkata', 'INR', 'prov-b', now(), now())
                    """.formatted(TENANT_A, TENANT_B));
            setTenant(migConn, TENANT_A);
            exec(migConn, """
                    INSERT INTO public.products (
                        id, tenant_id, title, slug, status, cod_allowed, published_at, version, created_at, updated_at
                    ) VALUES ('%s', '%s', 'Home Shirt', 'home-shirt', 'PUBLISHED', true, now(), 1, now(), now())
                    """.formatted(PROD_A, TENANT_A));
            exec(migConn, """
                    INSERT INTO public.product_variants (
                        id, tenant_id, product_id, sku, option_signature, price_paise, currency,
                        active, weight_g, dimensions, version, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', '%s', 'SKU-A1', 'SIZE:M', 99900, 'INR', true, 250, NULL, 1, now(), now()
                    )
                    """.formatted(VAR_A, TENANT_A, PROD_A));
            setTenant(migConn, TENANT_B);
            exec(migConn, """
                    INSERT INTO public.customers (
                        id, tenant_id, normalized_email, display_name, status, marketing_consent,
                        version, created_at, updated_at
                    ) VALUES ('%s', '%s', 'buyer@b.example', 'Buyer B', 'ACTIVE', false, 1, now(), now())
                    """.formatted(CUST_B, TENANT_B));
            migConn.commit();
        }
    }

    @Test
    void v038EnforcesForceRlsAndLeastPrivilegeGrants() throws Exception {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            assertThat(count(
                            migConn,
                            "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                    + "WHERE n.nspname = 'public' AND c.relkind = 'r' "
                                    + "AND c.relrowsecurity AND c.relforcerowsecurity"))
                    .isEqualTo(50);

            for (String tbl : new String[] {
                "public.sequence_counters",
                "public.orders",
                "public.order_items",
                "public.order_item_addons",
                "public.idempotency_records"
            }) {
                assertThat(hasPrivilege(migConn, tbl, "SELECT")).isTrue();
                assertThat(hasPrivilege(migConn, tbl, "INSERT")).isTrue();
                assertThat(hasPrivilege(migConn, tbl, "UPDATE")).isTrue();
                assertThat(hasPrivilege(migConn, tbl, "DELETE")).isFalse();
            }
            assertThat(hasPrivilege(migConn, "public.order_status_history", "SELECT"))
                    .isTrue();
            assertThat(hasPrivilege(migConn, "public.order_status_history", "INSERT"))
                    .isTrue();
            assertThat(hasPrivilege(migConn, "public.order_status_history", "UPDATE"))
                    .isFalse();
            assertThat(hasPrivilege(migConn, "public.order_status_history", "DELETE"))
                    .isFalse();
        }
    }

    @Test
    void v038EnforcesRlsIsolationCrossTenantFksAndUniqueness() throws Exception {
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            appConn.setAutoCommit(false);

            // Missing tenant context returns 0 rows.
            assertThat(count(appConn, "SELECT count(*) FROM public.orders")).isZero();
            appConn.rollback();

            // Tenant A order + item + history + idempotency succeed.
            setTenant(appConn, TENANT_A);
            UUID orderId = UUID.randomUUID();
            UUID itemId = UUID.randomUUID();
            UUID quoteIdA = UUID.randomUUID();
            UUID cartIdA = UUID.randomUUID();

            exec(appConn, """
                    INSERT INTO public.carts (
                        id, tenant_id, guest_token_hash, status, expires_at, version, created_at, updated_at
                    ) VALUES ('%s', '%s', repeat('c', 64), 'ACTIVE', now() + interval '1 day', 1, now(), now())
                    """.formatted(cartIdA, TENANT_A));
            exec(appConn, """
                    INSERT INTO public.checkout_quotes (
                        id, tenant_id, cart_id, cart_version, guest_cart_token_hash, currency,
                        components, cod_fee_paise, grand_total_paise, address_snapshot, policy_version,
                        expires_at, quote_hash, status, created_at
                    ) VALUES (
                        '%s', '%s', '%s', 1, repeat('c', 64), 'INR',
                        '{"v":1}'::jsonb, 0, 99900, '{"postalCode":"560001"}'::jsonb, 1,
                        now() + interval '10 minutes', repeat('d', 64), 'ACTIVE', now()
                    )
                    """.formatted(quoteIdA, TENANT_A, cartIdA));
            exec(appConn, """
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, quote_id, cart_id, payment_method, is_test,
                        guest_access_hash, guest_access_expires_at, contact_snapshot, address_snapshot,
                        policy_snapshot, currency, subtotal_paise, discount_paise, shipping_paise,
                        shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise, sgst_paise,
                        utgst_paise, igst_paise, tax_paise, grand_total_paise, status, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'ORD-2026-00001', '%s', '%s', 'PREPAID', false,
                        repeat('e', 64), now() + interval '30 days', '{"phone":"9876543210"}'::jsonb,
                        '{"postalCode":"560001"}'::jsonb, '{"policyVersion":1}'::jsonb, 'INR',
                        99900, 0, 0, 0, 0, 99900, 0, 0, 0, 0, 0, 99900, 'PENDING_PAYMENT', now(), now()
                    )
                    """.formatted(orderId, TENANT_A, quoteIdA, cartIdA));
            exec(appConn, """
                    INSERT INTO public.order_items (
                        id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                        product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                        options_snapshot, tax_class, gst_rate_bps, cod_allowed_snapshot, ordered_qty,
                        unit_price_paise, addon_unit_total_paise, configured_unit_price_paise, addon_total_paise,
                        line_subtotal_paise, discount_paise, taxable_paise, line_total_paise, created_at
                    ) VALUES (
                        '%s', '%s', '%s', '%s', '%s', 'line-1',
                        'home-shirt', 'SKU-A1', 'Home Shirt', 'SIZE:M',
                        '{"size":"M"}'::jsonb, 'STANDARD', 0, true, 1,
                        99900, 0, 99900, 0, 99900, 0, 99900, 99900, now()
                    )
                    """.formatted(itemId, TENANT_A, orderId, PROD_A, VAR_A));
            exec(appConn, """
                    INSERT INTO public.order_status_history (
                        id, tenant_id, order_id, prior_status, new_status, actor, actor_type, reason, occurred_at
                    ) VALUES (
                        '%s', '%s', '%s', NULL, 'PENDING_PAYMENT', 'guest', 'SHOPPER', 'Order placed', now()
                    )
                    """.formatted(UUID.randomUUID(), TENANT_A, orderId));
            appConn.commit();

            // Duplicate quote_id or duplicate display_number in same tenant fails.
            setTenant(appConn, TENANT_A);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, quote_id, payment_method,
                        guest_access_hash, guest_access_expires_at, contact_snapshot, address_snapshot,
                        policy_snapshot, currency, subtotal_paise, taxable_paise, tax_paise, grand_total_paise,
                        status, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'ORD-2026-00002', '%s', 'PREPAID',
                        repeat('f', 64), now() + interval '30 days', '{}'::jsonb, '{}'::jsonb, '{}'::jsonb,
                        'INR', 1000, 1000, 0, 1000, 'PENDING_PAYMENT', now(), now()
                    )
                    """.formatted(UUID.randomUUID(), TENANT_A, quoteIdA)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Cross-tenant FK rejected (Tenant A order referencing Tenant B customer).
            setTenant(appConn, TENANT_A);
            assertThatThrownBy(() -> exec(appConn, """
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, customer_id, payment_method,
                        contact_snapshot, address_snapshot, policy_snapshot, currency,
                        subtotal_paise, taxable_paise, tax_paise, grand_total_paise,
                        status, created_at, updated_at
                    ) VALUES (
                        '%s', '%s', 'ORD-2026-00003', '%s', 'PREPAID',
                        '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, 'INR',
                        1000, 1000, 0, 1000, 'PENDING_PAYMENT', now(), now()
                    )
                    """.formatted(UUID.randomUUID(), TENANT_A, CUST_B)))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            // Append-only history denies UPDATE; tenant B cannot see tenant A orders.
            setTenant(appConn, TENANT_A);
            assertThatThrownBy(() -> exec(
                            appConn,
                            "UPDATE public.order_status_history SET reason = 'tampered' WHERE order_id = '" + orderId
                                    + "'"))
                    .isInstanceOf(SQLException.class);
            appConn.rollback();

            setTenant(appConn, TENANT_B);
            assertThat(count(appConn, "SELECT count(*) FROM public.orders")).isZero();
            assertThat(count(appConn, "SELECT count(*) FROM public.order_items"))
                    .isZero();
            assertThat(count(appConn, "SELECT count(*) FROM public.order_status_history"))
                    .isZero();
            appConn.rollback();
        }
    }

    private static boolean hasPrivilege(Connection conn, String table, String priv) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT has_table_privilege('app_runtime', ?, ?)")) {
            ps.setString(1, table);
            ps.setString(2, priv);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBoolean(1);
            }
        }
    }

    private static void setTenant(Connection conn, UUID tenantId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            ps.setString(1, tenantId.toString());
            ps.execute();
        }
    }

    private static int count(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }
}
