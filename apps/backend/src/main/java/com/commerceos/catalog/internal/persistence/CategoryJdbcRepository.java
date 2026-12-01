package com.commerceos.catalog.internal.persistence;

import com.commerceos.catalog.domain.Category;
import com.commerceos.catalog.domain.CategoryInputPolicy;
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
 * JDBC repository for tenant-scoped acyclic {@code categories} and {@code product_categories}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class CategoryJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CategoryJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record AncestorChainEntry(UUID id, int depth, boolean cycleDetected) {}

    public record VisibleCategoryNode(UUID id, UUID parentId, String slug, String title, int sortOrder, int depth) {}

    public void insert(Category category) {
        tenantTxExecutor.bindCurrentTransactionToTenant(category.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.categories (
                            id, tenant_id, parent_id, slug, title, sort_order, active,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :parentId, :slug, :title, :sortOrder, :active,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", category.id())
                .param("tenantId", category.tenantId())
                .param("parentId", category.parentId())
                .param("slug", category.slug())
                .param("title", category.title())
                .param("sortOrder", category.sortOrder())
                .param("active", category.active())
                .param("version", category.version())
                .param("createdAt", toUtcOffset(category.createdAt()))
                .param("updatedAt", toUtcOffset(category.updatedAt()))
                .update();
    }

    public Optional<Category> findById(UUID tenantId, UUID categoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, parent_id, slug, title, sort_order, active,
                               version, created_at, updated_at
                        FROM public.categories
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", categoryId)
                .query(this::mapCategory)
                .optional();
    }

    public Optional<Category> findBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, parent_id, slug, title, sort_order, active,
                               version, created_at, updated_at
                        FROM public.categories
                        WHERE tenant_id = :tenantId AND slug = :slug
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(this::mapCategory)
                .optional();
    }

    public Optional<Category> lockById(UUID tenantId, UUID categoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, parent_id, slug, title, sort_order, active,
                               version, created_at, updated_at
                        FROM public.categories
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", categoryId)
                .query(this::mapCategory)
                .optional();
    }

    public List<Category> lockForShareByIds(UUID tenantId, List<UUID> sortedIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (sortedIds == null || sortedIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, parent_id, slug, title, sort_order, active,
                               version, created_at, updated_at
                        FROM public.categories
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        ORDER BY id ASC
                        FOR SHARE
                        """)
                .param("tenantId", tenantId)
                .param("ids", sortedIds)
                .query(this::mapCategory)
                .list();
    }

    public List<Category> listKeyset(
            UUID tenantId,
            UUID parentIdFilter,
            boolean rootOnly,
            Boolean activeFilter,
            Instant cursorCreatedAt,
            UUID cursorId,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, parent_id, slug, title, sort_order, active,
                       version, created_at, updated_at
                FROM public.categories
                WHERE tenant_id = :tenantId
                """);
        if (rootOnly) {
            sql.append(" AND parent_id IS NULL");
        } else if (parentIdFilter != null) {
            sql.append(" AND parent_id = :parentId");
        }
        if (activeFilter != null) {
            sql.append(" AND active = :active");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(" AND (created_at < :cursorCreatedAt OR (created_at = :cursorCreatedAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (!rootOnly && parentIdFilter != null) {
            spec = spec.param("parentId", parentIdFilter);
        }
        if (activeFilter != null) {
            spec = spec.param("active", activeFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapCategory).list();
    }

    public int updateWithVersion(Category updated, long expectedVersion) {
        tenantTxExecutor.bindCurrentTransactionToTenant(updated.tenantId());
        return jdbcClient
                .sql("""
                        UPDATE public.categories
                        SET parent_id = :parentId,
                            slug = :slug,
                            title = :title,
                            sort_order = :sortOrder,
                            active = :active,
                            version = :newVersion,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND id = :id AND version = :expectedVersion
                        """)
                .param("parentId", updated.parentId())
                .param("slug", updated.slug())
                .param("title", updated.title())
                .param("sortOrder", updated.sortOrder())
                .param("active", updated.active())
                .param("newVersion", updated.version())
                .param("updatedAt", toUtcOffset(updated.updatedAt()))
                .param("tenantId", updated.tenantId())
                .param("id", updated.id())
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public List<AncestorChainEntry> inspectAncestors(UUID tenantId, UUID candidateParentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH RECURSIVE ancestors AS (
                            SELECT id, parent_id, 1 AS depth, ARRAY[id] AS path, false AS cycle_detected
                            FROM public.categories
                            WHERE tenant_id = :tenantId AND id = :parentId
                            UNION ALL
                            SELECT c.id, c.parent_id, a.depth + 1, a.path || c.id, c.id = ANY(a.path)
                            FROM public.categories c
                            JOIN ancestors a ON c.tenant_id = :tenantId AND c.id = a.parent_id
                            WHERE NOT a.cycle_detected AND a.depth < :maxTraversalDepth
                        )
                        SELECT id, depth, cycle_detected FROM ancestors
                        """)
                .param("tenantId", tenantId)
                .param("parentId", candidateParentId)
                .param("maxTraversalDepth", CategoryInputPolicy.MAX_TREE_DEPTH + 2)
                .query((rs, rowNum) -> new AncestorChainEntry(
                        rs.getObject("id", UUID.class), rs.getInt("depth"), rs.getBoolean("cycle_detected")))
                .list();
    }

    public int inspectSubtreeMaxRelativeDepth(UUID tenantId, UUID rootCategoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer maxDepth = jdbcClient
                .sql("""
                        WITH RECURSIVE sub AS (
                            SELECT id, 1 AS depth, ARRAY[id] AS path, false AS cycle_detected
                            FROM public.categories
                            WHERE tenant_id = :tenantId AND id = :rootId
                            UNION ALL
                            SELECT c.id, s.depth + 1, s.path || c.id, c.id = ANY(s.path)
                            FROM public.categories c
                            JOIN sub s ON c.tenant_id = :tenantId AND c.parent_id = s.id
                            WHERE NOT s.cycle_detected AND s.depth < :maxTraversalDepth
                        )
                        SELECT COALESCE(MAX(depth), 1) FROM sub
                        """)
                .param("tenantId", tenantId)
                .param("rootId", rootCategoryId)
                .param("maxTraversalDepth", CategoryInputPolicy.MAX_TREE_DEPTH + 2)
                .query(Integer.class)
                .single();
        return maxDepth != null ? maxDepth : 1;
    }

    public void replaceProductCategories(UUID tenantId, UUID productId, List<UUID> categoryIds, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("DELETE FROM public.product_categories WHERE tenant_id = :tenantId AND product_id = :productId")
                .param("tenantId", tenantId)
                .param("productId", productId)
                .update();
        if (categoryIds == null || categoryIds.isEmpty()) {
            return;
        }
        OffsetDateTime createdAt = toUtcOffset(now);
        for (UUID categoryId : categoryIds) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_categories (id, tenant_id, product_id, category_id, created_at)
                            VALUES (:id, :tenantId, :productId, :categoryId, :createdAt)
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tenantId", tenantId)
                    .param("productId", productId)
                    .param("categoryId", categoryId)
                    .param("createdAt", createdAt)
                    .update();
        }
    }

    public List<Category> findProductCategories(UUID tenantId, UUID productId) {
        return findProductCategoriesByProductIds(tenantId, List.of(productId)).getOrDefault(productId, List.of());
    }

    public Map<UUID, List<Category>> findProductCategoriesByProductIds(UUID tenantId, List<UUID> productIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (productIds == null || productIds.isEmpty()) {
            return Map.of();
        }
        List<ProductCategoryRow> rows = jdbcClient
                .sql("""
                        SELECT pc.product_id,
                               c.id, c.tenant_id, c.parent_id, c.slug, c.title, c.sort_order, c.active,
                               c.version, c.created_at, c.updated_at
                        FROM public.product_categories pc
                        JOIN public.categories c
                          ON c.tenant_id = pc.tenant_id AND c.id = pc.category_id
                        WHERE pc.tenant_id = :tenantId AND pc.product_id IN (:productIds)
                        ORDER BY c.sort_order ASC, c.title ASC, c.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("productIds", productIds)
                .query((rs, rowNum) ->
                        new ProductCategoryRow(rs.getObject("product_id", UUID.class), mapCategory(rs, rowNum)))
                .list();
        Map<UUID, List<Category>> grouped = new LinkedHashMap<>();
        for (ProductCategoryRow row : rows) {
            grouped.computeIfAbsent(row.productId(), k -> new ArrayList<>()).add(row.category());
        }
        return grouped;
    }

    public List<VisibleCategoryNode> findPublicVisibleCategories(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH RECURSIVE visible AS (
                            SELECT id, parent_id, slug, title, sort_order, 1 AS depth
                            FROM public.categories
                            WHERE tenant_id = :tenantId AND parent_id IS NULL AND active = true
                            UNION ALL
                            SELECT c.id, c.parent_id, c.slug, c.title, c.sort_order, v.depth + 1
                            FROM public.categories c
                            JOIN visible v ON c.tenant_id = :tenantId AND c.parent_id = v.id
                            WHERE c.active = true AND v.depth < :maxDepth
                        )
                        SELECT id, parent_id, slug, title, sort_order, depth
                        FROM visible
                        ORDER BY depth ASC, sort_order ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("maxDepth", CategoryInputPolicy.MAX_TREE_DEPTH)
                .query((rs, rowNum) -> new VisibleCategoryNode(
                        rs.getObject("id", UUID.class),
                        rs.getObject("parent_id", UUID.class),
                        rs.getString("slug"),
                        rs.getString("title"),
                        rs.getInt("sort_order"),
                        rs.getInt("depth")))
                .list();
    }

    public List<UUID> findVisibleSubtreeCategoryIdsBySlug(UUID tenantId, String categorySlug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH RECURSIVE visible AS (
                            SELECT id, parent_id, slug, 1 AS depth
                            FROM public.categories
                            WHERE tenant_id = :tenantId AND parent_id IS NULL AND active = true
                            UNION ALL
                            SELECT c.id, c.parent_id, c.slug, v.depth + 1
                            FROM public.categories c
                            JOIN visible v ON c.tenant_id = :tenantId AND c.parent_id = v.id
                            WHERE c.active = true AND v.depth < :maxDepth
                        ),
                        subtree AS (
                            SELECT id, depth
                            FROM visible
                            WHERE slug = :slug
                            UNION ALL
                            SELECT v.id, v.depth
                            FROM visible v
                            JOIN subtree s ON v.parent_id = s.id
                        )
                        SELECT id FROM subtree
                        ORDER BY depth ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("maxDepth", CategoryInputPolicy.MAX_TREE_DEPTH)
                .param("slug", categorySlug)
                .query((rs, rowNum) -> rs.getObject("id", UUID.class))
                .list();
    }

    public boolean isCategorySubtreeActive(UUID tenantId, UUID categoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean active = jdbcClient
                .sql("""
                        WITH RECURSIVE ancestors AS (
                            SELECT id, parent_id, active, 1 AS depth
                            FROM public.categories
                            WHERE tenant_id = :tenantId AND id = :categoryId
                            UNION ALL
                            SELECT c.id, c.parent_id, c.active, a.depth + 1
                            FROM public.categories c
                            JOIN ancestors a ON c.tenant_id = :tenantId AND c.id = a.parent_id
                            WHERE a.depth < :maxDepth
                        )
                        SELECT EXISTS (SELECT 1 FROM ancestors WHERE id = :categoryId)
                           AND NOT EXISTS (SELECT 1 FROM ancestors WHERE active = false)
                        """)
                .param("tenantId", tenantId)
                .param("categoryId", categoryId)
                .param("maxDepth", CategoryInputPolicy.MAX_TREE_DEPTH + 1)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(active);
    }

    private Category mapCategory(ResultSet rs, int rowNum) throws SQLException {
        return new Category(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("parent_id", UUID.class),
                rs.getString("slug"),
                rs.getString("title"),
                rs.getInt("sort_order"),
                rs.getBoolean("active"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private record ProductCategoryRow(UUID productId, Category category) {}

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
