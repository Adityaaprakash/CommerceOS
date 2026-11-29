package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Deterministic OpenAPI contract export & drift verification test.
 * When executed with {@code -Dcommerceos.openapi.write=true}, writes canonical sorted JSON
 * to {@code packages/api-client/openapi/openapi.json}; otherwise verifies the committed
 * contract matches the live application without Actuator or environment-specific URLs.
 */
@SpringBootTest(properties = {"springdoc.api-docs.enabled=true"})
@Testcontainers
@ActiveProfiles("test")
class OpenApiContractSyncTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_6kM9xV4p";
    private static final String MIGRATION_PW = "TestMigPw_3cL8nR5w";
    private static final String RUNTIME_PW = "TestAppPw_7bT2zH1q";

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
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> "migration_owner");
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
    }

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void openApiContractIsDeterministicFreeOfActuatorPathsAndInSyncWithCommittedSpec() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();

        String rawSpec = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        JsonNode parsedTree = jsonMapper.readTree(rawSpec);
        JsonNode canonicalTree = sortObjectKeys(jsonMapper, parsedTree);

        assertThat(canonicalTree.path("info").path("title").asString()).isEqualTo("CommerceOS Platform API");
        assertThat(canonicalTree.path("servers")).hasSize(1);
        assertThat(canonicalTree.path("servers").get(0).path("url").asString()).isEqualTo("/");

        JsonNode pathsNode = canonicalTree.path("paths");
        for (String pathName : pathsNode.propertyNames()) {
            assertThat(pathName)
                    .as("Public OpenAPI spec must not expose internal actuator endpoints")
                    .doesNotStartWith("/actuator");
        }

        String canonicalJson = jsonMapper
                        .writerWithDefaultPrettyPrinter()
                        .writeValueAsString(canonicalTree)
                        .replace("\r\n", "\n")
                + "\n";
        assertThat(canonicalJson).doesNotContain("localhost");

        Path contractPath = resolveOpenApiPath();
        if (Boolean.getBoolean("commerceos.openapi.write")) {
            Files.createDirectories(contractPath.getParent());
            Files.writeString(contractPath, canonicalJson, StandardCharsets.UTF_8);
            return;
        }

        assertThat(contractPath)
                .as(
                        "Committed OpenAPI contract missing at %s. Run 'pnpm openapi:generate' from repository root.",
                        contractPath)
                .exists();

        JsonNode committedTree =
                sortObjectKeys(jsonMapper, jsonMapper.readTree(Files.readString(contractPath, StandardCharsets.UTF_8)));
        assertThat(committedTree)
                .as("OpenAPI contract drift detected. Run 'pnpm openapi:generate' from repository root.")
                .isEqualTo(canonicalTree);
    }

    private static JsonNode sortObjectKeys(JsonMapper mapper, JsonNode node) {
        if (node instanceof ObjectNode objectNode) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields =
                    objectNode.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                sorted.put(entry.getKey(), sortObjectKeys(mapper, entry.getValue()));
            }
            ObjectNode result = mapper.createObjectNode();
            sorted.forEach(result::set);
            return result;
        }
        if (node instanceof ArrayNode arrayNode) {
            ArrayNode result = mapper.createArrayNode();
            for (JsonNode element : arrayNode) {
                result.add(sortObjectKeys(mapper, element));
            }
            return result;
        }
        return node;
    }

    static Path resolveOpenApiPath() {
        Path fromBackendDir = Path.of("../../packages/api-client/openapi/openapi.json");
        if (Files.exists(fromBackendDir.getParent().getParent())) {
            return fromBackendDir.toAbsolutePath().normalize();
        }
        Path fromRepoRoot = Path.of("packages/api-client/openapi/openapi.json");
        return fromRepoRoot.toAbsolutePath().normalize();
    }
}
