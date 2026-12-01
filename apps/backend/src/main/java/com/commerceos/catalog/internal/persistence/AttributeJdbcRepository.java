package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeType;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (variantAxisFilter != null) {
            spec = spec.param("variantAxis", variantAxisFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapAttribute).list();
    }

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
