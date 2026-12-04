package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.ComponentAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.ProductAddonBinding;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.TextCharacterClass;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC repository for tenant-scoped {@code addon_definitions} and {@code product_addons}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class AddonJdbcRepository {

    private static final int MAX_SCHEMA_JSON_BYTES = 8192;
    private static final int MAX_CONSTRAINTS_JSON_BYTES = 4096;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final Set<String> TEXT_SCHEMA_KEYS =
            Set.of("minGraphemes", "maxGraphemes", "characterClass", "uppercaseFold");
    private static final Set<String> NUMBER_SCHEMA_KEYS = Set.of("minDigits", "maxDigits");
    private static final Set<String> CONSTRAINT_KEYS = Set.of(
            "required", "maxGraphemesOverride", "characterClassOverride", "minDigitsOverride", "maxDigitsOverride");

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public AddonJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public record BoundAddonDetail(
            ProductAddonBinding binding,
            AddonDefinition definition,
            String componentSku,
            UUID componentProductId,
            boolean componentVariantActive,
            long componentPricePaise,
            String componentCurrency,
            int componentWeightG,
            ProductStatus componentProductStatus) {}

    public void insertDefinition(AddonDefinition def) {
        tenantTxExecutor.bindCurrentTransactionToTenant(def.tenantId());
        String schemaJson = serializeSchema(def.validationSchema());
        jdbcClient
                .sql("""
                        INSERT INTO public.addon_definitions (
                            id, tenant_id, code, type, label, price_paise, currency,
                            validation_schema, component_variant_id, active, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :code, :type, :label, :pricePaise, :currency,
                            CAST(:validationSchema AS jsonb), :componentVariantId, :active,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", def.id())
                .param("tenantId", def.tenantId())
                .param("code", def.code())
                .param("type", def.type().name())
                .param("label", def.label())
                .param("pricePaise", def.pricePaise())
                .param("currency", def.currency())
                .param("validationSchema", schemaJson)
                .param("componentVariantId", def.componentVariantId())
                .param("active", def.active())
                .param("version", def.version())
                .param("createdAt", toUtcOffset(def.createdAt()))
                .param("updatedAt", toUtcOffset(def.updatedAt()))
                .update();
    }

    public Optional<AddonDefinition> findById(UUID tenantId, UUID addonId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, type, label, price_paise, currency,
                               validation_schema, component_variant_id, active, version, created_at, updated_at
                        FROM public.addon_definitions
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", addonId)
                .query(this::mapDefinition)
                .optional();
    }

    public Optional<AddonDefinition> findByCode(UUID tenantId, String code) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, type, label, price_paise, currency,
                               validation_schema, component_variant_id, active, version, created_at, updated_at
                        FROM public.addon_definitions
                        WHERE tenant_id = :tenantId AND code = :code
                        """)
                .param("tenantId", tenantId)
                .param("code", code)
                .query(this::mapDefinition)
                .optional();
    }

    public Optional<AddonDefinition> lockById(UUID tenantId, UUID addonId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, type, label, price_paise, currency,
                               validation_schema, component_variant_id, active, version, created_at, updated_at
                        FROM public.addon_definitions
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", addonId)
                .query(this::mapDefinition)
                .optional();
    }

    public List<AddonDefinition> lockForShareByIds(UUID tenantId, List<UUID> sortedAddonIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (sortedAddonIds == null || sortedAddonIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, type, label, price_paise, currency,
                               validation_schema, component_variant_id, active, version, created_at, updated_at
                        FROM public.addon_definitions
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        ORDER BY id ASC
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("ids", sortedAddonIds)
                .query(this::mapDefinition)
                .list();
    }

    public List<AddonDefinition> listKeyset(
            UUID tenantId,
            AddonType typeFilter,
            Boolean activeFilter,
            Instant cursorCreatedAt,
            UUID cursorId,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, code, type, label, price_paise, currency,
                       validation_schema, component_variant_id, active, version, created_at, updated_at
                FROM public.addon_definitions
                WHERE tenant_id = :tenantId
                """);
        if (typeFilter != null) {
            sql.append(" AND type = :type");
        }
        if (activeFilter != null) {
            sql.append(" AND active = :active");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (typeFilter != null) {
            spec = spec.param("type", typeFilter.name());
        }
        if (activeFilter != null) {
            spec = spec.param("active", activeFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapDefinition).list();
    }

    public int updateWithVersion(AddonDefinition updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        String schemaJson = serializeSchema(updated.validationSchema());
        return jdbcClient
                .sql("""
                        UPDATE public.addon_definitions
                        SET label = :label,
                            price_paise = :pricePaise,
                            validation_schema = CAST(:validationSchema AS jsonb),
                            component_variant_id = :componentVariantId,
                            active = :active,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("label", updated.label())
                .param("pricePaise", updated.pricePaise())
                .param("validationSchema", schemaJson)
                .param("componentVariantId", updated.componentVariantId())
                .param("active", updated.active())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public boolean existsPublishedRequiredBinding(UUID tenantId, UUID addonId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.product_addons pa
                            JOIN public.products p
                              ON p.tenant_id = pa.tenant_id AND p.id = pa.product_id
                            WHERE pa.tenant_id = :tenantId
                              AND pa.addon_id = :addonId
                              AND p.status = 'PUBLISHED'
                              AND (pa.constraints ->> 'required') = 'true'
                        )
                        """)
                .param("tenantId", tenantId)
                .param("addonId", addonId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public boolean existsBindingToProduct(UUID tenantId, UUID addonId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.product_addons
                            WHERE tenant_id = :tenantId
                              AND addon_id = :addonId
                              AND product_id = :productId
                        )
                        """)
                .param("tenantId", tenantId)
                .param("addonId", addonId)
                .param("productId", productId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public boolean existsIncompatibleNumberBinding(UUID tenantId, UUID addonId, int nextMinDigits, int nextMaxDigits) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.product_addons
                            WHERE tenant_id = :tenantId
                              AND addon_id = :addonId
                              AND (
                                  COALESCE((constraints ->> 'minDigitsOverride')::int, :nextMin) > :nextMax
                                  OR COALESCE((constraints ->> 'maxDigitsOverride')::int, :nextMax) < :nextMin
                              )
                        )
                        """)
                .param("tenantId", tenantId)
                .param("addonId", addonId)
                .param("nextMin", nextMinDigits)
                .param("nextMax", nextMaxDigits)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public boolean existsPublishedRequiredComponentUsageByVariant(UUID tenantId, UUID componentVariantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.product_addons pa
                            JOIN public.addon_definitions ad
                              ON ad.tenant_id = pa.tenant_id AND ad.id = pa.addon_id
                            JOIN public.products p
                              ON p.tenant_id = pa.tenant_id AND p.id = pa.product_id
                            WHERE pa.tenant_id = :tenantId
                              AND ad.type = 'OPTION_COMPONENT'
                              AND ad.component_variant_id = :componentVariantId
                              AND p.status = 'PUBLISHED'
                              AND (pa.constraints ->> 'required') = 'true'
                        )
                        """)
                .param("tenantId", tenantId)
                .param("componentVariantId", componentVariantId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public boolean existsPublishedRequiredComponentUsageByComponentProduct(UUID tenantId, UUID componentProductId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.product_addons pa
                            JOIN public.addon_definitions ad
                              ON ad.tenant_id = pa.tenant_id AND ad.id = pa.addon_id
                            JOIN public.product_variants pv
                              ON pv.tenant_id = ad.tenant_id AND pv.id = ad.component_variant_id
                            JOIN public.products p
                              ON p.tenant_id = pa.tenant_id AND p.id = pa.product_id
                            WHERE pa.tenant_id = :tenantId
                              AND ad.type = 'OPTION_COMPONENT'
                              AND pv.product_id = :componentProductId
                              AND p.status = 'PUBLISHED'
                              AND (pa.constraints ->> 'required') = 'true'
                        )
                        """)
                .param("tenantId", tenantId)
                .param("componentProductId", componentProductId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public List<BoundAddonDetail> findBoundAddonsWithDetails(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT pa.id AS binding_id,
                               pa.tenant_id AS binding_tenant_id,
                               pa.product_id,
                               pa.addon_id,
                               pa.addon_type,
                               pa.constraints,
                               pa.position,
                               pa.created_at AS binding_created_at,
                               ad.code,
                               ad.type,
                               ad.label,
                               ad.price_paise,
                               ad.currency,
                               ad.validation_schema,
                               ad.component_variant_id,
                               ad.active,
                               ad.version,
                               ad.created_at AS def_created_at,
                               ad.updated_at AS def_updated_at,
                               pv.sku AS component_sku,
                               pv.product_id AS component_product_id,
                               COALESCE(pv.active, false) AS component_variant_active,
                               COALESCE(pv.price_paise, 0) AS component_price_paise,
                               pv.currency AS component_currency,
                               COALESCE(pv.weight_g, 0) AS component_weight_g,
                               cp.status AS component_product_status
                        FROM public.product_addons pa
                        JOIN public.addon_definitions ad
                          ON ad.tenant_id = pa.tenant_id AND ad.id = pa.addon_id
                        LEFT JOIN public.product_variants pv
                          ON pv.tenant_id = ad.tenant_id AND pv.id = ad.component_variant_id
                        LEFT JOIN public.products cp
                          ON cp.tenant_id = pv.tenant_id AND cp.id = pv.product_id
                        WHERE pa.tenant_id = :tenantId
                          AND pa.product_id = :productId
                        ORDER BY pa.position ASC, pa.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapBoundAddonDetail)
                .list();
    }

    public Map<UUID, List<BoundAddonDetail>> findBoundAddonsWithDetailsByProductIds(
            UUID tenantId, List<UUID> productIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        List<BoundAddonDetail> rows = jdbcClient
                .sql("""
                        SELECT pa.id AS binding_id,
                               pa.tenant_id AS binding_tenant_id,
                               pa.product_id,
                               pa.addon_id,
                               pa.addon_type,
                               pa.constraints,
                               pa.position,
                               pa.created_at AS binding_created_at,
                               ad.code,
                               ad.type,
                               ad.label,
                               ad.price_paise,
                               ad.currency,
                               ad.validation_schema,
                               ad.component_variant_id,
                               ad.active,
                               ad.version,
                               ad.created_at AS def_created_at,
                               ad.updated_at AS def_updated_at,
                               pv.sku AS component_sku,
                               pv.product_id AS component_product_id,
                               COALESCE(pv.active, false) AS component_variant_active,
                               COALESCE(pv.price_paise, 0) AS component_price_paise,
                               pv.currency AS component_currency,
                               COALESCE(pv.weight_g, 0) AS component_weight_g,
                               cp.status AS component_product_status
                        FROM public.product_addons pa
                        JOIN public.addon_definitions ad
                          ON ad.tenant_id = pa.tenant_id AND ad.id = pa.addon_id
                        LEFT JOIN public.product_variants pv
                          ON pv.tenant_id = ad.tenant_id AND pv.id = ad.component_variant_id
                        LEFT JOIN public.products cp
                          ON cp.tenant_id = pv.tenant_id AND cp.id = pv.product_id
                        WHERE pa.tenant_id = :tenantId
                          AND pa.product_id IN (:productIds)
                        ORDER BY pa.product_id ASC, pa.position ASC, pa.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productIds", productIds)
                .query(this::mapBoundAddonDetail)
                .list();
        Map<UUID, List<BoundAddonDetail>> grouped = new LinkedHashMap<>();
        for (BoundAddonDetail detail : rows) {
            grouped.computeIfAbsent(detail.binding().productId(), k -> new ArrayList<>())
                    .add(detail);
        }
        return grouped;
    }

    public void replaceProductAddons(UUID tenantId, UUID productId, List<ProductAddonBinding> bindings) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("DELETE FROM public.product_addons WHERE tenant_id = :tenantId AND product_id = :productId")
                .param("tenantId", tenantId)
                .param("productId", productId)
                .update();
        for (ProductAddonBinding b : bindings) {
            String constraintsJson = serializeConstraints(b.constraints());
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_addons (
                                id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at
                            ) VALUES (
                                :id, :tenantId, :productId, :addonId, :addonType,
                                CAST(:constraints AS jsonb), :position, :createdAt
                            )
                            """)
                    .param("id", b.id())
                    .param("tenantId", tenantId)
                    .param("productId", productId)
                    .param("addonId", b.addonId())
                    .param("addonType", b.addonType().name())
                    .param("constraints", constraintsJson)
                    .param("position", b.position())
                    .param("createdAt", toUtcOffset(b.createdAt()))
                    .update();
        }
    }

    private AddonDefinition mapDefinition(ResultSet rs, int rowNum) throws SQLException {
        AddonType type = AddonType.valueOf(rs.getString("type"));
        AddonValidationSchema schema = deserializeSchema(type, rs.getString("validation_schema"));
        return new AddonDefinition(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("code"),
                type,
                rs.getString("label"),
                rs.getLong("price_paise"),
                rs.getString("currency"),
                schema,
                rs.getObject("component_variant_id", UUID.class),
                rs.getBoolean("active"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private BoundAddonDetail mapBoundAddonDetail(ResultSet rs, int rowNum) throws SQLException {
        UUID tenantId = rs.getObject("binding_tenant_id", UUID.class);
        AddonType type = AddonType.valueOf(rs.getString("type"));
        AddonValidationSchema schema = deserializeSchema(type, rs.getString("validation_schema"));
        ProductAddonConstraints constraints = deserializeConstraints(rs.getString("constraints"));
        ProductAddonBinding binding = new ProductAddonBinding(
                rs.getObject("binding_id", UUID.class),
                tenantId,
                rs.getObject("product_id", UUID.class),
                rs.getObject("addon_id", UUID.class),
                AddonType.valueOf(rs.getString("addon_type")),
                constraints,
                rs.getInt("position"),
                rs.getObject("binding_created_at", OffsetDateTime.class).toInstant());
        AddonDefinition definition = new AddonDefinition(
                rs.getObject("addon_id", UUID.class),
                tenantId,
                rs.getString("code"),
                type,
                rs.getString("label"),
                rs.getLong("price_paise"),
                rs.getString("currency"),
                schema,
                rs.getObject("component_variant_id", UUID.class),
                rs.getBoolean("active"),
                rs.getLong("version"),
                rs.getObject("def_created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("def_updated_at", OffsetDateTime.class).toInstant());
        String compStatusStr = rs.getString("component_product_status");
        ProductStatus compStatus = compStatusStr == null ? null : ProductStatus.valueOf(compStatusStr);
        return new BoundAddonDetail(
                binding,
                definition,
                rs.getString("component_sku"),
                rs.getObject("component_product_id", UUID.class),
                rs.getBoolean("component_variant_active"),
                rs.getLong("component_price_paise"),
                rs.getString("component_currency"),
                rs.getInt("component_weight_g"),
                compStatus);
    }

    private String serializeSchema(AddonValidationSchema schema) {
        Map<String, Object> payload = new LinkedHashMap<>();
        switch (schema) {
            case TextAddonSchema text -> {
                payload.put("minGraphemes", text.minGraphemes());
                payload.put("maxGraphemes", text.maxGraphemes());
                payload.put("characterClass", text.characterClass().name());
                payload.put("uppercaseFold", text.uppercaseFold());
            }
            case NumberAddonSchema num -> {
                payload.put("minDigits", num.minDigits());
                payload.put("maxDigits", num.maxDigits());
            }
            case ComponentAddonSchema ignored -> {
                // Intentionally empty object "{}" for OPTION_COMPONENT
            }
        }
        return writeBoundedJson(payload, MAX_SCHEMA_JSON_BYTES, "/validationSchema");
    }

    private String serializeConstraints(ProductAddonConstraints c) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("required", c.required());
        if (c.maxGraphemesOverride() != null) {
            payload.put("maxGraphemesOverride", c.maxGraphemesOverride());
        }
        if (c.characterClassOverride() != null) {
            payload.put("characterClassOverride", c.characterClassOverride().name());
        }
        if (c.minDigitsOverride() != null) {
            payload.put("minDigitsOverride", c.minDigitsOverride());
        }
        if (c.maxDigitsOverride() != null) {
            payload.put("maxDigitsOverride", c.maxDigitsOverride());
        }
        return writeBoundedJson(payload, MAX_CONSTRAINTS_JSON_BYTES, "/constraints");
    }

    private String writeBoundedJson(Map<String, Object> payload, int maxBytes, String pointer) {
        try {
            String json = jsonMapper.writeValueAsString(payload);
            if (json.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
                throw CommerceOsException.validationFailed(
                        "Serialized schema exceeds size limit.",
                        List.of(new FieldViolation(pointer, "JSON size limit exceeded.", "MAX_SIZE")));
            }
            return json;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize add-on JSON.", ex);
        }
    }

    private AddonValidationSchema deserializeSchema(AddonType type, String json) {
        Map<String, Object> map = readMap(json);
        return switch (type) {
            case TEXT -> {
                assertAllowedKeys(map, TEXT_SCHEMA_KEYS, "TEXT validation schema");
                int minG = readInt(map.get("minGraphemes"), AddonValidationSchema.DEFAULT_MIN_TEXT_GRAPHEMES);
                int maxG = readInt(map.get("maxGraphemes"), AddonValidationSchema.DEFAULT_MAX_TEXT_GRAPHEMES);
                Object ccRaw = map.get("characterClass");
                TextCharacterClass cc = ccRaw == null
                        ? TextCharacterClass.PRINT_LATIN_UPPER_DIGITS
                        : TextCharacterClass.valueOf(ccRaw.toString());
                boolean fold = Boolean.TRUE.equals(map.get("uppercaseFold"));
                yield new TextAddonSchema(minG, maxG, cc, fold);
            }
            case NUMBER -> {
                assertAllowedKeys(map, NUMBER_SCHEMA_KEYS, "NUMBER validation schema");
                int minD = readInt(map.get("minDigits"), AddonValidationSchema.MIN_NUMBER_DIGITS);
                int maxD = readInt(map.get("maxDigits"), AddonValidationSchema.MAX_NUMBER_DIGITS);
                yield new NumberAddonSchema(minD, maxD);
            }
            case OPTION_COMPONENT -> {
                assertAllowedKeys(map, Set.of(), "OPTION_COMPONENT validation schema");
                yield ComponentAddonSchema.INSTANCE;
            }
        };
    }

    private ProductAddonConstraints deserializeConstraints(String json) {
        Map<String, Object> map = readMap(json);
        assertAllowedKeys(map, CONSTRAINT_KEYS, "Product add-on constraints");
        boolean required = Boolean.TRUE.equals(map.get("required"));
        Integer maxG = readNullableInt(map.get("maxGraphemesOverride"));
        Object ccRaw = map.get("characterClassOverride");
        TextCharacterClass cc = ccRaw == null ? null : TextCharacterClass.valueOf(ccRaw.toString());
        Integer minD = readNullableInt(map.get("minDigitsOverride"));
        Integer maxD = readNullableInt(map.get("maxDigitsOverride"));
        return new ProductAddonConstraints(required, maxG, cc, minD, maxD);
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = jsonMapper.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Corrupt add-on JSONB persisted in PostgreSQL.", ex);
        }
    }

    private static void assertAllowedKeys(Map<String, Object> map, Set<String> allowed, String label) {
        for (String key : map.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalStateException("Unexpected key '" + key + "' in persisted " + label + ".");
            }
        }
    }

    private static int readInt(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private static Integer readNullableInt(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
