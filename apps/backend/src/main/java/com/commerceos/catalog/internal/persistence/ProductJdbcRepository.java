package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.SizeGuideMeasurements;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
 * JDBC repository for tenant-scoped {@code products} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class ProductJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public ProductJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public Optional<Product> findById(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                               country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                               published_at, version, created_at, updated_at
                        FROM public.products
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", productId)
                .query(this::mapProduct)
                .optional();
    }

    public Map<UUID, Product> findByIds(UUID tenantId, List<UUID> productIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        List<Product> rows = jdbcClient
                .sql("""
                        SELECT id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                               country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                               published_at, version, created_at, updated_at
                        FROM public.products
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        """)
                .param("tenantId", tenantId)
                .param("ids", productIds)
                .query(this::mapProduct)
                .list();
        Map<UUID, Product> result = new LinkedHashMap<>(rows.size());
        for (Product product : rows) {
            result.put(product.id(), product);
        }
        return result;
    }

    public Optional<Product> findBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                               country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                               published_at, version, created_at, updated_at
                        FROM public.products
                        WHERE tenant_id = :tenantId AND slug = :slug
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(this::mapProduct)
                .optional();
    }

    public Optional<Product> lockById(UUID tenantId, UUID productId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                               country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                               published_at, version, created_at, updated_at
                        FROM public.products
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", productId)
                .query(this::mapProduct)
                .optional();
    }

    public List<Product> lockForShareByIds(UUID tenantId, List<UUID> sortedProductIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (sortedProductIds == null || sortedProductIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                               country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                               published_at, version, created_at, updated_at
                        FROM public.products
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        ORDER BY id ASC
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("ids", sortedProductIds)
                .query(this::mapProduct)
                .list();
    }

    public List<Product> listKeyset(
            UUID tenantId, ProductStatus statusFilter, Instant cursorCreatedAt, UUID cursorId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                       country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                       published_at, version, created_at, updated_at
                FROM public.products
                WHERE tenant_id = :tenantId
                """);
        if (statusFilter != null) {
            sql.append(" AND status = :status");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (statusFilter != null) {
            spec = spec.param("status", statusFilter.name());
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapProduct).list();
    }

    public void insert(Product product) {
        tenantTxExecutor.bindCurrentTransactionToTenant(product.tenantId());
        String overrideJson = serializeOverride(product.sizeGuideOverride());
        jdbcClient
                .sql("""
                        INSERT INTO public.products (
                            id, tenant_id, title, slug, description, status, tax_class, hsn_code,
                            country_of_origin, cod_allowed, size_guide_id, size_guide_override,
                            published_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :title, :slug, :description, :status, :taxClass, :hsnCode,
                            :countryOfOrigin, :codAllowed, :sizeGuideId, CAST(:sizeGuideOverride AS jsonb),
                            :publishedAt, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", product.id())
                .param("tenantId", product.tenantId())
                .param("title", product.title())
                .param("slug", product.slug())
                .param("description", product.description())
                .param("status", product.status().name())
                .param(
                        "taxClass",
                        product.taxClass() == null ? null : product.taxClass().name())
                .param("hsnCode", product.hsnCode())
                .param("countryOfOrigin", product.countryOfOrigin())
                .param("codAllowed", product.codAllowed())
                .param("sizeGuideId", product.sizeGuideId())
                .param("sizeGuideOverride", overrideJson)
                .param("publishedAt", toUtcOffset(product.publishedAt()))
                .param("version", product.version())
                .param("createdAt", toUtcOffset(product.createdAt()))
                .param("updatedAt", toUtcOffset(product.updatedAt()))
                .update();
    }

    public int updateWithVersion(Product updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        String overrideJson = serializeOverride(updated.sizeGuideOverride());
        return jdbcClient
                .sql("""
                        UPDATE public.products
                        SET title = :title,
                            slug = :slug,
                            description = :description,
                            status = :status,
                            tax_class = :taxClass,
                            hsn_code = :hsnCode,
                            country_of_origin = :countryOfOrigin,
                            cod_allowed = :codAllowed,
                            size_guide_id = :sizeGuideId,
                            size_guide_override = CAST(:sizeGuideOverride AS jsonb),
                            published_at = :publishedAt,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("title", updated.title())
                .param("slug", updated.slug())
                .param("description", updated.description())
                .param("status", updated.status().name())
                .param(
                        "taxClass",
                        updated.taxClass() == null ? null : updated.taxClass().name())
                .param("hsnCode", updated.hsnCode())
                .param("countryOfOrigin", updated.countryOfOrigin())
                .param("codAllowed", updated.codAllowed())
                .param("sizeGuideId", updated.sizeGuideId())
                .param("sizeGuideOverride", overrideJson)
                .param("publishedAt", toUtcOffset(updated.publishedAt()))
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int bumpVersion(UUID tenantId, UUID productId, long expectedVersion, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.products
                        SET version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("id", productId)
                .param("updatedAt", toUtcOffset(now))
                .param("expectedVersion", expectedVersion)
                .update();
    }

    private String serializeOverride(SizeGuideOverride override) {
        if (override == null) {
            return null;
        }
        try {
            String json = jsonMapper.writeValueAsString(override);
            if (json.getBytes(StandardCharsets.UTF_8).length > SizeGuideMeasurements.MAX_JSON_BYTES) {
                throw CommerceOsException.validationFailed(
                        "Size guide override payload exceeds maximum size.",
                        List.of(new FieldViolation(
                                "/sizeGuideOverride",
                                "Override JSON must not exceed " + SizeGuideMeasurements.MAX_JSON_BYTES + " bytes.",
                                "PAYLOAD_TOO_LARGE")));
            }
            return json;
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize size guide override", ex);
        }
    }

    private Product mapProduct(ResultSet rs, int rowNum) throws SQLException {
        String rawTaxClass = rs.getString("tax_class");
        String rawOverride = rs.getString("size_guide_override");
        SizeGuideOverride override = null;
        if (rawOverride != null) {
            try {
                override = jsonMapper.readValue(rawOverride, SizeGuideOverride.class);
            } catch (JacksonException ex) {
                throw new SQLException("Corrupted size guide override JSON in database", ex);
            }
        }
        return new Product(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("title"),
                rs.getString("slug"),
                rs.getString("description"),
                ProductStatus.valueOf(rs.getString("status")),
                rawTaxClass == null ? null : ProductTaxClass.valueOf(rawTaxClass),
                rs.getString("hsn_code"),
                rs.getString("country_of_origin"),
                rs.getBoolean("cod_allowed"),
                rs.getObject("size_guide_id", UUID.class),
                override,
                toInstant(rs.getObject("published_at", OffsetDateTime.class)),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
