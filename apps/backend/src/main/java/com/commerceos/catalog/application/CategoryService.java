package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogCategoryDtos.CategoryPageResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.CategoryResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.CreateCategoryRequest;
import com.commerceos.catalog.application.CatalogCategoryDtos.UpdateCategoryRequest;
import com.commerceos.catalog.domain.Category;
import com.commerceos.catalog.domain.CategoryInputPolicy;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedCursor;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository.AncestorChainEntry;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository.VisibleCategoryNode;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service managing hierarchical tenant-scoped categories with serialized recursive-CTE
 * cycle prevention, bounded tree depth, ancestor-propagated visibility, and search-index sync.
 */
@Service
public class CategoryService {

    private static final String CURSOR_SCOPE = "CATEGORIES";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final CategoryJdbcRepository categoryRepository;
    private final ProductSearchRepository searchRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogCursorCodec cursorCodec;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public CategoryService(
            MerchantAuthorizationGuard authorizationGuard,
            CategoryJdbcRepository categoryRepository,
            ProductSearchRepository searchRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogCursorCodec cursorCodec,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.categoryRepository = Objects.requireNonNull(categoryRepository, "categoryRepository must not be null");
        this.searchRepository = Objects.requireNonNull(searchRepository, "searchRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public CategoryPageResponse listCategories(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID parentId,
            Boolean rootOnly,
            Boolean activeFilter,
            String cursor,
            Integer limit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        boolean roots = Boolean.TRUE.equals(rootOnly);
        if (roots && parentId != null) {
            throw CommerceOsException.validationFailed(
                    "Conflicting category filter parameters.",
                    List.of(new FieldViolation(
                            "/parentId", "parentId cannot be combined with rootOnly=true.", "CONFLICTING_FILTERS")));
        }
        int pageSize = normalizeLimit(limit);
        String filterFingerprint = "parentId=" + parentId + ";rootOnly=" + roots + ";active=" + activeFilter;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<Category> rows = categoryRepository.listKeyset(
                    tenantId,
                    parentId,
                    roots,
                    activeFilter,
                    decoded == null ? null : decoded.createdAt(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<Category> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            Set<UUID> visibleIds = categoryRepository.findPublicVisibleCategories(tenantId).stream()
                    .map(VisibleCategoryNode::id)
                    .collect(Collectors.toSet());
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            CURSOR_SCOPE,
                            filterFingerprint,
                            pageItems.getLast().createdAt(),
                            pageItems.getLast().id())
                    : null;
            return new CategoryPageResponse(
                    pageItems.stream()
                            .map(c -> toResponse(c, visibleIds.contains(c.id())))
                            .toList(),
                    nextCursor,
                    hasMore);
        });
    }

