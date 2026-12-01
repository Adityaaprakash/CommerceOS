package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogCollectionDtos.CollectionPageResponse;
import com.commerceos.catalog.application.CatalogCollectionDtos.CollectionProductItemDto;
import com.commerceos.catalog.application.CatalogCollectionDtos.CollectionResponse;
import com.commerceos.catalog.application.CatalogCollectionDtos.CollectionSummaryResponse;
import com.commerceos.catalog.application.CatalogCollectionDtos.CreateCollectionRequest;
import com.commerceos.catalog.application.CatalogCollectionDtos.ReplaceCollectionProductsRequest;
import com.commerceos.catalog.application.CatalogCollectionDtos.UpdateCollectionRequest;
import com.commerceos.catalog.domain.CatalogCollection;
import com.commerceos.catalog.domain.CategoryInputPolicy;
import com.commerceos.catalog.domain.CollectionStatus;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedCursor;
import com.commerceos.catalog.internal.persistence.CollectionJdbcRepository;
import com.commerceos.catalog.internal.persistence.CollectionJdbcRepository.CollectionProductEntry;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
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
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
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
 * Application service governing manually ordered collections, explicit DRAFT/PUBLISHED/ARCHIVED
 * lifecycle transitions, optimistic concurrency, atomic position replacement, and audit logs.
 */
@Service
public class CollectionService {

    private static final String CURSOR_SCOPE = "COLLECTIONS";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final CollectionJdbcRepository collectionRepository;
    private final ProductJdbcRepository productRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogCursorCodec cursorCodec;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public CollectionService(
            MerchantAuthorizationGuard authorizationGuard,
            CollectionJdbcRepository collectionRepository,
            ProductJdbcRepository productRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogCursorCodec cursorCodec,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.collectionRepository =
                Objects.requireNonNull(collectionRepository, "collectionRepository must not be null");
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public CollectionPageResponse listCollections(
            AuthenticatedActor actor, UUID tenantId, CollectionStatus statusFilter, String cursor, Integer limit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        int pageSize = normalizeLimit(limit);
        String filterFingerprint = "status=" + statusFilter;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<CatalogCollection> rows = collectionRepository.listKeyset(
                    tenantId,
                    statusFilter,
                    decoded == null ? null : decoded.createdAt(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<CatalogCollection> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            CURSOR_SCOPE,
                            filterFingerprint,
                            pageItems.getLast().createdAt(),
                            pageItems.getLast().id())
                    : null;
            return new CollectionPageResponse(
                    pageItems.stream().map(CollectionService::toSummary).toList(), nextCursor, hasMore);
        });
    }

    public CollectionResponse getCollection(AuthenticatedActor actor, UUID tenantId, UUID collectionId) {
        Objects.requireNonNull(collectionId, "collectionId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            CatalogCollection collection = collectionRepository
                    .findById(tenantId, collectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Collection was not found."));
            List<CollectionProductEntry> entries = collectionRepository.listCollectionProducts(tenantId, collectionId);
            return toResponse(collection, entries);
        });
    }

