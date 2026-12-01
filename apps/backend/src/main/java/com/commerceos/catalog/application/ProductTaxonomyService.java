package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogCategoryDtos.CategoryResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.ProductAttributeAssignmentDto;
import com.commerceos.catalog.application.CatalogCategoryDtos.ProductAttributesResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.ProductCategoriesResponse;
import com.commerceos.catalog.application.CatalogCategoryDtos.ReplaceProductAttributesRequest;
import com.commerceos.catalog.application.CatalogCategoryDtos.ReplaceProductCategoriesRequest;
import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeType;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.catalog.domain.Category;
import com.commerceos.catalog.domain.CategoryInputPolicy;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductAttributeAssignment;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository.ProductAttributeValueLink;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository.VisibleCategoryNode;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service governing descriptive product attribute assignments ({@code product_attribute_values})
 * and product-category assignments ({@code product_categories}) under strong optimistic preconditions
 * and immediate search-index synchronization.
 */
@Service
public class ProductTaxonomyService {

    private static final int MAX_PRODUCT_ATTRIBUTES = 50;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final ProductJdbcRepository productRepository;
    private final AttributeJdbcRepository attributeRepository;
    private final CategoryJdbcRepository categoryRepository;
    private final ProductSearchRepository searchRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public ProductTaxonomyService(
            MerchantAuthorizationGuard authorizationGuard,
            ProductJdbcRepository productRepository,
            AttributeJdbcRepository attributeRepository,
            CategoryJdbcRepository categoryRepository,
            ProductSearchRepository searchRepository,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.attributeRepository = Objects.requireNonNull(attributeRepository, "attributeRepository must not be null");
        this.categoryRepository = Objects.requireNonNull(categoryRepository, "categoryRepository must not be null");
        this.searchRepository = Objects.requireNonNull(searchRepository, "searchRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public ProductAttributesResponse getProductAttributes(AuthenticatedActor actor, UUID tenantId, UUID productId) {
        Objects.requireNonNull(productId, "productId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Product product = productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            List<ProductAttributeAssignmentDto> items =
                    attributeRepository.findProductAttributes(tenantId, productId).stream()
                            .map(ProductTaxonomyService::toAttributeDto)
                            .toList();
            return new ProductAttributesResponse(productId, items, product.version());
        });
    }

    public ProductAttributesResponse replaceProductAttributes(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID productId,
            long expectedVersion,
            ReplaceProductAttributesRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        List<UUID> valueIds = validateDistinctBoundedIds(
                request.attributeValueIds(),
                "/attributeValueIds",
                "Attribute value",
                MAX_PRODUCT_ATTRIBUTES,
                "DUPLICATE_ATTRIBUTE_VALUE");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);

