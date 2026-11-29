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
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15-alpine")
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

            assertThat(queryBoolean(
                            adminConn,
                            "SELECT has_schema_privilege('public', 'public', 'CREATE')"))
                    .isFalse();
            assertThat(queryBoolean(
                            adminConn,
                            "SELECT has_schema_privilege('public', 'public', 'USAGE')"))
                    .isFalse();
            assertThat(queryBoolean(
                            adminConn,
                            "SELECT has_database_privilege('public', current_database(), 'TEMP')"))
                    .isFalse();
            assertThat(queryBoolean(
                            adminConn,
                            "SELECT has_database_privilege('app_runtime', current_database(), 'TEMP')"))
                    .isFalse();
        }

        // Direct login as NOLOGIN rls_lookup_owner must fail.
        assertThatThrownBy(() -> connect(LOOKUP_USER, "any-password"))
                .isInstanceOf(SQLException.class);

        // Re-running bootstrap script directly must remain idempotent.
        ExecResult rerun = postgres.execInContainer(
                "sh", "-c", "POSTGRES_USER=" + BOOTSTRAP_USER + " POSTGRES_DB=commerceos /docker-entrypoint-initdb.d/01-init-roles.sh");
        assertThat(rerun.getExitCode()).as("bootstrap rerun stderr: %s", rerun.getStderr()).isZero();
    }

    @Test
    @Order(2)
    void flywayFoundationMigrationAppliesCleanlyAsMigrationOwnerAndRepeatsIdempotently()
            throws Exception {
        Flyway flyway = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), MIGRATION_USER, MIGRATION_PW)
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .validateOnMigrate(true)
                .load();

        MigrateResult firstRun = flyway.migrate();
        assertThat(firstRun.migrationsExecuted).isEqualTo(1);
        assertThat(firstRun.targetSchemaVersion).isEqualTo("001");

        flyway.validate();

        MigrateResult secondRun = flyway.migrate();
        assertThat(secondRun.migrationsExecuted).isZero();
        assertThat(flyway.info().applied()).hasSize(1);
        assertThat(flyway.info().applied()[0].getScript()).isEqualTo("V001__foundation.sql");

        try (Connection migConn = connect(MIGRATION_USER, MIGRATION_PW)) {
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
            migStmt.execute(
                    "CREATE TABLE public.phase1b_disposable_probe (id int PRIMARY KEY, label text NOT NULL)");
            migStmt.execute("INSERT INTO public.phase1b_disposable_probe(id, label) VALUES (1, 'ok')");

            try {
                try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
                    // Default privileges must NOT automatically grant SELECT to app_runtime.
                    assertSqlDenied(appConn, "SELECT label FROM public.phase1b_disposable_probe WHERE id = 1");
                }

                migStmt.execute("GRANT SELECT ON public.phase1b_disposable_probe TO app_runtime");

                try (Connection appConn = connect(RUNTIME_USER, RUNTIME_PW)) {
                    String label = queryString(
                            appConn, "SELECT label FROM public.phase1b_disposable_probe WHERE id = 1");
                    assertThat(label).isEqualTo("ok");
                    assertSqlDenied(
                            appConn, "INSERT INTO public.phase1b_disposable_probe(id, label) VALUES (2, 'no')");
                    assertSqlDenied(
                            appConn, "ALTER TABLE public.phase1b_disposable_probe ADD COLUMN extra text");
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
                        migConn,
                        migStmt,
                        "GRANT EXECUTE ON FUNCTION public.phase1b_disposable_fn() TO app_runtime");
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

    private static void runAsLookupOwnerInTx(Connection migConn, Statement migStmt, String sql)
            throws SQLException {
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
        return DriverManager.getConnection(postgres.getJdbcUrl(), user, password);
    }

    private static void assertSqlDenied(Connection conn, String sql) {
        assertThatThrownBy(() -> {
            try (Statement st = conn.createStatement()) {
                st.execute(sql);
            }
        }).isInstanceOf(SQLException.class);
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

    private static boolean queryBoolean(Connection conn, String sql, String... params)
            throws SQLException {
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
