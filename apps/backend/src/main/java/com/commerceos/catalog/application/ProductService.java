package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogDtos.CreateProductRequest;
import com.commerceos.catalog.application.CatalogDtos.ProductPageResponse;
import com.commerceos.catalog.application.CatalogDtos.ProductResponse;
import com.commerceos.catalog.application.CatalogDtos.UpdateProductRequest;
import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductPublicationReadiness;
import com.commerceos.catalog.domain.ProductPublicationReadiness.ReadinessEvidence;
import com.commerceos.catalog.domain.ProductPublicationValidator;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.catalog.internal.entitlement.CatalogEntitlementPolicy;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository.BoundAddonDetail;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedCursor;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.catalog.internal.persistence.SizeGuideJdbcRepository;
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
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service governing domain-neutral product catalog creation, retrieval, listing,
 * updates, lifecycle transitions, optimistic concurrency, entitlement boundaries, and audit trails.
 */
@Service
public class ProductService {

    private static final String CURSOR_SCOPE = "PRODUCTS";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantDirectory tenantDirectory;
    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final SizeGuideJdbcRepository sizeGuideRepository;
    private final AddonJdbcRepository addonRepository;
    private final ProductSearchRepository searchRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogCursorCodec cursorCodec;
    private final CatalogEntitlementPolicy entitlementPolicy;
    private final ProductPublicationReadiness publicationReadiness;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public ProductService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantDirectory tenantDirectory,
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            SizeGuideJdbcRepository sizeGuideRepository,
            AddonJdbcRepository addonRepository,
            ProductSearchRepository searchRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogCursorCodec cursorCodec,
            CatalogEntitlementPolicy entitlementPolicy,
            ProductPublicationReadiness publicationReadiness,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.sizeGuideRepository = Objects.requireNonNull(sizeGuideRepository, "sizeGuideRepository must not be null");
        this.addonRepository = Objects.requireNonNull(addonRepository, "addonRepository must not be null");
        this.searchRepository = Objects.requireNonNull(searchRepository, "searchRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.entitlementPolicy = Objects.requireNonNull(entitlementPolicy, "entitlementPolicy must not be null");
        this.publicationReadiness =
                Objects.requireNonNull(publicationReadiness, "publicationReadiness must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public ProductPageResponse listProducts(
            AuthenticatedActor actor, UUID tenantId, ProductStatus statusFilter, String cursor, Integer limit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        int pageSize = normalizeLimit(limit);
        String filterFingerprint = "status=" + statusFilter;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        List<Product> rows = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> productRepository.listKeyset(
                        tenantId,
                        statusFilter,
                        decoded == null ? null : decoded.createdAt(),
                        decoded == null ? null : decoded.id(),
                        pageSize + 1));

        boolean hasMore = rows.size() > pageSize;
        List<Product> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
        String nextCursor = hasMore
                ? cursorCodec.encode(
                        tenantId,
                        CURSOR_SCOPE,
                        filterFingerprint,
                        pageItems.getLast().createdAt(),
                        pageItems.getLast().id())
                : null;
        return new ProductPageResponse(
                pageItems.stream().map(CatalogMapper::toProductSummary).toList(), nextCursor, hasMore);
    }