            Product product = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Product ETag version mismatch; reload and retry.");
            }
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Attributes on an archived product cannot be modified.");
            }

            List<ProductAttributeValueLink> links = resolveAndValidateAttributeValues(tenantId, valueIds);
            attributeRepository.replaceProductAttributeValues(tenantId, productId, links, now);
            int rows = productRepository.bumpVersion(tenantId, productId, expectedVersion, now);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent product modification detected.");
            }
            searchRepository.refreshProductSearchVector(tenantId, productId);

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "PRODUCT_ATTRIBUTES_UPDATED",
                    productId,
                    Map.of("count", links.size(), "version", product.version() + 1L),
                    now);
            List<ProductAttributeAssignmentDto> items =
                    attributeRepository.findProductAttributes(tenantId, productId).stream()
                            .map(ProductTaxonomyService::toAttributeDto)
                            .toList();
            return new ProductAttributesResponse(productId, items, product.version() + 1L);
        });
    }

    public ProductCategoriesResponse getProductCategories(AuthenticatedActor actor, UUID tenantId, UUID productId) {
        Objects.requireNonNull(productId, "productId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Product product = productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            List<Category> cats = categoryRepository.findProductCategories(tenantId, productId);
            Set<UUID> visibleIds = categoryRepository.findPublicVisibleCategories(tenantId).stream()
                    .map(VisibleCategoryNode::id)
                    .collect(Collectors.toSet());
            List<CategoryResponse> items = cats.stream()
                    .map(c -> CategoryService.toResponse(c, visibleIds.contains(c.id())))
                    .toList();
            return new ProductCategoriesResponse(productId, items, product.version());
        });
    }

    public ProductCategoriesResponse replaceProductCategories(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID productId,
            long expectedVersion,
            ReplaceProductCategoriesRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        List<UUID> categoryIds = validateDistinctBoundedIds(
                request.categoryIds(),
                "/categoryIds",
                "Category",
                CategoryInputPolicy.MAX_CATEGORIES_PER_PRODUCT,
                "DUPLICATE_CATEGORY");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);

            Product product = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Product ETag version mismatch; reload and retry.");
            }
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Categories on an archived product cannot be modified.");
            }

            if (!categoryIds.isEmpty()) {
                List<UUID> sortedIds =
                        categoryIds.stream().sorted(Comparator.naturalOrder()).toList();
                List<Category> found = categoryRepository.lockForShareByIds(tenantId, sortedIds);
                if (found.size() != sortedIds.size()) {
                    throw CommerceOsException.validationFailed(
                            "One or more referenced categories were not found.",
                            List.of(new FieldViolation(
                                    "/categoryIds",
                                    "All referenced categories must belong to the active workspace.",
                                    "CATEGORY_NOT_FOUND")));
                }
            }

            categoryRepository.replaceProductCategories(tenantId, productId, categoryIds, now);
            int rows = productRepository.bumpVersion(tenantId, productId, expectedVersion, now);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent product modification detected.");
            }
            searchRepository.refreshProductSearchVector(tenantId, productId);

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "PRODUCT_CATEGORIES_UPDATED",
                    productId,
                    Map.of("count", categoryIds.size(), "version", product.version() + 1L),
                    now);
            List<Category> assigned = categoryRepository.findProductCategories(tenantId, productId);
            Set<UUID> visibleIds = categoryRepository.findPublicVisibleCategories(tenantId).stream()
                    .map(VisibleCategoryNode::id)
                    .collect(Collectors.toSet());
            List<CategoryResponse> items = assigned.stream()
                    .map(c -> CategoryService.toResponse(c, visibleIds.contains(c.id())))
                    .toList();
            return new ProductCategoriesResponse(productId, items, product.version() + 1L);
        });
    }

    private List<ProductAttributeValueLink> resolveAndValidateAttributeValues(UUID tenantId, List<UUID> valueIds) {
        if (valueIds.isEmpty()) {
            return List.of();
        }
        List<AttributeValue> resolvedValues = attributeRepository.findValuesByIds(tenantId, valueIds);
        if (resolvedValues.size() != valueIds.size()) {
            throw CommerceOsException.validationFailed(
                    "One or more attribute values were not found in this workspace.",
                    List.of(new FieldViolation(
                            "/attributeValueIds",
                            "Attribute value must belong to the active workspace.",
                            "ATTRIBUTE_VALUE_NOT_FOUND")));
        }

        List<UUID> sortedAttrIds = resolvedValues.stream()
                .map(AttributeValue::attributeId)
                .distinct()
                .sorted(Comparator.naturalOrder())
                .toList();
        Map<UUID, AttributeDefinition> defsById = new LinkedHashMap<>();
        for (AttributeDefinition def : attributeRepository.lockAttributesForShare(tenantId, sortedAttrIds)) {
            defsById.put(def.id(), def);
        }

        Map<UUID, AttributeValue> valById =
                resolvedValues.stream().collect(Collectors.toMap(AttributeValue::id, v -> v));
        Map<UUID, Integer> countsByAttr = new LinkedHashMap<>();
        List<FieldViolation> violations = new ArrayList<>();
        List<ProductAttributeValueLink> links = new ArrayList<>(valueIds.size());

        for (int i = 0; i < valueIds.size(); i++) {
            UUID valueId = valueIds.get(i);
            AttributeValue val = valById.get(valueId);
            AttributeDefinition def = defsById.get(val.attributeId());
            String pointer = "/attributeValueIds/" + i;
            if (def == null) {
                violations.add(new FieldViolation(pointer, "Attribute definition was not found.", "NOT_FOUND"));
                continue;
            }
            if (def.variantAxis()) {
                violations.add(new FieldViolation(
                        pointer,
                        "Variant-axis attribute '" + def.code() + "' cannot be assigned at product level.",
                        "ATTRIBUTE_IS_VARIANT_AXIS"));
                continue;
            }
            int nextCount = countsByAttr.merge(def.id(), 1, Integer::sum);
            if (def.type() != AttributeType.SELECT && nextCount > 1) {
                violations.add(new FieldViolation(
                        pointer,
                        "Attribute '" + def.code() + "' of type " + def.type() + " permits only a single value.",
                        "SINGLE_VALUE_ATTRIBUTE_CONFLICT"));
                continue;
            }
            links.add(new ProductAttributeValueLink(def.id(), val.id()));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product descriptive attributes failed validation.", violations);
        }
        return List.copyOf(links);
    }

    private static List<UUID> validateDistinctBoundedIds(
            List<UUID> rawIds, String pointer, String label, int maxCount, String dupCode) {
        if (rawIds == null || rawIds.isEmpty()) {
            return List.of();
        }
        List<FieldViolation> violations = new ArrayList<>();
        if (rawIds.size() > maxCount) {
            violations.add(new FieldViolation(
                    pointer, label + " list must not exceed " + maxCount + " entries.", "MAX_ITEMS"));
        }
        Set<UUID> seen = new LinkedHashSet<>();
        for (int i = 0; i < rawIds.size(); i++) {
            UUID id = rawIds.get(i);
            if (id == null) {
                violations.add(new FieldViolation(pointer + "/" + i, label + " ID must not be null.", "REQUIRED"));
            } else if (!seen.add(id)) {
                violations.add(new FieldViolation(
                        pointer + "/" + i, "Duplicate " + label.toLowerCase() + " identifier: " + id, dupCode));
            }
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Validation failed.", violations);
        }
        return List.copyOf(seen);
    }

    public static ProductAttributeAssignmentDto toAttributeDto(ProductAttributeAssignment a) {
        return new ProductAttributeAssignmentDto(
                a.attributeId(),
                a.attributeCode(),
                a.attributeLabel(),
                a.attributeType().name(),
                a.filterable(),
                a.attributeValueId(),
                a.valueCode(),
                a.valueLabel());
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, UUID productId, Map<String, Object> meta, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "product:" + productId,
                AuditResult.SUCCESS,
                meta,
                now,
                MDC.get("traceId")));
    }
}
