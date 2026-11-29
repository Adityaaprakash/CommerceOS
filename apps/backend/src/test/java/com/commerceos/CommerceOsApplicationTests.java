package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class CommerceOsApplicationTests {

    private static final String BOOTSTRAP_PW = "TestBootPw_9aX4mQ2p";
    private static final String MIGRATION_PW = "TestMigPw_7kL2nV8r";
    private static final String RUNTIME_PW = "TestAppPw_4wR9zT6b";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15-alpine")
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
                    MountableFile.forHostPath(resolveBootstrapScript(), 0755),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "app_runtime");
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> "migration_owner");
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
    }

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void contextLoadsUsingAppRuntimeRoleAndActuatorHealthIsUpWithoutDetails() throws Exception {
        String currentUser = jdbcTemplate.queryForObject("SELECT current_user", String.class);
        String timezone = jdbcTemplate.queryForObject("SHOW TIME ZONE", String.class);
        assertThat(currentUser).isEqualTo("app_runtime");
        assertThat(timezone).isEqualTo("UTC");

        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist());

        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/api/v1/unimplemented"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        mockMvc.perform(get("/v3/api-docs").with(user("probe")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void modulithBoundaryVerificationPasses() {
        ApplicationModules modules = ApplicationModules.of(CommerceOsApplication.class);
        modules.forEach(m -> System.out.println("DISCOVERED MODULE: " + m.getIdentifier()));
        modules.verify();
    }

    static Path resolveBootstrapScript() {
        Path fromBackendDir = Path.of("../../infrastructure/docker/postgres/01-init-roles.sh");
        if (Files.exists(fromBackendDir)) {
            return fromBackendDir.toAbsolutePath().normalize();
        }
        Path fromRepoRoot = Path.of("infrastructure/docker/postgres/01-init-roles.sh");
        if (Files.exists(fromRepoRoot)) {
            return fromRepoRoot.toAbsolutePath().normalize();
        }
        throw new IllegalStateException("Cannot locate infrastructure/docker/postgres/01-init-roles.sh");
    }
}
