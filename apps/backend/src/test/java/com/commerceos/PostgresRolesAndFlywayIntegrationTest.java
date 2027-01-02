package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PostgresRolesAndFlywayIntegrationTest {

    private static final String BOOTSTRAP_USER = "commerceos_admin";
    private static final String BOOTSTRAP_PW = "TestBootPw_3cM8qL1x";
    private static final String MIGRATION_USER = "migration_owner";
    private static final String MIGRATION_PW = "TestMigPw_5vB9pN2z";
    private static final String RUNTIME_USER = "app_runtime";
    private static final String RUNTIME_PW = "TestAppPw_8hK4wD7y";
    private static final String LOOKUP_USER = "rls_lookup_owner";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.15-alpine")
            .withDatabaseName("commerceos")
            .withUsername(BOOTSTRAP_USER)
            .withPassword(BOOTSTRAP_PW)
            .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
            .withEnv("COMMERCEOS_MIGRATION_USER", MIGRATION_USER)
            .withEnv("COMMERCEOS_MIGRATION_PASSWORD", MIGRATION_PW)
            .withEnv("COMMERCEOS_RUNTIME_USER", RUNTIME_USER)
            .withEnv("COMMERCEOS_RUNTIME_PASSWORD", RUNTIME_PW)
            .withEnv("COMMERCEOS_LOOKUP_USER", LOOKUP_USER)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(CommerceOsApplicationTests.resolveBootstrapScript(), 0755),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh");

    @Test
    @Order(1)
    void freshBootstrapSeparatesRolesAndIsIdempotentWithoutRunningFlywayYet() throws Exception {
        try (Connection adminConn = connect(BOOTSTRAP_USER, BOOTSTRAP_PW)) {
            assertThat(tableExists(adminConn, "flyway_schema_history")).isFalse();

            RoleMetadata runtimeMeta = fetchRoleMetadata(adminConn, RUNTIME_USER);
            assertThat(runtimeMeta.rolSuper()).isFalse();
            assertThat(runtimeMeta.rolBypassRls()).isFalse();
            assertThat(runtimeMeta.rolCreateRole()).isFalse();
            assertThat(runtimeMeta.rolCreateDb()).isFalse();
            assertThat(runtimeMeta.rolReplication()).isFalse();
            assertThat(runtimeMeta.rolCanLogin()).isTrue();
            assertThat(runtimeMeta.rolInherit()).isFalse();

            RoleMetadata migrationMeta = fetchRoleMetadata(adminConn, MIGRATION_USER);
            assertThat(migrationMeta.rolSuper()).isFalse();
            assertThat(migrationMeta.rolBypassRls()).isFalse();
            assertThat(migrationMeta.rolCreateRole()).isFalse();
            assertThat(migrationMeta.rolCreateDb()).isFalse();
            assertThat(migrationMeta.rolReplication()).isFalse();
            assertThat(migrationMeta.rolCanLogin()).isTrue();

            RoleMetadata lookupMeta = fetchRoleMetadata(adminConn, LOOKUP_USER);
            assertThat(lookupMeta.rolSuper()).isFalse();
            assertThat(lookupMeta.rolBypassRls()).isFalse();
            assertThat(lookupMeta.rolCreateRole()).isFalse();
            assertThat(lookupMeta.rolCreateDb()).isFalse();
            assertThat(lookupMeta.rolReplication()).isFalse();
            assertThat(lookupMeta.rolCanLogin()).isFalse();

            String publicOwner = queryString(
                    adminConn,
                    "SELECT r.rolname FROM pg_namespace n JOIN pg_roles r ON r.oid = n.nspowner WHERE n.nspname = 'public'");
            assertThat(publicOwner).isEqualTo(MIGRATION_USER);

            assertThat(queryBoolean(adminConn, "SELECT has_schema_privilege('public', 'public', 'CREATE')"))
                    .isFalse();
            assertThat(queryBoolean(adminConn, "SELECT has_schema_privilege('public', 'public', 'USAGE')"))
                    .isFalse();
            assertThat(queryBoolean(adminConn, "SELECT has_database_privilege('public', current_database(), 'TEMP')"))
                    .isFalse();
            assertThat(queryBoolean(
                            adminConn, "SELECT has_database_privilege('app_runtime', current_database(), 'TEMP')"))
                    .isFalse();
        }

        // Direct login as NOLOGIN rls_lookup_owner must fail.
        assertThatThrownBy(() -> connect(LOOKUP_USER, "any-password")).isInstanceOf(SQLException.class);

        // Re-running bootstrap script directly must remain idempotent.
        ExecResult rerun = POSTGRES.execInContainer(
                "sh",
                "-c",
                "POSTGRES_USER=" + BOOTSTRAP_USER
                        + " POSTGRES_DB=commerceos /docker-entrypoint-initdb.d/01-init-roles.sh");
        assertThat(rerun.getExitCode())
                .as("bootstrap rerun stderr: %s", rerun.getStderr())
                .isZero();
    }

    @Test
    @Order(2)
    void flywayFoundationAndV002UpgradesApplyCleanlyAsMigrationOwnerAndRepeatIdempotently() throws Exception {
        Flyway v001Only = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("001")
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .validateOnMigrate(true)
                .load();

        MigrateResult v001Run = v001Only.migrate();
        assertThat(v001Run.migrationsExecuted).isEqualTo(1);
        assertThat(v001Run.targetSchemaVersion).isEqualTo("001");
        v001Only.validate();
        assertThat(v001Only.info().applied()).hasSize(1);
        assertThat(v001Only.info().applied()[0].getScript()).isEqualTo("V001__foundation.sql");

        Flyway v002Migrate = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .target("002")
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .validateOnMigrate(true)
                .load();

        MigrateResult v002Run = v002Migrate.migrate();
        assertThat(v002Run.migrationsExecuted).isEqualTo(1);
        assertThat(v002Run.targetSchemaVersion).isEqualTo("002");
        v002Migrate.validate();

        Flyway fullMigrate = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .validateOnMigrate(true)
                .load();

        MigrateResult upgradeRun = fullMigrate.migrate();
        assertThat(upgradeRun.migrationsExecuted).isEqualTo(69);
        assertThat(upgradeRun.targetSchemaVersion).isEqualTo("071");

        fullMigrate.validate();

        MigrateResult repeatRun = fullMigrate.migrate();
        assertThat(repeatRun.migrationsExecuted).isZero();
        assertThat(fullMigrate.info().applied()).hasSize(71);
        assertThat(fullMigrate.info().applied()[0].getScript()).isEqualTo("V001__foundation.sql");
        assertThat(fullMigrate.info().applied()[1].getScript()).isEqualTo("V002__shared_audit_outbox.sql");
        assertThat(fullMigrate.info().applied()[2].getScript()).isEqualTo("V003__identity_auth.sql");
        assertThat(fullMigrate.info().applied()[3].getScript())
                .isEqualTo("V004__remove_platform_verification_tokens.sql");
        assertThat(fullMigrate.info().applied()[4].getScript()).isEqualTo("V005__tenancy_registry_domains.sql");
        assertThat(fullMigrate.info().applied()[5].getScript()).isEqualTo("V006__plans_entitlements_seed.sql");
        assertThat(fullMigrate.info().applied()[6].getScript()).isEqualTo("V007__tenant_fks_and_force_rls.sql");
        assertThat(fullMigrate.info().applied()[7].getScript()).isEqualTo("V008__rls_lookup_functions.sql");
        assertThat(fullMigrate.info().applied()[8].getScript())
                .isEqualTo("V009__rbac_memberships_invitations_grants.sql");
        assertThat(fullMigrate.info().applied()[9].getScript()).isEqualTo("V010__rbac_security_definer_lookups.sql");
        assertThat(fullMigrate.info().applied()[10].getScript())
                .isEqualTo("V011__audit_support_grant_composite_fk.sql");
        assertThat(fullMigrate.info().applied()[11].getScript()).isEqualTo("V012__catalog_size_guides.sql");
        assertThat(fullMigrate.info().applied()[12].getScript()).isEqualTo("V013__catalog_products.sql");
        assertThat(fullMigrate.info().applied()[13].getScript()).isEqualTo("V014__catalog_attributes.sql");
        assertThat(fullMigrate.info().applied()[14].getScript()).isEqualTo("V015__catalog_variants.sql");
        assertThat(fullMigrate.info().applied()[15].getScript()).isEqualTo("V016__catalog_product_images.sql");
        assertThat(fullMigrate.info().applied()[16].getScript()).isEqualTo("V017__catalog_product_attributes.sql");
        assertThat(fullMigrate.info().applied()[17].getScript()).isEqualTo("V018__catalog_categories.sql");
        assertThat(fullMigrate.info().applied()[18].getScript()).isEqualTo("V019__catalog_collections.sql");
        assertThat(fullMigrate.info().applied()[19].getScript()).isEqualTo("V020__catalog_search_and_trgm.sql");
        assertThat(fullMigrate.info().applied()[20].getScript()).isEqualTo("V021__storefront_themes_and_pages.sql");
        assertThat(fullMigrate.info().applied()[21].getScript()).isEqualTo("V022__catalog_addon_definitions.sql");
        assertThat(fullMigrate.info().applied()[22].getScript()).isEqualTo("V023__catalog_product_addons.sql");
        assertThat(fullMigrate.info().applied()[23].getScript()).isEqualTo("V024__inventory_stock_locations.sql");
        assertThat(fullMigrate.info().applied()[24].getScript()).isEqualTo("V025__inventory_items.sql");
        assertThat(fullMigrate.info().applied()[25].getScript()).isEqualTo("V026__inventory_stock_movements.sql");
        assertThat(fullMigrate.info().applied()[26].getScript()).isEqualTo("V027__inventory_stock_reservations.sql");
        assertThat(fullMigrate.info().applied()[27].getScript())
                .isEqualTo("V028__inventory_adjustments_and_low_stock_alerts.sql");
        assertThat(fullMigrate.info().applied()[28].getScript()).isEqualTo("V029__customers_profiles.sql");
        assertThat(fullMigrate.info().applied()[29].getScript()).isEqualTo("V030__customers_addresses.sql");
        assertThat(fullMigrate.info().applied()[30].getScript()).isEqualTo("V031__customers_privacy_requests.sql");
        assertThat(fullMigrate.info().applied()[31].getScript())
                .isEqualTo("V032__pricing_tax_rules_and_gst_settings.sql");
        assertThat(fullMigrate.info().applied()[32].getScript()).isEqualTo("V033__coupons_and_promotion_rules.sql");
        assertThat(fullMigrate.info().applied()[33].getScript()).isEqualTo("V034__coupon_counters_and_redemptions.sql");
        assertThat(fullMigrate.info().applied()[34].getScript()).isEqualTo("V035__checkout_carts_and_cart_items.sql");
        assertThat(fullMigrate.info().applied()[35].getScript())
                .isEqualTo("V036__shipping_zones_and_checkout_quotes.sql");
        assertThat(fullMigrate.info().applied()[36].getScript()).isEqualTo("V037__tenant_cod_enabled.sql");
        assertThat(fullMigrate.info().applied()[37].getScript()).isEqualTo("V038__orders_and_atomic_checkout.sql");
        assertThat(fullMigrate.info().applied()[38].getScript())
                .isEqualTo("V039__payment_connections_and_attempts.sql");
        assertThat(fullMigrate.info().applied()[39].getScript())
                .isEqualTo("V040__payment_webhooks_and_secret_rotation.sql");
        assertThat(fullMigrate.info().applied()[40].getScript())
                .isEqualTo("V041__payment_transactions_and_refund_obligations.sql");
        assertThat(fullMigrate.info().applied()[42].getScript()).isEqualTo("V043__cod_collections.sql");
        assertThat(fullMigrate.info().applied()[43].getScript())
                .isEqualTo("V044__fulfilment_shipments_and_invoices.sql");
        assertThat(fullMigrate.info().applied()[44].getScript()).isEqualTo("V045__shipping_connections.sql");
        assertThat(fullMigrate.info().applied()[45].getScript())
                .isEqualTo("V046__shiprocket_operations_and_shipment_metadata.sql");
        assertThat(fullMigrate.info().applied()[46].getScript())
                .isEqualTo("V047__shipping_webhook_events_and_tracking.sql");
        assertThat(fullMigrate.info().applied()[47].getScript()).isEqualTo("V048__order_cancellation_requests.sql");
        assertThat(fullMigrate.info().applied()[48].getScript()).isEqualTo("V049__return_requests_and_inspection.sql");
        assertThat(fullMigrate.info().applied()[49].getScript()).isEqualTo("V050__return_resolution_obligations.sql");
        assertThat(fullMigrate.info().applied()[50].getScript()).isEqualTo("V051__return_evidence_upload_metadata.sql");
        assertThat(fullMigrate.info().applied()[51].getScript()).isEqualTo("V052__allow_rto_returned_quantity.sql");
        assertThat(fullMigrate.info().applied()[52].getScript())
                .isEqualTo("V053__exchanges_and_replacement_orders.sql");
        assertThat(fullMigrate.info().applied()[53].getScript())
                .isEqualTo("V054__refunds_extensions_and_refund_items.sql");
        assertThat(fullMigrate.info().applied()[54].getScript())
                .isEqualTo("V055__credit_notes_and_refund_reconciliation.sql");
        assertThat(fullMigrate.info().applied()[55].getScript()).isEqualTo("V056__notification_logs.sql");
        assertThat(fullMigrate.info().applied()[56].getScript()).isEqualTo("V057__outbox_replay_history.sql");
        assertThat(fullMigrate.info().applied()[57].getScript()).isEqualTo("V058__retention_workers.sql");
        assertThat(fullMigrate.info().applied()[58].getScript())
                .isEqualTo("V059__notification_outbox_pii_redaction.sql");
        assertThat(fullMigrate.info().applied()[59].getScript())
                .isEqualTo("V060__analytics_commerce_events_and_daily_metrics.sql");
        assertThat(fullMigrate.info().applied()[60].getScript()).isEqualTo("V061__merchant_export_jobs.sql");
        assertThat(fullMigrate.info().applied()[61].getScript()).isEqualTo("V062__self_service_merchant_signup.sql");
        assertThat(fullMigrate.info().applied()[62].getScript()).isEqualTo("V063__tenant_trial_subscriptions.sql");
        assertThat(fullMigrate.info().applied()[63].getScript())
                .isEqualTo("V064__storefront_theme_and_page_drafts.sql");
        assertThat(fullMigrate.info().applied()[64].getScript()).isEqualTo("V065__custom_domain_lifecycle.sql");
        assertThat(fullMigrate.info().applied()[65].getScript())
                .isEqualTo("V066__resolve_verified_domain_routing_enabled.sql");
        assertThat(fullMigrate.info().applied()[66].getScript()).isEqualTo("V067__subscription_billing_foundation.sql");
        assertThat(fullMigrate.info().applied()[67].getScript()).isEqualTo("V068__subscription_billing_operations.sql");
        assertThat(fullMigrate.info().applied()[68].getScript()).isEqualTo("V069__platform_webhook_events.sql");
        assertThat(fullMigrate.info().applied()[69].getScript())
                .isEqualTo("V070__saas_billing_invoices_mandates_and_recovery.sql");
        assertThat(fullMigrate.info().applied()[70].getScript()).isEqualTo("V071__usage_counters.sql");
        assertV069PlatformWebhookGrantsAndHistoryAcls();
    }

    private void assertV069PlatformWebhookGrantsAndHistoryAcls() throws Exception {
        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
            assertThat(queryBoolean(
                            migConn,
                            "SELECT has_table_privilege(?, 'public.platform_webhook_events', 'SELECT') "
                                    + "AND has_table_privilege(?, 'public.platform_webhook_events', 'INSERT') "
                                    + "AND has_table_privilege(?, 'public.platform_webhook_events', 'UPDATE') "
                                    + "AND NOT has_table_privilege(?, 'public.platform_webhook_events', 'DELETE') "
                                    + "AND NOT has_table_privilege(?, 'public.platform_webhook_events', 'TRUNCATE')",
                            RUNTIME_USER,
                            RUNTIME_USER,
                            RUNTIME_USER,
                            RUNTIME_USER,
                            RUNTIME_USER))
                    .isTrue();
            assertThat(queryBoolean(
                            migConn,
                            "SELECT has_function_privilege(?, 'public.resolve_subscription_by_external_id(text,text)', 'EXECUTE') "
                                    + "AND NOT has_function_privilege('public', 'public.resolve_subscription_by_external_id(text,text)', 'EXECUTE')",
                            RUNTIME_USER))
                    .isTrue();
            String historyOwner = queryString(
                    migConn,
                    "SELECT r.rolname FROM pg_class c JOIN pg_roles r ON r.oid = c.relowner WHERE c.relname = 'flyway_schema_history'");
            assertThat(historyOwner).isEqualTo(MIGRATION_USER);

            int lockedDefaultAcls = queryInt(
                    migConn,
                    "SELECT count(*) FROM pg_default_acl d JOIN pg_roles r ON r.oid = d.defaclrole WHERE r.rolname IN (?, 'rls_lookup_owner') AND d.defaclnamespace = 0 AND d.defaclobjtype IN ('f', 'T')",
                    MIGRATION_USER);
            assertThat(lockedDefaultAcls).isEqualTo(4);
        }
    }

    @Test
    @Order(3)
    void appRuntimeIsStrictlyConstrainedAndCannotEscalateOrModifySchema() throws Exception {
        try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
            assertThat(queryString(appConn, "SELECT current_user")).isEqualTo(RUNTIME_USER);

            assertSqlDenied(appConn, "CREATE TABLE public.illegal_runtime_table (id int)");
            assertSqlDenied(appConn, "CREATE TEMP TABLE illegal_temp_table (id int)");
            assertSqlDenied(appConn, "SELECT * FROM public.flyway_schema_history");
            assertSqlDenied(
                    appConn,
                    "INSERT INTO public.flyway_schema_history(installed_rank, version, description, type, script, installed_by, execution_time, success) VALUES (99, '99', 'hack', 'SQL', 'V99.sql', 'app_runtime', 1, true)");
            assertSqlDenied(appConn, "ALTER TABLE public.flyway_schema_history ADD COLUMN x int");
            assertSqlDenied(appConn, "DROP TABLE public.flyway_schema_history");
            assertSqlDenied(appConn, "SET ROLE " + MIGRATION_USER);
            assertSqlDenied(appConn, "SET ROLE " + LOOKUP_USER);
            assertSqlDenied(appConn, "SET ROLE " + BOOTSTRAP_USER);

            int memberCount = queryInt(
                    appConn,
                    "SELECT count(*) FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member WHERE r.rolname = ?",
                    RUNTIME_USER);
            assertThat(memberCount).isZero();
        }
    }

    @Test
    @Order(4)
    void disposableFixtureProvesDefaultPrivilegesDenyPublicAndRequireExplicitGrants() throws Exception {
        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW);
                Statement migStmt = migConn.createStatement()) {
            migStmt.execute("CREATE TABLE public.phase1b_disposable_probe (id int PRIMARY KEY, label text NOT NULL)");
            migStmt.execute("INSERT INTO public.phase1b_disposable_probe(id, label) VALUES (1, 'ok')");

            try {
                try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
                    // Default privileges must NOT automatically grant SELECT to app_runtime.
                    assertSqlDenied(appConn, "SELECT label FROM public.phase1b_disposable_probe WHERE id = 1");
                }

                migStmt.execute("GRANT SELECT ON public.phase1b_disposable_probe TO app_runtime");

                try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
                    String label =
                            queryString(appConn, "SELECT label FROM public.phase1b_disposable_probe WHERE id = 1");
                    assertThat(label).isEqualTo("ok");
                    assertSqlDenied(appConn, "INSERT INTO public.phase1b_disposable_probe(id, label) VALUES (2, 'no')");
                    assertSqlDenied(appConn, "ALTER TABLE public.phase1b_disposable_probe ADD COLUMN extra text");
                    assertSqlDenied(appConn, "DROP TABLE public.phase1b_disposable_probe");
                }

                // Prove future Phase 2B rls_lookup_owner SECURITY DEFINER workflow works via NOINHERIT SET LOCAL ROLE.
                runAsLookupOwnerInTx(
                        migConn,
                        migStmt,
                        "CREATE FUNCTION public.phase1b_disposable_fn() RETURNS text LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, public AS $$ SELECT 'probe'::text $$");

                String fnOwner = queryString(
                        migConn,
                        "SELECT r.rolname FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner WHERE p.proname = 'phase1b_disposable_fn'");
                assertThat(fnOwner).isEqualTo(LOOKUP_USER);

                assertThat(queryBoolean(
                                migConn,
                                "SELECT has_function_privilege('public', 'public.phase1b_disposable_fn()', 'EXECUTE')"))
                        .isFalse();
                try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
                    assertSqlDenied(appConn, "SELECT public.phase1b_disposable_fn()");
                }
                runAsLookupOwnerInTx(
                        migConn, migStmt, "GRANT EXECUTE ON FUNCTION public.phase1b_disposable_fn() TO app_runtime");
                try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
                    assertThat(queryString(appConn, "SELECT public.phase1b_disposable_fn()"))
                            .isEqualTo("probe");
                }
            } finally {
                runAsLookupOwnerInTx(migConn, migStmt, "DROP FUNCTION IF EXISTS public.phase1b_disposable_fn()");
                migStmt.execute("DROP TABLE IF EXISTS public.phase1b_disposable_probe");
            }
        }
    }

    @Test
    @Order(5)
    void v002AuditAndOutboxTablesEnforceAppendOnlyAuditAndLeastPrivilegeGrants() throws Exception {
        String[] v002Tables = {
            "public.audit_logs", "public.platform_audit_logs", "public.outbox_events", "public.platform_outbox_events"
        };
        String[] privileges = {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"};

        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
            for (String table : v002Tables) {
                for (String priv : privileges) {
                    assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                            .as("PUBLIC must not hold %s on %s", priv, table)
                            .isFalse();
                }
            }
        }

        try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW);
                Statement st = appConn.createStatement()) {
            // Seed a real tenant parent for FK + FORCE RLS least-privilege verification.
            st.execute(
                    "INSERT INTO public.tenants (id, slug, name, status, storefront_published, timezone, currency, provision_key, created_at, updated_at) "
                            + "VALUES ('22222222-2222-2222-2222-222222222222', 'probe-v002', 'Probe Store', 'ACTIVE', false, 'Asia/Kolkata', 'INR', 'probe-v002-key', now(), now())");

            // FORCE RLS must deny audit_logs / outbox_events inserts when app.tenant_id is not set in TX.
            assertSqlDenied(
                    appConn,
                    "INSERT INTO public.audit_logs (id, tenant_id, actor_id, actor_type, action, resource, result, safe_diff, occurred_at) "
                            + "VALUES ('11111111-1111-1111-1111-111111111119', '22222222-2222-2222-2222-222222222222', 'usr-1', 'MERCHANT_USER', 'TEST', 'res', 'SUCCESS', '{}'::jsonb, now())");

            // Bind transaction-local tenant context for tenant-scoped RLS writes & reads.
            appConn.setAutoCommit(false);
            try (Statement txSt = appConn.createStatement()) {
                txSt.execute("SELECT set_config('app.tenant_id', '22222222-2222-2222-2222-222222222222', true)");
                txSt.execute(
                        "INSERT INTO public.audit_logs (id, tenant_id, actor_id, actor_type, action, resource, result, safe_diff, occurred_at) "
                                + "VALUES ('11111111-1111-1111-1111-111111111111', '22222222-2222-2222-2222-222222222222', 'usr-1', 'MERCHANT_USER', 'TEST', 'res', 'SUCCESS', '{}'::jsonb, now())");
                assertThat(queryInt(appConn, "SELECT count(*) FROM public.audit_logs WHERE actor_id = ?", "usr-1"))
                        .isEqualTo(1);
                txSt.execute(
                        "INSERT INTO public.outbox_events (id, tenant_id, event_id, aggregate_type, aggregate_id, type, safe_payload, created_at, available_at, state) "
                                + "VALUES ('33333333-3333-3333-3333-333333333331', '22222222-2222-2222-2222-222222222222', '44444444-4444-4444-4444-444444444441', 'Order', 'ord-1', 'test.evt', '{}'::jsonb, now(), now(), 'PENDING')");
                txSt.execute(
                        "UPDATE public.outbox_events SET state = 'PUBLISHED' WHERE id = '33333333-3333-3333-3333-333333333331'");
                appConn.commit();
            } finally {
                appConn.setAutoCommit(true);
            }

            // Audit tables strictly deny UPDATE, DELETE, TRUNCATE, DDL, and NULL tenant_id.
            assertSqlDenied(
                    appConn,
                    "UPDATE public.audit_logs SET action = 'TAMPERED' WHERE id = '11111111-1111-1111-1111-111111111111'");
            assertSqlDenied(appConn, "DELETE FROM public.audit_logs WHERE id = '11111111-1111-1111-1111-111111111111'");
            assertSqlDenied(appConn, "TRUNCATE TABLE public.audit_logs");
            assertSqlDenied(appConn, "ALTER TABLE public.audit_logs ADD COLUMN extra text");
            assertSqlDenied(
                    appConn,
                    "INSERT INTO public.audit_logs (id, tenant_id, actor_id, actor_type, action, resource, result, safe_diff, occurred_at) "
                            + "VALUES ('11111111-1111-1111-1111-111111111112', NULL, 'usr-1', 'MERCHANT_USER', 'TEST', 'res', 'SUCCESS', '{}'::jsonb, now())");

            st.execute(
                    "INSERT INTO public.platform_audit_logs (id, actor_id, actor_type, action, resource, result, safe_diff, occurred_at) "
                            + "VALUES ('11111111-1111-1111-1111-111111111113', 'plat-1', 'PLATFORM_USER', 'TEST', 'res', 'SUCCESS', '{}'::jsonb, now())");
            assertThat(queryInt(
                            appConn, "SELECT count(*) FROM public.platform_audit_logs WHERE actor_id = ?", "plat-1"))
                    .isEqualTo(1);
            assertSqlDenied(
                    appConn,
                    "UPDATE public.platform_audit_logs SET action = 'TAMPERED' WHERE id = '11111111-1111-1111-1111-111111111113'");
            assertSqlDenied(appConn, "DELETE FROM public.platform_audit_logs");
            assertSqlDenied(appConn, "TRUNCATE TABLE public.platform_audit_logs");

            // Outbox tables strictly deny DELETE, TRUNCATE, DDL, and NULL tenant_id.
            assertSqlDenied(appConn, "DELETE FROM public.outbox_events");
            assertSqlDenied(appConn, "TRUNCATE TABLE public.outbox_events");
            assertSqlDenied(appConn, "ALTER TABLE public.outbox_events ADD COLUMN extra text");
            assertSqlDenied(
                    appConn,
                    "INSERT INTO public.outbox_events (id, tenant_id, event_id, aggregate_type, aggregate_id, type, safe_payload, created_at, available_at, state) "
                            + "VALUES ('33333333-3333-3333-3333-333333333332', NULL, '44444444-4444-4444-4444-444444444442', 'Order', 'ord-1', 'test.evt', '{}'::jsonb, now(), now(), 'PENDING')");

            st.execute(
                    "INSERT INTO public.platform_outbox_events (id, event_id, aggregate_type, aggregate_id, type, safe_payload, created_at, available_at, state) "
                            + "VALUES ('33333333-3333-3333-3333-333333333333', '44444444-4444-4444-4444-444444444443', 'Tenant', 'ten-1', 'test.plat', '{}'::jsonb, now(), now(), 'PENDING')");
            st.execute(
                    "UPDATE public.platform_outbox_events SET state = 'PUBLISHED' WHERE id = '33333333-3333-3333-3333-333333333333'");
            assertSqlDenied(appConn, "DELETE FROM public.platform_outbox_events");
            assertSqlDenied(appConn, "TRUNCATE TABLE public.platform_outbox_events");
        }
    }

    @Test
    @Order(6)
    void v003IdentityTablesDenyPublicGrantsAndDenyRuntimeDeleteTruncateOrDdl() throws Exception {
        String[] v003Tables = {
            "public.merchant_users",
            "public.merchant_sessions",
            "public.merchant_verification_tokens",
            "public.merchant_mfa_factors",
            "public.platform_users",
            "public.platform_sessions",
            "public.platform_mfa_factors",
            "public.shopper_identities",
            "public.shopper_sessions",
            "public.shopper_verification_tokens"
        };
        String[] privileges = {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"};

        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
            int droppedTokenTables = queryInt(
                    migConn,
                    "SELECT count(*) FROM pg_tables WHERE schemaname = 'public' AND tablename = ?",
                    "platform_verification_tokens");
            assertThat(droppedTokenTables).isZero();
            for (String table : v003Tables) {
                for (String priv : privileges) {
                    assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                            .as("PUBLIC must not hold %s on %s", priv, table)
                            .isFalse();
                }
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'DELETE')", table))
                        .as("app_runtime must not hold DELETE on %s", table)
                        .isFalse();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                        .as("app_runtime must not hold TRUNCATE on %s", table)
                        .isFalse();
            }
        }

        try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
            for (String table : v003Tables) {
                assertSqlDenied(appConn, "DELETE FROM " + table);
                assertSqlDenied(appConn, "TRUNCATE TABLE " + table);
                assertSqlDenied(appConn, "ALTER TABLE " + table + " ADD COLUMN extra text");
            }
        }
    }

    @Test
    @Order(7)
    void v005ToV010TenancyRbacForceRlsAndLookupFunctionsEnforceCatalogAndPrivilegeSecurity() throws Exception {
        String[] tenantScopedTables = {
            "tenant_settings",
            "onboarding_states",
            "shopper_identities",
            "shopper_sessions",
            "shopper_verification_tokens",
            "audit_logs",
            "outbox_events",
            "memberships",
            "staff_invitations",
            "subscriptions",
            "subscription_terms_history",
            "subscription_billing_operations",
            "billing_invoices",
            "usage_counters"
        };
        String[] allV005ToV009Tables = {
            "public.tenants",
            "public.reserved_subdomains",
            "public.tenant_domains",
            "public.tenant_settings",
            "public.onboarding_states",
            "public.platform_idempotency_records",
            "public.merchant_signup_intents",
            "public.plans",
            "public.entitlements",
            "public.subscriptions",
            "public.subscription_terms_history",
            "public.subscription_billing_operations",
            "public.billing_invoices",
            "public.usage_counters",
            "public.memberships",
            "public.staff_invitations",
            "public.support_grants"
        };

        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
            for (String table : allV005ToV009Tables) {
                for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                    assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                            .as("PUBLIC must not hold %s on %s", priv, table)
                            .isFalse();
                }
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'DELETE')", table))
                        .isFalse();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                        .isFalse();
            }

            // Plans and entitlements are read-only for app_runtime.
            for (String readOnlyTable : new String[] {"public.plans", "public.entitlements"}) {
                assertThat(queryBoolean(
                                migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", readOnlyTable))
                        .isFalse();
                assertThat(queryBoolean(
                                migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", readOnlyTable))
                        .isFalse();
            }

            // Every tenant-scoped table has BOTH relrowsecurity AND relforcerowsecurity enabled.
            for (String table : tenantScopedTables) {
                assertThat(queryBoolean(
                                migConn,
                                "SELECT c.relrowsecurity AND c.relforcerowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relname = ?",
                                table))
                        .as("FORCE ROW LEVEL SECURITY must be active on public.%s", table)
                        .isTrue();
            }

            assertSecurityDefinerFunctions(migConn);

            // Phase 3A, 3B & 3C catalog and storefront tables enforce FORCE RLS + least-privilege grants.
            String[] catalogTablesNoDelete = {
                "public.size_guides",
                "public.products",
                "public.attributes",
                "public.attribute_values",
                "public.product_variants",
                "public.product_images",
                "public.categories",
                "public.collections",
                "public.stock_locations",
                "public.inventory_items",
                "public.stock_reservation_groups",
                "public.stock_reservations",
                "public.themes",
                "public.pages",
                "public.page_sections"
            };
            for (String table : catalogTablesNoDelete) {
                for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                    assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                            .isFalse();
                }
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'SELECT')", table))
                        .isTrue();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", table))
                        .isTrue();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", table))
                        .isTrue();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'DELETE')", table))
                        .isFalse();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                        .isFalse();
            }
            assertAppendOnlyStockMovementsGrants(migConn);
            assertPhase4DCustomerAndPrivacyGrants(migConn);
            assertPhase5BCouponGrants(migConn);
            assertPhase5CCartGrants(migConn);
            for (String linkTable : new String[] {
                "public.variant_attribute_values",
                "public.product_attribute_values",
                "public.product_categories",
                "public.collection_products"
            }) {
                for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                    assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", linkTable, priv))
                            .isFalse();
                }
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'DELETE')", linkTable))
                        .isTrue();
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", linkTable))
                        .isFalse();
            }
            assertThat(queryBoolean(migConn, "SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm')"))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_database_privilege('app_runtime', 'commerceos', 'CREATE')"))
                    .isFalse();
        }
        try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
            assertSqlDenied(appConn, "CREATE EXTENSION citext");
        }
    }

    private void assertSecurityDefinerFunctions(Connection migConn) throws SQLException {
        String fnMetaQuery =
                "SELECT r.rolname = 'rls_lookup_owner' AND p.prosecdef AND array_to_string(p.proconfig, ',') = 'search_path=pg_catalog, public' "
                        + "FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace JOIN pg_roles r ON r.oid = p.proowner "
                        + "WHERE n.nspname = 'public' AND p.proname = ?";
        for (String[] fnSpec : new String[][] {
            {"resolve_verified_domain", "public.resolve_verified_domain(text)"},
            {"list_merchant_memberships", "public.list_merchant_memberships(uuid)"},
            {"resolve_staff_invitation", "public.resolve_staff_invitation(text)"},
            {"resolve_outbox_event_target", "public.resolve_outbox_event_target(uuid)"},
            {
                "list_platform_outbox_operations",
                "public.list_platform_outbox_operations(character varying, uuid, integer)"
            },
            {
                "purge_expired_merchant_sessions",
                "public.purge_expired_merchant_sessions(timestamp with time zone, timestamp with time zone, integer)"
            },
            {
                "purge_expired_platform_sessions",
                "public.purge_expired_platform_sessions(timestamp with time zone, timestamp with time zone, integer)"
            },
            {
                "purge_expired_shopper_sessions",
                "public.purge_expired_shopper_sessions(uuid, timestamp with time zone, timestamp with time zone, integer)"
            },
            {
                "purge_expired_merchant_verification_tokens",
                "public.purge_expired_merchant_verification_tokens(timestamp with time zone, integer)"
            },
            {
                "purge_expired_shopper_verification_tokens",
                "public.purge_expired_shopper_verification_tokens(uuid, timestamp with time zone, integer)"
            },
            {
                "purge_expired_platform_idempotency_records",
                "public.purge_expired_platform_idempotency_records(timestamp with time zone, timestamp with time zone, integer)"
            },
            {
                "purge_expired_tenant_idempotency_records",
                "public.purge_expired_tenant_idempotency_records(uuid, timestamp with time zone, timestamp with time zone, integer)"
            }
        }) {
            assertThat(queryBoolean(migConn, fnMetaQuery, fnSpec[0])).isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_function_privilege('public', ?, 'EXECUTE')", fnSpec[1]))
                    .isFalse();
            assertThat(queryBoolean(migConn, "SELECT has_function_privilege('app_runtime', ?, 'EXECUTE')", fnSpec[1]))
                    .isTrue();
        }
    }

    private void assertAppendOnlyStockMovementsGrants(Connection migConn) throws SQLException {
        for (String appendOnlyTable : new String[] {"public.stock_movements", "public.inventory_adjustments"}) {
            for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", appendOnlyTable, priv))
                        .isFalse();
            }
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'SELECT')", appendOnlyTable))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", appendOnlyTable))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", appendOnlyTable))
                    .isFalse();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'DELETE')", appendOnlyTable))
                    .isFalse();
            assertThat(queryBoolean(
                            migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", appendOnlyTable))
                    .isFalse();
        }
    }

    private void assertPhase4DCustomerAndPrivacyGrants(Connection migConn) throws SQLException {
        for (String table : new String[] {"public.customers", "public.customer_addresses", "public.privacy_requests"}) {
            for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                        .isFalse();
            }
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'SELECT')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                    .isFalse();
        }
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', 'public.customers', 'DELETE')"))
                .isFalse();
        assertThat(queryBoolean(
                        migConn, "SELECT has_table_privilege('app_runtime', 'public.customer_addresses', 'DELETE')"))
                .isTrue();
        assertThat(queryBoolean(
                        migConn, "SELECT has_table_privilege('app_runtime', 'public.privacy_requests', 'DELETE')"))
                .isFalse();
    }

    private void assertPhase5BCouponGrants(Connection migConn) throws SQLException {
        for (String table : new String[] {
            "public.coupons", "public.promotion_rules", "public.coupon_counters", "public.coupon_redemptions"
        }) {
            for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                        .isFalse();
            }
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'SELECT')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                    .isFalse();
        }
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', 'public.coupons', 'DELETE')"))
                .isFalse();
        assertThat(queryBoolean(
                        migConn, "SELECT has_table_privilege('app_runtime', 'public.promotion_rules', 'DELETE')"))
                .isTrue();
        assertThat(queryBoolean(
                        migConn, "SELECT has_table_privilege('app_runtime', 'public.coupon_counters', 'DELETE')"))
                .isFalse();
        assertThat(queryBoolean(
                        migConn, "SELECT has_table_privilege('app_runtime', 'public.coupon_redemptions', 'DELETE')"))
                .isFalse();
    }

    private void assertPhase5CCartGrants(Connection migConn) throws SQLException {
        for (String table : new String[] {"public.carts", "public.cart_items"}) {
            for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
                assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                        .isFalse();
            }
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'SELECT')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", table))
                    .isTrue();
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                    .isFalse();
        }
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', 'public.carts', 'DELETE')"))
                .isFalse();
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', 'public.cart_items', 'DELETE')"))
                .isTrue();
    }

    @Test
    @Order(20)
    void v044FulfilmentAndInvoiceTablesEnforceLeastPrivilegeGrantsAndProtectedSnapshotImmutability() throws Exception {
        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
            assertV044GrantSet(migConn, "public.shipments", true);
            assertV044GrantSet(migConn, "public.shipment_items", false);
            assertV044GrantSet(migConn, "public.invoices", true);
            assertV044GrantSet(migConn, "public.invoice_items", false);

            assertThat(queryBoolean(
                            migConn,
                            "SELECT EXISTS (SELECT 1 FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid "
                                    + "WHERE c.relname = 'invoices' AND t.tgname = 'trg_invoices_protect_financial_immutability' "
                                    + "AND NOT t.tgisinternal)"))
                    .isTrue();
        }
    }

    @Test
    @Order(21)
    void v045ShippingConnectionsEnforcesLeastPrivilegeGrantsAndSafeLookupSecurityDefiner() throws Exception {
        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
            assertV044GrantSet(migConn, "public.shipping_connections", true);
            assertV044GrantSet(migConn, "public.shipping_provider_operations", true);
            assertV044GrantSet(migConn, "public.shipping_webhook_events", true);
            assertV044GrantSet(migConn, "public.shipping_tracking_events", false);
            assertThat(
                            queryString(
                                    migConn,
                                    "SELECT r.rolname FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner "
                                            + "JOIN pg_namespace n ON n.oid = p.pronamespace "
                                            + "WHERE n.nspname = 'public' AND p.proname = 'resolve_shipping_connection_by_ref'"))
                    .isEqualTo(LOOKUP_USER);
            assertThat(
                            queryBoolean(
                                    migConn,
                                    "SELECT has_function_privilege('public', 'public.resolve_shipping_connection_by_ref(text)', 'EXECUTE')"))
                    .isFalse();
            assertThat(
                            queryBoolean(
                                    migConn,
                                    "SELECT has_function_privilege('app_runtime', 'public.resolve_shipping_connection_by_ref(text)', 'EXECUTE')"))
                    .isTrue();
            assertThat(
                            queryBoolean(
                                    migConn,
                                    "SELECT pg_get_function_result(p.oid) ILIKE '%encrypted%' "
                                            + "FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace "
                                            + "WHERE n.nspname = 'public' AND p.proname = 'resolve_shipping_connection_by_ref'"))
                    .isFalse();
        }
    }

    private void assertV044GrantSet(Connection migConn, String table, boolean updateAllowed) throws SQLException {
        for (String priv : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE"}) {
            assertThat(queryBoolean(migConn, "SELECT has_table_privilege('public', ?, ?)", table, priv))
                    .isFalse();
        }
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'SELECT')", table))
                .isTrue();
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'INSERT')", table))
                .isTrue();
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'UPDATE')", table))
                .isEqualTo(updateAllowed);
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'DELETE')", table))
                .isFalse();
        assertThat(queryBoolean(migConn, "SELECT has_table_privilege('app_runtime', ?, 'TRUNCATE')", table))
                .isFalse();
    }

    private static void runAsLookupOwnerInTx(Connection migConn, Statement migStmt, String sql) throws SQLException {
        migConn.setAutoCommit(false);
        try {
            migStmt.execute("SET LOCAL ROLE " + LOOKUP_USER);
            migStmt.execute(sql);
            migStmt.execute("RESET ROLE");
            migConn.commit();
        } catch (SQLException ex) {
            migConn.rollback();
            throw ex;
        } finally {
            migConn.setAutoCommit(true);
        }
    }

    private static Connection connect(String user, String password) throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), user, password);
    }

    private static void assertSqlDenied(Connection conn, String sql) {
        assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.execute(sql);
                    }
                })
                .isInstanceOf(SQLException.class);
    }

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        return queryBoolean(
                conn,
                "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = ?)",
                tableName);
    }

    private static RoleMetadata fetchRoleMetadata(Connection conn, String roleName) throws SQLException {
        String sql =
                "SELECT rolsuper, rolbypassrls, rolcreaterole, rolcreatedb, rolreplication, rolcanlogin, rolinherit FROM pg_roles WHERE rolname = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, roleName);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("Role %s should exist", roleName).isTrue();
                return new RoleMetadata(
                        rs.getBoolean(1),
                        rs.getBoolean(2),
                        rs.getBoolean(3),
                        rs.getBoolean(4),
                        rs.getBoolean(5),
                        rs.getBoolean(6),
                        rs.getBoolean(7));
            }
        }
    }

    private static String queryString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static boolean queryBoolean(Connection conn, String sql, String... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getBoolean(1);
            }
        }
    }

    private static int queryInt(Connection conn, String sql, String param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }

    private record RoleMetadata(
            boolean rolSuper,
            boolean rolBypassRls,
            boolean rolCreateRole,
            boolean rolCreateDb,
            boolean rolReplication,
            boolean rolCanLogin,
            boolean rolInherit) {}
}
