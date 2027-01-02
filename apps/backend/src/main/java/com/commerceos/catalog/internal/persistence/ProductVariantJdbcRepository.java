package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.PackageDimensions;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.ProductVariant.SelectedOption;
import com.commerceos.catalog.domain.VariantInputPolicy.OptionSelectionPair;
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
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC repository for tenant-scoped {@code product_variants} and {@code variant_attribute_values}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class ProductVariantJdbcRepository {

    private static final int MAX_DIMENSIONS_JSON_BYTES = 1024;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public ProductVariantJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public Optional<ProductVariant> findById(UUID tenantId, UUID variantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Optional<ProductVariant> found = jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", variantId)
                .query(this::mapVariantWithoutOptions)
                .optional();
        return found.map(v -> withOptions(tenantId, List.of(v)).getFirst());
    }

    public Optional<ProductVariant> findByProductAndId(UUID tenantId, UUID productId, UUID variantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Optional<ProductVariant> found = jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND product_id = :productId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .param("id", variantId)
                .query(this::mapVariantWithoutOptions)
                .optional();
        return found.map(v -> withOptions(tenantId, List.of(v)).getFirst());
    }

    public Map<UUID, ProductVariant> findByIdsWithoutOptions(UUID tenantId, List<UUID> variantIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (variantIds == null || variantIds.isEmpty()) {
            return Map.of();
        }
        List<ProductVariant> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        """)
                .param("tenantId", tenantId)
                .param("ids", variantIds)
                .query(this::mapVariantWithoutOptions)
                .list();
        Map<UUID, ProductVariant> result = new LinkedHashMap<>(rows.size());
        for (ProductVariant v : rows) {
            result.put(v.id(), v);
        }
        return result;
    }

    public List<ProductVariant> listByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        List<ProductVariant> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND product_id = :productId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapVariantWithoutOptions)
                .list();
        return withOptions(tenantId, rows);
    }

    public List<ProductVariant> lockAllByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        List<ProductVariant> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND product_id = :productId
                        ORDER BY id ASC
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapVariantWithoutOptions)
                .list();
        return withOptions(tenantId, rows);
    }

    public List<ProductVariant> lockForShareByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        List<ProductVariant> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND product_id = :productId
                        ORDER BY id ASC
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(this::mapVariantWithoutOptions)
                .list();
        return withOptions(tenantId, rows);
    }

    public Optional<ProductVariant> lockForShareById(UUID tenantId, UUID variantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("id", variantId)
                .query(this::mapVariantWithoutOptions)
                .optional();
    }

    public Optional<ProductVariant> lockForShareByProductAndId(UUID tenantId, UUID productId, UUID variantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, product_id, sku, option_signature, price_paise,
                               compare_at_paise, currency, active, weight_g, dimensions,
                               version, created_at, updated_at
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId AND product_id = :productId AND id = :id
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .param("id", variantId)
                .query(this::mapVariantWithoutOptions)
                .optional();
    }

    public void insertVariant(ProductVariant variant) {
        tenantTxExecutor.bindCurrentTransactionToTenant(variant.tenantId());
        String dimensionsJson = serializeDimensions(variant.dimensions());
        jdbcClient
                .sql("""
                        INSERT INTO public.product_variants (
                            id, tenant_id, product_id, sku, option_signature, price_paise,
                            compare_at_paise, currency, active, weight_g, dimensions,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :productId, :sku, :optionSignature, :pricePaise,
                            :compareAtPaise, :currency, :active, :weightG, CAST(:dimensions AS jsonb),
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", variant.id())
                .param("tenantId", variant.tenantId())
                .param("productId", variant.productId())
                .param("sku", variant.sku())
                .param("optionSignature", variant.optionSignature())
                .param("pricePaise", variant.pricePaise())
                .param("compareAtPaise", variant.compareAtPaise())
                .param("currency", variant.currency())
                .param("active", variant.active())
                .param("weightG", variant.weightG())
                .param("dimensions", dimensionsJson)
                .param("version", variant.version())
                .param("createdAt", toUtcOffset(variant.createdAt()))
                .param("updatedAt", toUtcOffset(variant.updatedAt()))
                .update();
    }

    public int updateWithVersion(ProductVariant updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        String dimensionsJson = serializeDimensions(updated.dimensions());
        return jdbcClient
                .sql("""
                        UPDATE public.product_variants
                        SET sku = :sku,
                            option_signature = :optionSignature,
                            price_paise = :pricePaise,
                            compare_at_paise = :compareAtPaise,
                            currency = :currency,
                            active = :active,
                            weight_g = :weightG,
                            dimensions = CAST(:dimensions AS jsonb),
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND product_id = :productId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("productId", updated.productId())
                .param("id", updated.id())
                .param("sku", updated.sku())
                .param("optionSignature", updated.optionSignature())
                .param("pricePaise", updated.pricePaise())
                .param("compareAtPaise", updated.compareAtPaise())
                .param("currency", updated.currency())
                .param("active", updated.active())
                .param("weightG", updated.weightG())
                .param("dimensions", dimensionsJson)
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public void replaceVariantOptionSelections(
            UUID tenantId, UUID variantId, List<OptionSelectionPair> selections, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql(
                        "DELETE FROM public.variant_attribute_values WHERE tenant_id = :tenantId AND variant_id = :variantId")
                .param("tenantId", tenantId)
                .param("variantId", variantId)
                .update();
        if (selections == null || selections.isEmpty()) {
            return;
        }
        OffsetDateTime utcNow = toUtcOffset(now);
        for (OptionSelectionPair pair : selections) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.variant_attribute_values (
                                id, tenant_id, variant_id, attribute_id, attribute_value_id,
                                is_variant_axis, created_at
                            ) VALUES (
                                :id, :tenantId, :variantId, :attributeId, :attributeValueId,
                                true, :createdAt
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tenantId", tenantId)
                    .param("variantId", variantId)
                    .param("attributeId", pair.attributeId())
                    .param("attributeValueId", pair.attributeValueId())
                    .param("createdAt", utcNow)
                    .update();
        }
    }

    private List<ProductVariant> withOptions(UUID tenantId, List<ProductVariant> variants) {
        if (variants.isEmpty()) {
            return List.of();
        }
        List<UUID> variantIds = variants.stream().map(ProductVariant::id).toList();
        Map<UUID, List<SelectedOption>> byVariant = new LinkedHashMap<>();
        jdbcClient
                .sql("""
                        SELECT vav.variant_id,
                               a.id AS attribute_id,
                               a.code AS attribute_code,
                               a.label AS attribute_label,
                               av.id AS attribute_value_id,
                               av.code AS value_code,
                               av.label AS value_label
                        FROM public.variant_attribute_values vav
                        INNER JOIN public.attributes a
                            ON a.tenant_id = vav.tenant_id AND a.id = vav.attribute_id
                        INNER JOIN public.attribute_values av
                            ON av.tenant_id = vav.tenant_id AND av.id = vav.attribute_value_id
                        WHERE vav.tenant_id = :tenantId
                          AND vav.variant_id IN (:variantIds)
                        ORDER BY a.code ASC, av.sort_order ASC, av.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("variantIds", variantIds)
                .query(rs -> {
                    UUID varId = rs.getObject("variant_id", UUID.class);
                    SelectedOption option = new SelectedOption(
                            rs.getObject("attribute_id", UUID.class),
                            rs.getString("attribute_code"),
                            rs.getString("attribute_label"),
                            rs.getObject("attribute_value_id", UUID.class),
                            rs.getString("value_code"),
                            rs.getString("value_label"));
                    byVariant.computeIfAbsent(varId, k -> new ArrayList<>()).add(option);
                });
        return variants.stream()
                .map(v -> new ProductVariant(
                        v.id(),
                        v.tenantId(),
                        v.productId(),
                        v.sku(),
                        v.optionSignature(),
                        v.pricePaise(),
                        v.compareAtPaise(),
                        v.currency(),
                        v.active(),
                        v.weightG(),
                        v.dimensions(),
                        byVariant.getOrDefault(v.id(), List.of()),
                        v.version(),
                        v.createdAt(),
                        v.updatedAt()))
                .toList();
    }

    public record VariantMetadataRow(
            UUID variantId,
            UUID productId,
            String productTitle,
            String sku,
            boolean variantActive,
            ProductStatus productStatus) {}

    public Map<UUID, VariantMetadataRow> findVariantMetadataMap(UUID tenantId, List<UUID> variantIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (variantIds == null || variantIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, VariantMetadataRow> result = new LinkedHashMap<>();
        jdbcClient.sql("""
                        SELECT pv.id AS variant_id,
                               pv.product_id,
                               p.title AS product_title,
                               pv.sku,
                               pv.active AS variant_active,
                               p.status AS product_status
                        FROM public.product_variants pv
                        JOIN public.products p
                          ON p.tenant_id = pv.tenant_id AND p.id = pv.product_id
                        WHERE pv.tenant_id = :tenantId
                          AND pv.id IN (:ids)
                        """).param("tenantId", tenantId).param("ids", variantIds).query(rs -> {
            UUID varId = rs.getObject("variant_id", UUID.class);
            result.put(
                    varId,
                    new VariantMetadataRow(
                            varId,
                            rs.getObject("product_id", UUID.class),
                            rs.getString("product_title"),
                            rs.getString("sku"),
                            rs.getBoolean("variant_active"),
                            ProductStatus.valueOf(rs.getString("product_status"))));
        });
        return result;
    }

    private String serializeDimensions(PackageDimensions dimensions) {
        if (dimensions == null) {
            return null;
        }
        try {
            String json = jsonMapper.writeValueAsString(dimensions);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_DIMENSIONS_JSON_BYTES) {
                throw CommerceOsException.validationFailed(
                        "Dimensions payload exceeds maximum size.",
                        List.of(new FieldViolation(
                                "/dimensions",
                                "Dimensions JSON must not exceed " + MAX_DIMENSIONS_JSON_BYTES + " bytes.",
                                "PAYLOAD_TOO_LARGE")));
            }
            return json;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize package dimensions", ex);
        }
    }

    private ProductVariant mapVariantWithoutOptions(ResultSet rs, int rowNum) throws SQLException {
        String rawDim = rs.getString("dimensions");
        PackageDimensions dimensions = null;
        if (rawDim != null) {
            try {
                dimensions = jsonMapper.readValue(rawDim, PackageDimensions.class);
            } catch (JacksonException ex) {
                throw new SQLException("Corrupted variant dimensions JSON in database", ex);
            }
        }
        long compareAtRaw = rs.getLong("compare_at_paise");
        Long compareAt = rs.wasNull() ? null : compareAtRaw;
        return new ProductVariant(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getString("sku"),
                rs.getString("option_signature"),
                rs.getLong("price_paise"),
                compareAt,
                rs.getString("currency"),
                rs.getBoolean("active"),
                rs.getInt("weight_g"),
                dimensions,
                List.of(),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    public int countActiveVariantsByProductId(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("""
                        SELECT COUNT(*)
                        FROM public.product_variants
                        WHERE tenant_id = :tenantId
                          AND product_id = :productId
                          AND active = true
                        """)
                .param("tenantId", tenantId)
                .param("productId", productId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