    public CategoryResponse getCategory(AuthenticatedActor actor, UUID tenantId, UUID categoryId) {
        Objects.requireNonNull(categoryId, "categoryId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Category category = categoryRepository
                    .findById(tenantId, categoryId)
                    .orElseThrow(() -> CommerceOsException.notFound("Category was not found."));
            boolean effectiveActive = categoryRepository.isCategorySubtreeActive(tenantId, categoryId);
            return toResponse(category, effectiveActive);
        });
    }

    public CategoryResponse createCategory(AuthenticatedActor actor, UUID tenantId, CreateCategoryRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        List<FieldViolation> violations = new ArrayList<>();
        String slug = CategoryInputPolicy.normalizeCategorySlug(request.slug(), "/slug", violations);
        String title = CategoryInputPolicy.normalizeCategoryTitle(request.title(), "/title", violations);
        int sortOrder = request.sortOrder() == null ? 0 : request.sortOrder();
        if (sortOrder < 0) {
            violations.add(new FieldViolation("/sortOrder", "Sort order must be >= 0.", "OUT_OF_RANGE"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Category validation failed.", violations);
        }
        boolean active = request.active() == null || request.active();
        UUID categoryId = UUID.randomUUID();

        return txTemplate.execute(status -> {
            // Tenant lock serializes concurrent tree mutations inside this workspace.
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);

            assertValidHierarchyPlacement(tenantId, categoryId, request.parentId(), 1);

            Category category = new Category(
                    categoryId, tenantId, request.parentId(), slug, title, sortOrder, active, 1L, now, now);
            try {
                categoryRepository.insert(category);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A category with this slug already exists in this workspace.");
            }
            boolean effectiveActive = categoryRepository.isCategorySubtreeActive(tenantId, categoryId);
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "CATEGORY_CREATED",
                    categoryId,
                    Map.of(
                            "slug", category.slug(),
                            "active", category.active(),
                            "hasParent", category.parentId() != null),
                    now);
            return toResponse(category, effectiveActive);
        });
    }

    private Category prepareUpdatedCategory(
            UUID tenantId, Category existing, UpdateCategoryRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();
        String nextSlug = request.slug() != null
                ? CategoryInputPolicy.normalizeCategorySlug(request.slug(), "/slug", violations)
                : existing.slug();
        String nextTitle = request.title() != null
                ? CategoryInputPolicy.normalizeCategoryTitle(request.title(), "/title", violations)
                : existing.title();
        int nextSortOrder = request.sortOrder() != null ? request.sortOrder() : existing.sortOrder();
        if (nextSortOrder < 0) {
            violations.add(new FieldViolation("/sortOrder", "Sort order must be >= 0.", "OUT_OF_RANGE"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Category validation failed.", violations);
        }

        UUID nextParentId = resolveNextParentId(existing.parentId(), request);
        if (!Objects.equals(nextParentId, existing.parentId()) && nextParentId != null) {
            int subtreeDepth = categoryRepository.inspectSubtreeMaxRelativeDepth(tenantId, existing.id());
            assertValidHierarchyPlacement(tenantId, existing.id(), nextParentId, subtreeDepth);
        }

        boolean nextActive = request.active() != null ? request.active() : existing.active();
        return new Category(
                existing.id(),
                existing.tenantId(),
                nextParentId,
                nextSlug,
                nextTitle,
                nextSortOrder,
                nextActive,
                existing.version() + 1L,
                existing.createdAt(),
                now);
    }

    public CategoryResponse updateCategory(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID categoryId,
            long expectedVersion,
            UpdateCategoryRequest request) {
        Objects.requireNonNull(categoryId, "categoryId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            // Acquiring tenants FOR UPDATE before reading ancestors serializes opposing moves (A->B vs B->A).
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);

            Category existing = categoryRepository
                    .lockById(tenantId, categoryId)
                    .orElseThrow(() -> CommerceOsException.notFound("Category was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Category ETag version mismatch; reload and retry.");
            }

            Category updated = prepareUpdatedCategory(tenantId, existing, request, now);

            try {
                int rows = categoryRepository.updateWithVersion(updated, expectedVersion);
                if (rows != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent category modification detected.");
                }
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A category with this slug already exists in this workspace.");
            }

            boolean parentChanged = !Objects.equals(existing.parentId(), updated.parentId());
            if (!Objects.equals(existing.title(), updated.title())) {
                searchRepository.refreshSearchVectorsForCategory(tenantId, categoryId);
            }

            String action = resolveUpdateAuditAction(existing, updated, parentChanged);
            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("slug", updated.slug());
            auditMeta.put("active", updated.active());
            auditMeta.put("version", updated.version());
            if (parentChanged) {
                auditMeta.put(
                        "parentId",
                        updated.parentId() == null ? "ROOT" : updated.parentId().toString());
            }
            recordAudit(tenantId, workspace.merchantUserId(), action, categoryId, auditMeta, now);

            boolean effectiveActive = categoryRepository.isCategorySubtreeActive(tenantId, categoryId);
            return toResponse(updated, effectiveActive);
        });
    }

    private void assertValidHierarchyPlacement(
            UUID tenantId, UUID categoryId, UUID candidateParentId, int subtreeRelativeDepth) {
        if (candidateParentId == null) {
            return;
        }
        if (categoryId.equals(candidateParentId)) {
            throw CommerceOsException.validationFailed(
                    "Category hierarchy cannot reference itself.",
                    List.of(new FieldViolation(
                            "/parentId", "A category cannot be its own parent.", "CATEGORY_SELF_PARENT")));
        }
        List<AncestorChainEntry> chain = categoryRepository.inspectAncestors(tenantId, candidateParentId);
        if (chain.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Referenced parent category was not found.",
                    List.of(new FieldViolation(
                            "/parentId", "Parent category does not exist in this workspace.", "PARENT_NOT_FOUND")));
        }
        int maxAncestorDepth = 0;
        for (AncestorChainEntry entry : chain) {
            if (entry.cycleDetected() || categoryId.equals(entry.id())) {
                throw CommerceOsException.validationFailed(
                        "Category hierarchy change would introduce a cycle.",
                        List.of(new FieldViolation(
                                "/parentId",
                                "Moving category under its own descendant is prohibited.",
                                "CATEGORY_CYCLE_DETECTED")));
            }
            if (entry.depth() > maxAncestorDepth) {
                maxAncestorDepth = entry.depth();
            }
        }
        if (maxAncestorDepth + subtreeRelativeDepth > CategoryInputPolicy.MAX_TREE_DEPTH) {
            throw CommerceOsException.validationFailed(
                    "Category hierarchy exceeds maximum supported depth.",
                    List.of(new FieldViolation(
                            "/parentId",
                            "Category tree depth cannot exceed " + CategoryInputPolicy.MAX_TREE_DEPTH + " levels.",
                            "CATEGORY_MAX_DEPTH_EXCEEDED")));
        }
    }

    private static UUID resolveNextParentId(UUID currentParentId, UpdateCategoryRequest request) {
        if (Boolean.TRUE.equals(request.clearParent())) {
            return null;
        }
        return request.parentId() != null ? request.parentId() : currentParentId;
    }

    private static String resolveUpdateAuditAction(Category existing, Category updated, boolean parentChanged) {
        if (existing.active() != updated.active()) {
            return updated.active() ? "CATEGORY_ACTIVATED" : "CATEGORY_DEACTIVATED";
        }
        if (parentChanged) {
            return "CATEGORY_MOVED";
        }
        return "CATEGORY_UPDATED";
    }

    public static CategoryResponse toResponse(Category c, boolean effectiveActive) {
        return new CategoryResponse(
                c.id(),
                c.parentId(),
                c.slug(),
                c.title(),
                c.sortOrder(),
                c.active(),
                effectiveActive,
                c.version(),
                c.createdAt(),
                c.updatedAt());
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, UUID categoryId, Map<String, Object> meta, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "category:" + categoryId,
                AuditResult.SUCCESS,
                meta,
                now,
                MDC.get("traceId")));
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw CommerceOsException.validationFailed(
                    "Page size limit is out of bounds.",
                    List.of(new FieldViolation(
                            "/limit", "Limit must be between 1 and " + MAX_PAGE_SIZE + ".", "OUT_OF_RANGE")));
        }
        return limit;
    }
}
