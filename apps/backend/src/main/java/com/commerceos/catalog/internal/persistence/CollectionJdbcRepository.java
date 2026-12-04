package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.CatalogCollection;
import com.commerceos.catalog.domain.CollectionStatus;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for tenant-scoped {@code collections} and manually ordered {@code collection_products}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class CollectionJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CollectionJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record CollectionProductEntry(
            UUID productId, String slug, String title, ProductStatus status, int position) {}

    public void insert(CatalogCollection collection) {
        tenantTxExecutor.bindCurrentTransactionToTenant(collection.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.collections (
                            id, tenant_id, slug, title, description, status, revision,
                            published_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :slug, :title, :description, :status, :revision,
                            :publishedAt, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", collection.id())
                .param("tenantId", collection.tenantId())
                .param("slug", collection.slug())
                .param("title", collection.title())
                .param("description", collection.description())
                .param("status", collection.status().name())
                .param("revision", collection.revision())
                .param("publishedAt", toUtcOffset(collection.publishedAt()))
                .param("version", collection.version())
                .param("createdAt", toUtcOffset(collection.createdAt()))
                .param("updatedAt", toUtcOffset(collection.updatedAt()))
                .update();
    }

    public Optional<CatalogCollection> findById(UUID tenantId, UUID collectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, title, description, status, revision,
                               published_at, version, created_at, updated_at
                        FROM public.collections
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", collectionId)
                .query(this::mapCollection)
                .optional();
    }

    public Optional<CatalogCollection> findBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, title, description, status, revision,
                               published_at, version, created_at, updated_at
                        FROM public.collections
                        WHERE tenant_id = :tenantId AND slug = :slug
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(this::mapCollection)
                .optional();
    }

    public Optional<CatalogCollection> lockById(UUID tenantId, UUID collectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, title, description, status, revision,
                               published_at, version, created_at, updated_at
                        FROM public.collections
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", collectionId)
                .query(this::mapCollection)
                .optional();
    }

    public List<CatalogCollection> listKeyset(
            UUID tenantId, CollectionStatus statusFilter, Instant cursorCreatedAt, UUID cursorId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, slug, title, description, status, revision,
                       published_at, version, created_at, updated_at
                FROM public.collections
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
        return spec.param("limit", limitPlusOne).query(this::mapCollection).list();
    }

    public List<CatalogCollection> listPublishedKeyset(
            UUID tenantId, Instant cursorPublishedAt, UUID cursorId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, slug, title, description, status, revision,
                       published_at, version, created_at, updated_at
                FROM public.collections
                WHERE tenant_id = :tenantId AND status = 'PUBLISHED'
                """);
        if (cursorPublishedAt != null && cursorId != null) {
            sql.append(
                    " AND (published_at < :cursorPublishedAt OR (published_at = :cursorPublishedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY published_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (cursorPublishedAt != null && cursorId != null) {
            spec = spec.param("cursorPublishedAt", toUtcOffset(cursorPublishedAt))
                    .param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapCollection).list();
    }

    public Optional<CatalogCollection> findPublishedBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, title, description, status, revision,
                               published_at, version, created_at, updated_at
                        FROM public.collections
                        WHERE tenant_id = :tenantId AND slug = :slug AND status = 'PUBLISHED'
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(this::mapCollection)
                .optional();
    }

    public int updateWithVersion(CatalogCollection updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.collections
                        SET slug = :slug,
                            title = :title,
                            description = :description,
                            status = :status,
                            revision = :revision,
                            published_at = :publishedAt,
                            version = :newVersion,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND id = :id AND version = :expectedVersion
                        """)
                .param("slug", updated.slug())
                .param("title", updated.title())
                .param("description", updated.description())
                .param("status", updated.status().name())
                .param("revision", updated.revision())
                .param("publishedAt", toUtcOffset(updated.publishedAt()))
                .param("newVersion", updated.version())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public void replaceCollectionProducts(UUID tenantId, UUID collectionId, List<UUID> orderedProductIds, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        DELETE FROM public.collection_products
                        WHERE tenant_id = :tenantId AND collection_id = :collectionId
                        """)
                .param("tenantId", tenantId)
                .param("collectionId", collectionId)
                .update();
        if (orderedProductIds == null || orderedProductIds.isEmpty()) {
            return;
        }
        OffsetDateTime createdAt = toUtcOffset(now);
        for (int pos = 0; pos < orderedProductIds.size(); pos++) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.collection_products (
                                id, tenant_id, collection_id, product_id, position, created_at
                            ) VALUES (
                                :id, :tenantId, :collectionId, :productId, :position, :createdAt
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tenantId", tenantId)
                    .param("collectionId", collectionId)
                    .param("productId", orderedProductIds.get(pos))
                    .param("position", pos)
                    .param("createdAt", createdAt)
                    .update();
        }
    }

    public List<CollectionProductEntry> listCollectionProducts(UUID tenantId, UUID collectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT cp.product_id, p.slug, p.title, p.status, cp.position
                        FROM public.collection_products cp
                        JOIN public.products p
                          ON p.tenant_id = cp.tenant_id AND p.id = cp.product_id
                        WHERE cp.tenant_id = :tenantId AND cp.collection_id = :collectionId
                        ORDER BY cp.position ASC, cp.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("collectionId", collectionId)
                .query((rs, rowNum) -> new CollectionProductEntry(
                        rs.getObject("product_id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("title"),
                        ProductStatus.valueOf(rs.getString("status")),
                        rs.getInt("position")))
                .list();
    }

    public Map<UUID, Set<UUID>> findPublishedCollectionIdsByProductIds(UUID tenantId, List<UUID> productIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Set<UUID>> grouped = new LinkedHashMap<>();
        jdbcClient
                .sql("""
                        SELECT cp.product_id, cp.collection_id
                        FROM public.collection_products cp
                        JOIN public.collections c
                          ON c.tenant_id = cp.tenant_id AND c.id = cp.collection_id
                        WHERE cp.tenant_id = :tenantId
                          AND cp.product_id IN (:productIds)
                          AND c.status = 'PUBLISHED'
                        """)
                .param("tenantId", tenantId)
                .param("productIds", productIds)
                .query(rs -> {
                    UUID pid = rs.getObject("product_id", UUID.class);
                    UUID cid = rs.getObject("collection_id", UUID.class);
                    grouped.computeIfAbsent(pid, k -> new LinkedHashSet<>()).add(cid);
                });
        return grouped;
    }

    public Set<UUID> findExistingNonArchivedIds(UUID tenantId, List<UUID> collectionIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (collectionIds == null || collectionIds.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(jdbcClient
                .sql("""
                        SELECT id
                        FROM public.collections
                        WHERE tenant_id = :tenantId
                          AND id IN (:ids)
                          AND status <> 'ARCHIVED'
                        """)
                .param("tenantId", tenantId)
                .param("ids", collectionIds)
                .query(UUID.class)
                .list());
    }

    private CatalogCollection mapCollection(ResultSet rs, int rowNum) throws SQLException {
        OffsetDateTime pubAt = rs.getObject("published_at", OffsetDateTime.class);
        return new CatalogCollection(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("slug"),
                rs.getString("title"),
                rs.getString("description"),
                CollectionStatus.valueOf(rs.getString("status")),
                rs.getLong("revision"),
                pubAt == null ? null : pubAt.toInstant(),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