    public CollectionResponse createCollection(
            AuthenticatedActor actor, UUID tenantId, CreateCollectionRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        List<FieldViolation> violations = new ArrayList<>();
        String slug = CategoryInputPolicy.normalizeCollectionSlug(request.slug(), "/slug", violations);
        String title = CategoryInputPolicy.normalizeCollectionTitle(request.title(), "/title", violations);
        String description =
                CategoryInputPolicy.normalizeCollectionDescription(request.description(), "/description", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Collection validation failed.", violations);
        }

        UUID collectionId = UUID.randomUUID();
        CatalogCollection draft = new CatalogCollection(
                collectionId, tenantId, slug, title, description, CollectionStatus.DRAFT, 1L, null, 1L, now, now);

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            try {
                collectionRepository.insert(draft);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A collection with this slug already exists in this workspace.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "COLLECTION_CREATED",
                    collectionId,
                    Map.of("slug", draft.slug(), "status", draft.status().name()),
                    now);
            return toResponse(draft, List.of());
        });
    }

    public CollectionResponse updateCollection(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID collectionId,
            long expectedVersion,
            UpdateCollectionRequest request) {
        Objects.requireNonNull(collectionId, "collectionId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            CatalogCollection existing = collectionRepository
                    .lockById(tenantId, collectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Collection was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Collection ETag version mismatch; reload and retry.");
            }
            if (existing.status() == CollectionStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Archived collections cannot be modified.");
            }

            List<FieldViolation> violations = new ArrayList<>();
            String nextSlug = request.slug() != null
                    ? CategoryInputPolicy.normalizeCollectionSlug(request.slug(), "/slug", violations)
                    : existing.slug();
            String nextTitle = request.title() != null
                    ? CategoryInputPolicy.normalizeCollectionTitle(request.title(), "/title", violations)
                    : existing.title();
            String nextDesc = resolveDescription(existing.description(), request, violations);
            if (!violations.isEmpty()) {
                throw CommerceOsException.validationFailed("Collection validation failed.", violations);
            }
            if (existing.status() == CollectionStatus.PUBLISHED && !Objects.equals(existing.slug(), nextSlug)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Collection slug cannot be modified after publication.");
            }

            long nextRevision =
                    existing.status() == CollectionStatus.PUBLISHED ? existing.revision() + 1L : existing.revision();
            CatalogCollection updated = new CatalogCollection(
                    existing.id(),
                    existing.tenantId(),
                    nextSlug,
                    nextTitle,
                    nextDesc,
                    existing.status(),
                    nextRevision,
                    existing.publishedAt(),
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            try {
                int rows = collectionRepository.updateWithVersion(updated, expectedVersion);
                if (rows != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent collection modification detected.");
                }
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A collection with this slug already exists in this workspace.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "COLLECTION_UPDATED",
                    collectionId,
                    Map.of("slug", updated.slug(), "revision", updated.revision(), "version", updated.version()),
                    now);
            List<CollectionProductEntry> entries = collectionRepository.listCollectionProducts(tenantId, collectionId);
            return toResponse(updated, entries);
        });
    }

    public CollectionResponse replaceCollectionProducts(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID collectionId,
            long expectedVersion,
            ReplaceCollectionProductsRequest request) {
        Objects.requireNonNull(collectionId, "collectionId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        List<UUID> orderedIds = validateDistinctOrderedProductIds(request.productIds());
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            CatalogCollection existing = collectionRepository
                    .lockById(tenantId, collectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Collection was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Collection ETag version mismatch; reload and retry.");
            }
            if (existing.status() == CollectionStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Archived collection products cannot be modified.");
            }

            if (!orderedIds.isEmpty()) {
                List<UUID> sortedIds =
                        orderedIds.stream().sorted(Comparator.naturalOrder()).toList();
                List<Product> products = productRepository.lockForShareByIds(tenantId, sortedIds);
                if (products.size() != sortedIds.size()) {
                    throw CommerceOsException.validationFailed(
                            "One or more referenced products were not found.",
                            List.of(new FieldViolation(
                                    "/productIds",
                                    "All referenced products must belong to the active workspace.",
                                    "PRODUCT_NOT_FOUND")));
                }
                Map<UUID, Product> byId = products.stream().collect(Collectors.toMap(Product::id, p -> p));
                for (int i = 0; i < orderedIds.size(); i++) {
                    Product p = byId.get(orderedIds.get(i));
                    if (p.status() == ProductStatus.ARCHIVED) {
                        throw CommerceOsException.validationFailed(
                                "Archived products cannot be assigned to a collection.",
                                List.of(new FieldViolation(
                                        "/productIds/" + i,
                                        "Archived product cannot be added to a collection.",
                                        "ARCHIVED_PRODUCT_FORBIDDEN")));
                    }
                }
            }

            collectionRepository.replaceCollectionProducts(tenantId, collectionId, orderedIds, now);
            long nextRevision =
                    existing.status() == CollectionStatus.PUBLISHED ? existing.revision() + 1L : existing.revision();
            CatalogCollection updated = new CatalogCollection(
                    existing.id(),
                    existing.tenantId(),
                    existing.slug(),
                    existing.title(),
                    existing.description(),
                    existing.status(),
                    nextRevision,
                    existing.publishedAt(),
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            int rows = collectionRepository.updateWithVersion(updated, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent collection modification detected.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "COLLECTION_PRODUCTS_UPDATED",
                    collectionId,
                    Map.of(
                            "productCount", orderedIds.size(),
                            "revision", updated.revision(),
                            "version", updated.version()),
                    now);
            List<CollectionProductEntry> entries = collectionRepository.listCollectionProducts(tenantId, collectionId);
            return toResponse(updated, entries);
        });
    }

    public CollectionResponse publishCollection(
            AuthenticatedActor actor, UUID tenantId, UUID collectionId, long expectedVersion) {
        Objects.requireNonNull(collectionId, "collectionId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            if (tenant.status() != TenantStatus.ACTIVE) {
                throw CommerceOsException.forbidden("Collections cannot be published when tenant workspace status is "
                        + tenant.status().name() + ".");
            }
            CatalogCollection existing = collectionRepository
                    .lockById(tenantId, collectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Collection was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Collection ETag version mismatch; reload and retry.");
            }
            if (existing.status() != CollectionStatus.DRAFT) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Only DRAFT collections can be published; current status is "
                                + existing.status().name() + ".");
            }

            List<CollectionProductEntry> entries = collectionRepository.listCollectionProducts(tenantId, collectionId);
            boolean hasNonArchivedProduct = entries.stream().anyMatch(e -> e.status() != ProductStatus.ARCHIVED);
            if (!hasNonArchivedProduct) {
                throw CommerceOsException.validationFailed(
                        "Collection publication validation failed.",
                        List.of(new FieldViolation(
                                "/products",
                                "Collection must contain at least one non-archived product before publishing.",
                                "COLLECTION_PRODUCTS_REQUIRED")));
            }

            CatalogCollection published = new CatalogCollection(
                    existing.id(),
                    existing.tenantId(),
                    existing.slug(),
                    existing.title(),
                    existing.description(),
                    CollectionStatus.PUBLISHED,
                    existing.revision() + 1L,
                    now,
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            int rows = collectionRepository.updateWithVersion(published, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent collection modification detected.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "COLLECTION_PUBLISHED",
                    collectionId,
                    Map.of(
                            "slug", published.slug(),
                            "revision", published.revision(),
                            "version", published.version()),
                    now);
            return toResponse(published, entries);
        });
    }

    public CollectionResponse archiveCollection(
            AuthenticatedActor actor, UUID tenantId, UUID collectionId, long expectedVersion) {
        Objects.requireNonNull(collectionId, "collectionId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            CatalogCollection existing = collectionRepository
                    .lockById(tenantId, collectionId)
                    .orElseThrow(() -> CommerceOsException.notFound("Collection was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Collection ETag version mismatch; reload and retry.");
            }
            if (existing.status() == CollectionStatus.ARCHIVED) {
                throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Collection is already archived.");
            }

            CatalogCollection archived = new CatalogCollection(
                    existing.id(),
                    existing.tenantId(),
                    existing.slug(),
                    existing.title(),
                    existing.description(),
                    CollectionStatus.ARCHIVED,
                    existing.revision(),
                    existing.publishedAt(),
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);
            int rows = collectionRepository.updateWithVersion(archived, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent collection modification detected.");
            }
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "COLLECTION_ARCHIVED",
                    collectionId,
                    Map.of("slug", archived.slug(), "version", archived.version()),
                    now);
            List<CollectionProductEntry> entries = collectionRepository.listCollectionProducts(tenantId, collectionId);
            return toResponse(archived, entries);
        });
    }

    private static List<UUID> validateDistinctOrderedProductIds(List<UUID> rawIds) {
        List<FieldViolation> violations = new ArrayList<>();
        if (rawIds.size() > CategoryInputPolicy.MAX_PRODUCTS_PER_COLLECTION) {
            violations.add(new FieldViolation(
                    "/productIds",
                    "A manual collection supports at most "
                            + CategoryInputPolicy.MAX_PRODUCTS_PER_COLLECTION
                            + " products.",
                    "MAX_ITEMS"));
        }
        Set<UUID> seen = new LinkedHashSet<>();
        for (int i = 0; i < rawIds.size(); i++) {
            UUID id = rawIds.get(i);
            if (id == null) {
                violations.add(new FieldViolation("/productIds/" + i, "Product ID must not be null.", "REQUIRED"));
            } else if (!seen.add(id)) {
                violations.add(new FieldViolation(
                        "/productIds/" + i, "Duplicate product identifier in collection: " + id, "DUPLICATE_PRODUCT"));
            }
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Collection product assignment failed.", violations);
        }
        return List.copyOf(seen);
    }

    private static String resolveDescription(
            String currentDesc, UpdateCollectionRequest request, List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(request.clearDescription())) {
            return null;
        }
        if (request.description() != null) {
            return CategoryInputPolicy.normalizeCollectionDescription(
                    request.description(), "/description", violations);
        }
        return currentDesc;
    }

    private static CollectionSummaryResponse toSummary(CatalogCollection c) {
        return new CollectionSummaryResponse(
                c.id(),
                c.slug(),
                c.title(),
                c.status(),
                c.revision(),
                c.publishedAt(),
                c.version(),
                c.createdAt(),
                c.updatedAt());
    }

    private static CollectionResponse toResponse(CatalogCollection c, List<CollectionProductEntry> entries) {
        List<CollectionProductItemDto> items = entries.stream()
                .map(e -> new CollectionProductItemDto(e.productId(), e.slug(), e.title(), e.status(), e.position()))
                .toList();
        return new CollectionResponse(
                c.id(),
                c.slug(),
                c.title(),
                c.description(),
                c.status(),
                c.revision(),
                c.publishedAt(),
                items,
                c.version(),
                c.createdAt(),
                c.updatedAt());
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, UUID collectionId, Map<String, Object> meta, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "collection:" + collectionId,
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