    public ProductResponse getProduct(AuthenticatedActor actor, UUID tenantId, UUID productId) {
        Objects.requireNonNull(productId, "productId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Product product = productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            SizeGuide template = product.sizeGuideId() == null
                    ? null
                    : sizeGuideRepository
                            .findById(tenantId, product.sizeGuideId())
                            .orElse(null);
            return CatalogMapper.toProductResponse(product, template);
        });
    }

    public ProductResponse createProduct(AuthenticatedActor actor, UUID tenantId, CreateProductRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        Product draft = validateNewDraftProduct(tenantId, request, clock.instant());
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            entitlementPolicy.checkProductCreationAllowed(tenantId, tenant.status());

            SizeGuide template = resolveRequiredActiveSizeGuide(tenantId, draft.sizeGuideId());
            try {
                productRepository.insert(draft);
                searchRepository.refreshProductSearchVector(tenantId, draft.id());
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A product with this slug already exists in this workspace.");
            }

            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("slug", draft.slug());
            auditMeta.put("status", draft.status().name());
            auditMeta.put("codAllowed", draft.codAllowed());
            auditMeta.put("hasSizeGuide", draft.sizeGuideId() != null || draft.sizeGuideOverride() != null);
            if (draft.taxClass() != null) {
                auditMeta.put("taxClass", draft.taxClass().name());
            }
            recordAudit(
                    tenantId, workspace.merchantUserId(), "PRODUCT_CREATED", draft.id(), auditMeta, draft.createdAt());
            return CatalogMapper.toProductResponse(draft, template);
        });
    }

    public ProductResponse updateProduct(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID productId,
            long expectedVersion,
            UpdateProductRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);

            Product existing = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Product ETag version mismatch; reload and retry.");
            }
            if (existing.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Archived products cannot be modified.");
            }

            List<String> changedFields = new ArrayList<>();
            Product candidate = applyAndValidateUpdates(existing, request, now, changedFields);

            if (existing.status() == ProductStatus.PUBLISHED && !Objects.equals(candidate.slug(), existing.slug())) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Product slug cannot be modified after publication.");
            }

            boolean sizeGuideChanged = !Objects.equals(candidate.sizeGuideId(), existing.sizeGuideId());
            SizeGuide template = resolveSizeGuideForUpdate(tenantId, candidate.sizeGuideId(), sizeGuideChanged);

            if (existing.status() == ProductStatus.PUBLISHED) {
                GstRegistrationType gstType =
                        tenantDirectory.findGstRegistrationType(tenantId).orElse(null);
                ReadinessEvidence readiness = publicationReadiness.evaluate(tenantId, productId);
                ProductPublicationValidator.validatePublishedUpdate(
                        candidate, gstType, template, sizeGuideChanged, readiness);
            }

            try {
                int rows = productRepository.updateWithVersion(candidate, expectedVersion);
                if (rows != 1) {
                    throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent modification detected.");
                }
                searchRepository.refreshProductSearchVector(tenantId, productId);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("A product with this slug already exists in this workspace.");
            }

            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("slug", candidate.slug());
            auditMeta.put("status", candidate.status().name());
            auditMeta.put("version", candidate.version());
            auditMeta.put("changedFields", List.copyOf(changedFields));
            recordAudit(tenantId, workspace.merchantUserId(), "PRODUCT_UPDATED", productId, auditMeta, now);
            return CatalogMapper.toProductResponse(candidate, template);
        });
    }

    public ProductResponse publishProduct(
            AuthenticatedActor actor, UUID tenantId, UUID productId, long expectedVersion) {
        Objects.requireNonNull(productId, "productId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            if (tenant.status() != TenantStatus.ACTIVE) {
                throw CommerceOsException.forbidden("Products cannot be published when tenant workspace status is "
                        + tenant.status().name() + ".");
            }

            Product existing = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Product ETag version mismatch; reload and retry.");
            }
            if (existing.status() != ProductStatus.DRAFT) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Only DRAFT products can be published; current status is "
                                + existing.status().name() + ".");
            }

            SizeGuide template = existing.sizeGuideId() == null
                    ? null
                    : sizeGuideRepository
                            .lockForShareById(tenantId, existing.sizeGuideId())
                            .orElse(null);
            GstRegistrationType gstType =
                    tenantDirectory.findGstRegistrationType(tenantId).orElse(null);
            ReadinessEvidence readiness = publicationReadiness.evaluate(tenantId, productId);

            ProductPublicationValidator.validateForPublish(existing, tenant.status(), gstType, template, readiness);
            assertRequiredAddonsAvailable(tenantId, productId);

            Product published = new Product(
                    existing.id(),
                    existing.tenantId(),
                    existing.title(),
                    existing.slug(),
                    existing.description(),
                    ProductStatus.PUBLISHED,
                    existing.taxClass(),
                    existing.hsnCode(),
                    existing.countryOfOrigin(),
                    existing.codAllowed(),
                    existing.sizeGuideId(),
                    existing.sizeGuideOverride(),
                    now,
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);

            int rows = productRepository.updateWithVersion(published, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent modification detected.");
            }
            searchRepository.refreshProductSearchVector(tenantId, productId);

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "PRODUCT_PUBLISHED",
                    productId,
                    Map.of(
                            "slug", published.slug(),
                            "version", published.version(),
                            "publishedAt", now.toString()),
                    now);
            return CatalogMapper.toProductResponse(published, template);
        });
    }

    public ProductResponse archiveProduct(
            AuthenticatedActor actor, UUID tenantId, UUID productId, long expectedVersion) {
        Objects.requireNonNull(productId, "productId must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            entitlementPolicy.lockArchiveCountersBeforeDomain(tenantId);

            Product existing = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Product ETag version mismatch; reload and retry.");
            }
            if (existing.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Product is already archived.");
            }
            if (addonRepository.existsPublishedRequiredComponentUsageByComponentProduct(tenantId, productId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Product cannot be archived while its variant is referenced by a required add-on on a PUBLISHED product.");
            }

            Product archived = new Product(
                    existing.id(),
                    existing.tenantId(),
                    existing.title(),
                    existing.slug(),
                    existing.description(),
                    ProductStatus.ARCHIVED,
                    existing.taxClass(),
                    existing.hsnCode(),
                    existing.countryOfOrigin(),
                    existing.codAllowed(),
                    existing.sizeGuideId(),
                    existing.sizeGuideOverride(),
                    existing.publishedAt(),
                    existing.version() + 1L,
                    existing.createdAt(),
                    now);

            int rows = productRepository.updateWithVersion(archived, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent modification detected.");
            }
            int activeSkuCount = variantRepository.countActiveVariantsByProductId(tenantId, productId);
            entitlementPolicy.reserveProductAndSkuReleaseForArchive(tenantId, activeSkuCount);
            searchRepository.refreshProductSearchVector(tenantId, productId);

            SizeGuide template = existing.sizeGuideId() == null
                    ? null
                    : sizeGuideRepository
                            .lockForShareById(tenantId, existing.sizeGuideId())
                            .orElse(null);

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "PRODUCT_ARCHIVED",
                    productId,
                    Map.of(
                            "slug", archived.slug(),
                            "previousStatus", existing.status().name(),
                            "version", archived.version()),
                    now);
            return CatalogMapper.toProductResponse(archived, template);
        });
    }

    private void assertRequiredAddonsAvailable(UUID tenantId, UUID productId) {
        List<BoundAddonDetail> bindings = addonRepository.findBoundAddonsWithDetails(tenantId, productId);
        List<FieldViolation> violations = new ArrayList<>();
        for (BoundAddonDetail detail : bindings) {
            if (detail.binding().constraints().required()) {
                if (!detail.definition().active() || !CatalogAddonMapper.isComponentAvailable(detail)) {
                    violations.add(new FieldViolation(
                            "/addons",
                            "Required add-on '" + detail.definition().code() + "' is inactive or unavailable.",
                            "REQUIRED_ADDON_UNAVAILABLE"));
                }
            }
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product has unavailable required add-ons.", violations);
        }
    }

    private SizeGuide resolveRequiredActiveSizeGuide(UUID tenantId, UUID sizeGuideId) {
        if (sizeGuideId == null) {
            return null;
        }
        SizeGuide template = sizeGuideRepository
                .lockForShareById(tenantId, sizeGuideId)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Referenced size guide was not found.",
                        List.of(new FieldViolation(
                                "/sizeGuideId",
                                "Referenced size guide was not found in this workspace.",
                                "SIZE_GUIDE_NOT_FOUND"))));
        if (!template.active()) {
            throw CommerceOsException.validationFailed(
                    "Referenced size guide template is inactive.",
                    List.of(new FieldViolation(
                            "/sizeGuideId", "Referenced size guide template is inactive.", "SIZE_GUIDE_INACTIVE")));
        }
        return template;
    }

    private SizeGuide resolveSizeGuideForUpdate(UUID tenantId, UUID sizeGuideId, boolean sizeGuideChanged) {
        if (sizeGuideId == null) {
            return null;
        }
        if (sizeGuideChanged) {
            return resolveRequiredActiveSizeGuide(tenantId, sizeGuideId);
        }
        return sizeGuideRepository.findById(tenantId, sizeGuideId).orElse(null);
    }

    private static Product validateNewDraftProduct(UUID tenantId, CreateProductRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();
        String title = CatalogInputPolicy.normalizeSingleLineText(
                request.title(), "/title", "Title", CatalogInputPolicy.MAX_TITLE_LENGTH, true, violations);
        String slug = CatalogInputPolicy.normalizeSlug(request.slug(), "/slug", violations);
        String description = CatalogInputPolicy.normalizeMultiLineText(
                request.description(),
                "/description",
                "Description",
                CatalogInputPolicy.MAX_DESCRIPTION_LENGTH,
                violations);
        String hsnCode = CatalogInputPolicy.normalizeHsnCode(request.hsnCode(), "/hsnCode", violations);
        String countryOfOrigin =
                CatalogInputPolicy.normalizeCountryOfOrigin(request.countryOfOrigin(), "/countryOfOrigin", violations);
        SizeGuideOverride override = SizeGuideOverride.normalizeAndValidate(
                CatalogMapper.toDomainOverride(request.sizeGuideOverride()),
                request.sizeGuideId() != null,
                "/sizeGuideOverride",
                violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product validation failed.", violations);
        }
        boolean codAllowed = Boolean.TRUE.equals(request.codAllowed());
        return new Product(
                UUID.randomUUID(),
                tenantId,
                title,
                slug,
                description,
                ProductStatus.DRAFT,
                request.taxClass(),
                hsnCode,
                countryOfOrigin,
                codAllowed,
                request.sizeGuideId(),
                override,
                null,
                1L,
                now,
                now);
    }

    private static Product applyAndValidateUpdates(
            Product existing, UpdateProductRequest request, Instant now, List<String> changedFields) {
        List<FieldViolation> violations = new ArrayList<>();

        String title = updateTitle(existing, request, violations, changedFields);
        String slug = updateSlug(existing, request, violations, changedFields);
        String description = updateDescription(existing, request, violations, changedFields);
        ProductTaxClass taxClass = updateTaxClass(existing, request, changedFields);
        String hsnCode = updateHsnCode(existing, request, violations, changedFields);
        String country = updateCountry(existing, request, violations, changedFields);
        boolean codAllowed = updateCodAllowed(existing, request, changedFields);
        UUID sizeGuideId = updateSizeGuideId(existing, request, changedFields);
        SizeGuideOverride override =
                updateSizeGuideOverride(existing, request, sizeGuideId != null, violations, changedFields);

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product validation failed.", violations);
        }

        return new Product(
                existing.id(),
                existing.tenantId(),
                title,
                slug,
                description,
                existing.status(),
                taxClass,
                hsnCode,
                country,
                codAllowed,
                sizeGuideId,
                override,
                existing.publishedAt(),
                existing.version() + 1L,
                existing.createdAt(),
                now);
    }

    private static String updateTitle(
            Product existing, UpdateProductRequest request, List<FieldViolation> violations, List<String> changed) {
        if (request.title() == null) {
            return existing.title();
        }
        String next = CatalogInputPolicy.normalizeSingleLineText(
                request.title(), "/title", "Title", CatalogInputPolicy.MAX_TITLE_LENGTH, true, violations);
        if (!Objects.equals(next, existing.title())) {
            changed.add("title");
        }
        return next;
    }

    private static String updateSlug(
            Product existing, UpdateProductRequest request, List<FieldViolation> violations, List<String> changed) {
        if (request.slug() == null) {
            return existing.slug();
        }
        String next = CatalogInputPolicy.normalizeSlug(request.slug(), "/slug", violations);
        if (!Objects.equals(next, existing.slug())) {
            changed.add("slug");
        }
        return next;
    }

    private static String updateDescription(
            Product existing, UpdateProductRequest request, List<FieldViolation> violations, List<String> changed) {
        if (Boolean.TRUE.equals(request.clearDescription())) {
            if (existing.description() != null) {
                changed.add("description");
            }
            return null;
        }
        if (request.description() == null) {
            return existing.description();
        }
        String next = CatalogInputPolicy.normalizeMultiLineText(
                request.description(),
                "/description",
                "Description",
                CatalogInputPolicy.MAX_DESCRIPTION_LENGTH,
                violations);
        if (!Objects.equals(next, existing.description())) {
            changed.add("description");
        }
        return next;
    }

    private static ProductTaxClass updateTaxClass(
            Product existing, UpdateProductRequest request, List<String> changed) {
        if (request.taxClass() == null) {
            return existing.taxClass();
        }
        if (request.taxClass() != existing.taxClass()) {
            changed.add("taxClass");
        }
        return request.taxClass();
    }

    private static String updateHsnCode(
            Product existing, UpdateProductRequest request, List<FieldViolation> violations, List<String> changed) {
        if (Boolean.TRUE.equals(request.clearHsnCode())) {
            if (existing.hsnCode() != null) {
                changed.add("hsnCode");
            }
            return null;
        }
        if (request.hsnCode() == null) {
            return existing.hsnCode();
        }
        String next = CatalogInputPolicy.normalizeHsnCode(request.hsnCode(), "/hsnCode", violations);
        if (!Objects.equals(next, existing.hsnCode())) {
            changed.add("hsnCode");
        }
        return next;
    }

    private static String updateCountry(
            Product existing, UpdateProductRequest request, List<FieldViolation> violations, List<String> changed) {
        if (request.countryOfOrigin() == null) {
            return existing.countryOfOrigin();
        }
        String next =
                CatalogInputPolicy.normalizeCountryOfOrigin(request.countryOfOrigin(), "/countryOfOrigin", violations);
        if (!Objects.equals(next, existing.countryOfOrigin())) {
            changed.add("countryOfOrigin");
        }
        return next;
    }

    private static boolean updateCodAllowed(Product existing, UpdateProductRequest request, List<String> changed) {
        if (request.codAllowed() == null) {
            return existing.codAllowed();
        }
        if (request.codAllowed() != existing.codAllowed()) {
            changed.add("codAllowed");
        }
        return request.codAllowed();
    }

    private static UUID updateSizeGuideId(Product existing, UpdateProductRequest request, List<String> changed) {
        if (Boolean.TRUE.equals(request.clearSizeGuide())) {
            if (existing.sizeGuideId() != null) {
                changed.add("sizeGuideId");
            }
            return null;
        }
        if (request.sizeGuideId() == null) {
            return existing.sizeGuideId();
        }
        if (!Objects.equals(request.sizeGuideId(), existing.sizeGuideId())) {
            changed.add("sizeGuideId");
        }
        return request.sizeGuideId();
    }

    private static SizeGuideOverride updateSizeGuideOverride(
            Product existing,
            UpdateProductRequest request,
            boolean hasTemplate,
            List<FieldViolation> violations,
            List<String> changed) {
        if (Boolean.TRUE.equals(request.clearSizeGuideOverride())) {
            if (existing.sizeGuideOverride() != null) {
                changed.add("sizeGuideOverride");
            }
            return null;
        }
        SizeGuideOverride next = request.sizeGuideOverride() != null
                ? CatalogMapper.toDomainOverride(request.sizeGuideOverride())
                : existing.sizeGuideOverride();
        if (next != null) {
            next = SizeGuideOverride.normalizeAndValidate(next, hasTemplate, "/sizeGuideOverride", violations);
            if (request.sizeGuideOverride() != null) {
                changed.add("sizeGuideOverride");
            }
        }
        return next;
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, UUID productId, Map<String, Object> metadata, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "product:" + productId,
                AuditResult.SUCCESS,
                metadata,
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
