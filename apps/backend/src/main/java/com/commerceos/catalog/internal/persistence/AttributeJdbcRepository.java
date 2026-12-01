package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeType;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.catalog.domain.ProductAttributeAssignment;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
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

/**
 * JDBC repository for tenant-scoped {@code attributes} and {@code attribute_values}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class AttributeJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public AttributeJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insertAttribute(AttributeDefinition attribute) {
        tenantTxExecutor.bindCurrentTransactionToTenant(attribute.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.attributes (
                            id, tenant_id, code, label, type, filterable, variant_axis,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :code, :label, :type, :filterable, :variantAxis,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", attribute.id())
                .param("tenantId", attribute.tenantId())
                .param("code", attribute.code())
                .param("label", attribute.label())
                .param("type", attribute.type().name())
                .param("filterable", attribute.filterable())
                .param("variantAxis", attribute.variantAxis())
                .param("version", attribute.version())
                .param("createdAt", toUtcOffset(attribute.createdAt()))
                .param("updatedAt", toUtcOffset(attribute.updatedAt()))
                .update();
    }

    public Optional<AttributeDefinition> findAttributeById(UUID tenantId, UUID attributeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, label, type, filterable, variant_axis,
                               version, created_at, updated_at
                        FROM public.attributes
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", attributeId)
                .query(this::mapAttribute)
                .optional();
    }

    public Optional<AttributeDefinition> lockAttributeById(UUID tenantId, UUID attributeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, label, type, filterable, variant_axis,
                               version, created_at, updated_at
                        FROM public.attributes
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", attributeId)
                .query(this::mapAttribute)
                .optional();
    }

    public List<AttributeDefinition> lockAttributesForShare(UUID tenantId, List<UUID> sortedAttributeIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (sortedAttributeIds == null || sortedAttributeIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, label, type, filterable, variant_axis,
                               version, created_at, updated_at
                        FROM public.attributes
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        ORDER BY id ASC
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("ids", sortedAttributeIds)
                .query(this::mapAttribute)
                .list();
    }

    public List<AttributeDefinition> listKeyset(
            UUID tenantId, Boolean variantAxisFilter, Instant cursorCreatedAt, UUID cursorId, int limitPlusOne) {
        return listKeyset(tenantId, variantAxisFilter, null, cursorCreatedAt, cursorId, limitPlusOne);
    }

    public List<AttributeDefinition> listKeyset(
            UUID tenantId,
            Boolean variantAxisFilter,
            Boolean filterableFilter,
            Instant cursorCreatedAt,
            UUID cursorId,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, code, label, type, filterable, variant_axis,
                       version, created_at, updated_at
                FROM public.attributes
                WHERE tenant_id = :tenantId
                """);
        if (variantAxisFilter != null) {
            sql.append(" AND variant_axis = :variantAxis");
        }
        if (filterableFilter != null) {
            sql.append(" AND filterable = :filterable");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (variantAxisFilter != null) {
            spec = spec.param("variantAxis", variantAxisFilter);
        }
        if (filterableFilter != null) {
            spec = spec.param("filterable", filterableFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapAttribute).list();
    }

    public Optional<AttributeDefinition> findAttributeByCode(UUID tenantId, String code) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, label, type, filterable, variant_axis,
                               version, created_at, updated_at
                        FROM public.attributes
                        WHERE tenant_id = :tenantId AND code = :code
                        """)
                .param("tenantId", tenantId)
                .param("code", code)
                .query(this::mapAttribute)
                .optional();
    }

    public int updateAttributeWithVersion(AttributeDefinition updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.attributes
                        SET label = :label,
                            filterable = :filterable,
                            variant_axis = :variantAxis,
                            version = :newVersion,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND id = :id AND version = :expectedVersion
                        """)
                .param("label", updated.label())
                .param("filterable", updated.filterable())
                .param("variantAxis", updated.variantAxis())
                .param("newVersion", updated.version())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public Optional<AttributeValue> lockAttributeValueById(UUID tenantId, UUID attributeId, UUID valueId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, attribute_id, code, label, sort_order,
                               version, created_at, updated_at
                        FROM public.attribute_values
                        WHERE tenant_id = :tenantId AND attribute_id = :attributeId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("attributeId", attributeId)
                .param("id", valueId)
                .query(this::mapAttributeValue)
                .optional();
    }

    public int updateAttributeValueWithVersion(AttributeValue updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.attribute_values
                        SET label = :label,
                            sort_order = :sortOrder,
                            version = :newVersion,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND attribute_id = :attributeId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("label", updated.label())
                .param("sortOrder", updated.sortOrder())
                .param("newVersion", updated.version())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("attributeId", updated.attributeId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public boolean hasVariantReferences(UUID tenantId, UUID attributeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM public.variant_attribute_values
                            WHERE tenant_id = :tenantId AND attribute_id = :attributeId
                        )
                        """)
                .param("tenantId", tenantId)
                .param("attributeId", attributeId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public boolean hasProductReferences(UUID tenantId, UUID attributeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM public.product_attribute_values
                            WHERE tenant_id = :tenantId AND attribute_id = :attributeId
                        )
                        """)
                .param("tenantId", tenantId)
                .param("attributeId", attributeId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public record ProductAttributeValueLink(UUID attributeId, UUID attributeValueId) {}

    public void replaceProductAttributeValues(
            UUID tenantId, UUID productId, List<ProductAttributeValueLink> links, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql(
                        "DELETE FROM public.product_attribute_values WHERE tenant_id = :tenantId AND product_id = :productId")
                .param("tenantId", tenantId)
                .param("productId", productId)
                .update();
        if (links == null || links.isEmpty()) {
            return;
        }
        OffsetDateTime createdAt = toUtcOffset(now);
        for (ProductAttributeValueLink link : links) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_attribute_values (
                                id, tenant_id, product_id, attribute_id, attribute_value_id, is_variant_axis, created_at
                            ) VALUES (
                                :id, :tenantId, :productId, :attributeId, :attributeValueId, false, :createdAt
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tenantId", tenantId)
                    .param("productId", productId)
                    .param("attributeId", link.attributeId())
                    .param("attributeValueId", link.attributeValueId())
                    .param("createdAt", createdAt)
                    .update();
        }
    }

    public List<ProductAttributeAssignment> findProductAttributes(UUID tenantId, UUID productId) {
        return findProductAttributesByProductIds(tenantId, List.of(productId)).getOrDefault(productId, List.of());
    }

    public Map<UUID, List<ProductAttributeAssignment>> findProductAttributesByProductIds(
            UUID tenantId, List<UUID> productIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        List<ProductAttributeAssignmentRow> rows = jdbcClient
                .sql("""
                        SELECT pav.product_id,
                               a.id AS attribute_id,
                               a.code AS attribute_code,
                               a.label AS attribute_label,
                               a.type AS attribute_type,
                               a.filterable,
                               av.id AS attribute_value_id,
                               av.code AS value_code,
                               av.label AS value_label
                        FROM public.product_attribute_values pav
                        JOIN public.attributes a
                          ON a.tenant_id = pav.tenant_id AND a.id = pav.attribute_id
                        JOIN public.attribute_values av
                          ON av.tenant_id = pav.tenant_id
                         AND av.attribute_id = pav.attribute_id
                         AND av.id = pav.attribute_value_id
                        WHERE pav.tenant_id = :tenantId AND pav.product_id IN (:productIds)
                        ORDER BY a.code ASC, av.sort_order ASC, av.code ASC
                        """)
                .param("tenantId", tenantId)
                .param("productIds", productIds)
                .query((rs, rowNum) -> new ProductAttributeAssignmentRow(
                        rs.getObject("product_id", UUID.class),
                        new ProductAttributeAssignment(
                                rs.getObject("attribute_id", UUID.class),
                                rs.getString("attribute_code"),
                                rs.getString("attribute_label"),
                                AttributeType.valueOf(rs.getString("attribute_type")),
                                rs.getBoolean("filterable"),
                                rs.getObject("attribute_value_id", UUID.class),
                                rs.getString("value_code"),
                                rs.getString("value_label"))))
                .list();
        Map<UUID, List<ProductAttributeAssignment>> grouped = new LinkedHashMap<>();
        for (ProductAttributeAssignmentRow row : rows) {
            grouped.computeIfAbsent(row.productId(), k -> new ArrayList<>()).add(row.assignment());
        }
        return grouped;
    }

    public List<AttributeDefinition> findFilterableAttributesWithValues(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, code, label, type, filterable, variant_axis,
                               version, created_at, updated_at
                        FROM public.attributes
                        WHERE tenant_id = :tenantId AND filterable = true
                        ORDER BY code ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .query(this::mapAttribute)
                .list();
    }

    private record ProductAttributeAssignmentRow(UUID productId, ProductAttributeAssignment assignment) {}

    public void insertAttributeValue(AttributeValue value) {
        tenantTxExecutor.bindCurrentTransactionToTenant(value.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.attribute_values (
                            id, tenant_id, attribute_id, code, label, sort_order,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :attributeId, :code, :label, :sortOrder,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", value.id())
                .param("tenantId", value.tenantId())
                .param("attributeId", value.attributeId())
                .param("code", value.code())
                .param("label", value.label())
                .param("sortOrder", value.sortOrder())
                .param("version", value.version())
                .param("createdAt", toUtcOffset(value.createdAt()))
                .param("updatedAt", toUtcOffset(value.updatedAt()))
                .update();
    }

    public List<AttributeValue> findValuesByAttributeId(UUID tenantId, UUID attributeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, attribute_id, code, label, sort_order,
                               version, created_at, updated_at
                        FROM public.attribute_values
                        WHERE tenant_id = :tenantId AND attribute_id = :attributeId
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("attributeId", attributeId)
                .query(this::mapAttributeValue)
                .list();
    }

    public List<AttributeValue> findValuesByAttributeIds(UUID tenantId, List<UUID> attributeIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (attributeIds == null || attributeIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, attribute_id, code, label, sort_order,
                               version, created_at, updated_at
                        FROM public.attribute_values
                        WHERE tenant_id = :tenantId AND attribute_id IN (:attributeIds)
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("attributeIds", attributeIds)
                .query(this::mapAttributeValue)
                .list();
    }

    public List<AttributeValue> findValuesByIds(UUID tenantId, List<UUID> valueIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (valueIds == null || valueIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, attribute_id, code, label, sort_order,
                               version, created_at, updated_at
                        FROM public.attribute_values
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        ORDER BY id ASC
                        """)
                .param("tenantId", tenantId)
                .param("ids", valueIds)
                .query(this::mapAttributeValue)
                .list();
    }

    private AttributeDefinition mapAttribute(ResultSet rs, int rowNum) throws SQLException {
        return new AttributeDefinition(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("code"),
                rs.getString("label"),
                AttributeType.valueOf(rs.getString("type")),
                rs.getBoolean("filterable"),
                rs.getBoolean("variant_axis"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private AttributeValue mapAttributeValue(ResultSet rs, int rowNum) throws SQLException {
        return new AttributeValue(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("attribute_id", UUID.class),
                rs.getString("code"),
                rs.getString("label"),
                rs.getInt("sort_order"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
