package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogVariantDtos.CreateVariantRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.PackageDimensionsDto;
import com.commerceos.catalog.application.CatalogVariantDtos.UpdateVariantRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantListResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantOptionResponse;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantOptionSelectionRequest;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantResponse;
import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.catalog.domain.PackageDimensions;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.ProductVariant.SelectedOption;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.domain.VariantInputPolicy.OptionSelectionPair;
import com.commerceos.catalog.internal.entitlement.CatalogEntitlementPolicy;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service governing SKU variants, pricing, shipping dimensions, canonical option
 * signatures, aggregate published-product safety locks, and entitlement limits.
 */
@Service
public class VariantService {

    private final MerchantAuthorizationGuard authorizationGuard;
    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final AttributeJdbcRepository attributeRepository;
    private final AddonJdbcRepository addonRepository;
    private final ProductSearchRepository searchRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogEntitlementPolicy entitlementPolicy;
    private final AuditRecorder auditRecorder;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public VariantService(
            MerchantAuthorizationGuard authorizationGuard,
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            AttributeJdbcRepository attributeRepository,
            AddonJdbcRepository addonRepository,
            ProductSearchRepository searchRepository,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogEntitlementPolicy entitlementPolicy,
            AuditRecorder auditRecorder,
            ApplicationEventPublisher eventPublisher,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.attributeRepository = Objects.requireNonNull(attributeRepository, "attributeRepository must not be null");
        this.addonRepository = Objects.requireNonNull(addonRepository, "addonRepository must not be null");
        this.searchRepository = Objects.requireNonNull(searchRepository, "searchRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.entitlementPolicy = Objects.requireNonNull(entitlementPolicy, "entitlementPolicy must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public VariantListResponse listVariants(AuthenticatedActor actor, UUID tenantId, UUID productId) {
        Objects.requireNonNull(productId, "productId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        List<ProductVariant> variants = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            return variantRepository.listByProductId(tenantId, productId);
        });
        return new VariantListResponse(
                variants.stream().map(VariantService::toResponse).toList());
    }

    public VariantResponse getVariant(AuthenticatedActor actor, UUID tenantId, UUID productId, UUID variantId) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        ProductVariant variant = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> variantRepository
                        .findByProductAndId(tenantId, productId, variantId)
                        .orElseThrow(() -> CommerceOsException.notFound("Product variant was not found.")));
        return toResponse(variant);
    }

    public VariantResponse createVariant(
            AuthenticatedActor actor, UUID tenantId, UUID productId, CreateVariantRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        Instant now = clock.instant();
        ValidatedVariantInput validated = validateCreateInput(request);
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            boolean initialActive = request.active() == null || request.active();
            entitlementPolicy.checkSkuCreationAllowed(tenantId, tenant.status(), initialActive);

            Product product = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Archived products cannot receive new variants.");
            }

            List<SelectedOption> resolvedOptions = resolveAndValidateTenantOptions(tenantId, validated.optionPairs());
            ProductVariant variant = new ProductVariant(
                    UUID.randomUUID(),
                    tenantId,
                    productId,
                    validated.sku(),
                    validated.optionSignature(),
                    validated.pricePaise(),
                    validated.compareAtPaise(),
                    validated.currency(),
                    request.active() == null || request.active(),
                    validated.weightG(),
                    validated.dimensions(),
                    resolvedOptions,
                    1L,
                    now,
                    now);
            try {
                variantRepository.insertVariant(variant);
                variantRepository.replaceVariantOptionSelections(tenantId, variant.id(), validated.optionPairs(), now);
                searchRepository.refreshProductSearchVector(tenantId, productId);
            } catch (DuplicateKeyException ex) {
                throw mapVariantConflict(ex);
            }

            eventPublisher.publishEvent(new VariantCreatedEvent(tenantId, productId, variant.id(), variant.sku(), now));

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "VARIANT_CREATED",
                    variant.id(),
                    Map.of(
                            "productId", productId.toString(),
                            "sku", variant.sku(),
                            "active", variant.active(),
                            "pricePaise", variant.pricePaise(),
                            "weightG", variant.weightG(),
                            "optionSignature", variant.optionSignature()),
                    now);
            return toResponse(variant);
        });
    }

    public VariantResponse updateVariant(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID productId,
            UUID variantId,
            long expectedVersion,
            UpdateVariantRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            entitlementPolicy.lockSkuCounterBeforeDomain(tenantId);

            Product product = productRepository
                    .lockById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            if (product.status() == ProductStatus.ARCHIVED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Variants on an archived product cannot be modified.");
            }

            List<ProductVariant> lockedVariants = variantRepository.lockAllByProductId(tenantId, productId);
            ProductVariant existing = lockedVariants.stream()
                    .filter(v -> v.id().equals(variantId))
                    .findFirst()
                    .orElseThrow(() -> CommerceOsException.notFound("Product variant was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Variant ETag version mismatch; reload and retry.");
            }

            List<String> changedFields = new ArrayList<>();
            List<OptionSelectionPair> updatedPairs = null;
            List<SelectedOption> resolvedOptions = existing.selectedOptions();
            String optionSignature = existing.optionSignature();
            if (request.options() != null) {
                List<FieldViolation> optViolations = new ArrayList<>();
                updatedPairs = toPairs(request.options());
                optionSignature =
                        VariantInputPolicy.computeCanonicalOptionSignature(updatedPairs, "/options", optViolations);
                if (!optViolations.isEmpty()) {
                    throw CommerceOsException.validationFailed("Variant validation failed.", optViolations);
                }
                resolvedOptions = resolveAndValidateTenantOptions(tenantId, updatedPairs);
                if (!optionSignature.equals(existing.optionSignature())) {
                    changedFields.add("options");
                }
            }

            ProductVariant candidate =
                    applyScalarUpdates(existing, request, optionSignature, resolvedOptions, now, changedFields);

            assertVariantUpdateInvariants(tenantId, product, lockedVariants, existing, candidate);

            try {
                int rows = variantRepository.updateWithVersion(candidate, expectedVersion);
                if (rows != 1) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED, "Concurrent variant modification detected.");
                }
                entitlementPolicy.handleSkuActivationTransition(
                        tenantId,
                        tenant.status(),
                        product.status() != ProductStatus.ARCHIVED,
                        existing.active(),
                        candidate.active());
                if (updatedPairs != null) {
                    variantRepository.replaceVariantOptionSelections(tenantId, variantId, updatedPairs, now);
                }
                searchRepository.refreshProductSearchVector(tenantId, productId);
            } catch (DuplicateKeyException ex) {
                throw mapVariantConflict(ex);
            }

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("productId", productId.toString());
            meta.put("sku", candidate.sku());
            meta.put("active", candidate.active());
            meta.put("version", candidate.version());
            meta.put("changedFields", List.copyOf(changedFields));
            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    resolveUpdateAuditAction(existing, candidate),
                    variantId,
                    meta,
                    now);
            return toResponse(candidate);
        });
    }

    private void assertVariantUpdateInvariants(
            UUID tenantId,
            Product product,
            List<ProductVariant> lockedVariants,
            ProductVariant existing,
            ProductVariant candidate) {
        if (product.status() == ProductStatus.PUBLISHED) {
            assertPublishedProductRetainsEligibleVariant(lockedVariants, candidate);
        }
        if (existing.active()
                && !candidate.active()
                && addonRepository.existsPublishedRequiredComponentUsageByVariant(tenantId, existing.id())) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Variant cannot be deactivated while referenced by a required add-on on a PUBLISHED product.");
        }
    }

    private static String resolveUpdateAuditAction(ProductVariant existing, ProductVariant candidate) {
        if (candidate.active() == existing.active()) {
            return "VARIANT_UPDATED";
        }
        return candidate.active() ? "VARIANT_ACTIVATED" : "VARIANT_DEACTIVATED";
    }

    private static void assertPublishedProductRetainsEligibleVariant(
            List<ProductVariant> allProductVariants, ProductVariant replacedCandidate) {
        boolean hasEligibleActive = false;
        for (ProductVariant current : allProductVariants) {
            ProductVariant effective = current.id().equals(replacedCandidate.id()) ? replacedCandidate : current;
            if (effective.active() && effective.pricePaise() >= 0L && effective.weightG() > 0) {
                hasEligibleActive = true;
                break;
            }
        }
        if (!hasEligibleActive) {
            throw CommerceOsException.validationFailed(
                    "PUBLISHED products must retain at least one active SKU variant with valid price and weight.",
                    List.of(new FieldViolation(
                            "/active",
                            "Cannot deactivate or invalidate the final eligible active variant of a PUBLISHED product.",
                            "ACTIVE_VARIANT_REQUIRED")));
        }
    }

    private List<SelectedOption> resolveAndValidateTenantOptions(UUID tenantId, List<OptionSelectionPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return List.of();
        }
        List<UUID> sortedAttrIds = pairs.stream()
                .map(OptionSelectionPair::attributeId)
                .distinct()
                .sorted()
                .toList();
        List<AttributeDefinition> lockedAttrs = attributeRepository.lockAttributesForShare(tenantId, sortedAttrIds);
        Map<UUID, AttributeDefinition> attrMap = new LinkedHashMap<>();
        for (AttributeDefinition attr : lockedAttrs) {
            attrMap.put(attr.id(), attr);
        }

        List<UUID> valIds =
                pairs.stream().map(OptionSelectionPair::attributeValueId).toList();
        Map<UUID, AttributeValue> valMap = new LinkedHashMap<>();
        for (AttributeValue val : attributeRepository.findValuesByIds(tenantId, valIds)) {
            valMap.put(val.id(), val);
        }

        List<FieldViolation> violations = new ArrayList<>();
        List<SelectedOption> resolved = new ArrayList<>(pairs.size());
        for (int i = 0; i < pairs.size(); i++) {
            OptionSelectionPair pair = pairs.get(i);
            String ptr = "/options/" + i;
            AttributeDefinition attr = attrMap.get(pair.attributeId());
            if (attr == null) {
                violations.add(new FieldViolation(
                        ptr + "/attributeId",
                        "Referenced attribute was not found in this workspace.",
                        "ATTRIBUTE_NOT_FOUND"));
                continue;
            }
            if (!attr.variantAxis()) {
                violations.add(new FieldViolation(
                        ptr + "/attributeId",
                        "Attribute '" + attr.code() + "' is not configured as a variant axis.",
                        "ATTRIBUTE_NOT_VARIANT_AXIS"));
                continue;
            }
            AttributeValue val = valMap.get(pair.attributeValueId());
            if (val == null || !val.attributeId().equals(attr.id())) {
                violations.add(new FieldViolation(
                        ptr + "/attributeValueId",
                        "Attribute value does not belong to attribute '" + attr.code() + "' in this workspace.",
                        "ATTRIBUTE_VALUE_INVALID"));
                continue;
            }
            resolved.add(new SelectedOption(attr.id(), attr.code(), attr.label(), val.id(), val.code(), val.label()));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Variant option selection validation failed.", violations);
        }
        return List.copyOf(resolved);
    }

    private static ValidatedVariantInput validateCreateInput(CreateVariantRequest request) {
        List<FieldViolation> violations = new ArrayList<>();
        String sku = VariantInputPolicy.normalizeSku(request.sku(), "/sku", violations);
        String currency = VariantInputPolicy.validateAndNormalizeCurrency(request.currency(), "/currency", violations);
        VariantInputPolicy.validatePricing(
                request.pricePaise(), request.compareAtPaise(), "/pricePaise", "/compareAtPaise", violations);
        VariantInputPolicy.validateWeightG(request.weightG(), "/weightG", violations);
        PackageDimensions dimensions = PackageDimensions.normalizeAndValidate(
                toDomainDimensions(request.dimensions()), "/dimensions", violations);
        List<OptionSelectionPair> pairs = toPairs(request.options());
        String signature = VariantInputPolicy.computeCanonicalOptionSignature(pairs, "/options", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Variant validation failed.", violations);
        }
        return new ValidatedVariantInput(
                sku,
                signature,
                request.pricePaise(),
                request.compareAtPaise(),
                currency,
                request.weightG(),
                dimensions,
                pairs);
    }

    private static ProductVariant applyScalarUpdates(
            ProductVariant existing,
            UpdateVariantRequest request,
            String nextOptionSignature,
            List<SelectedOption> resolvedOptions,
            Instant now,
            List<String> changedFields) {
        List<FieldViolation> violations = new ArrayList<>();
        String sku = resolveUpdatedSku(existing.sku(), request.sku(), changedFields, violations);
        long pricePaise = resolveUpdatedPrice(existing.pricePaise(), request.pricePaise(), changedFields);
        Long compareAt = resolveUpdatedCompareAt(
                existing.compareAtPaise(), request.compareAtPaise(), request.clearCompareAtPrice(), changedFields);
        VariantInputPolicy.validatePricing(pricePaise, compareAt, "/pricePaise", "/compareAtPaise", violations);

        String currency = request.currency() == null
                ? existing.currency()
                : VariantInputPolicy.validateAndNormalizeCurrency(request.currency(), "/currency", violations);
        int weightG = resolveUpdatedWeight(existing.weightG(), request.weightG(), changedFields, violations);
        PackageDimensions dimensions = resolveUpdatedDimensions(
                existing.dimensions(), request.dimensions(), request.clearDimensions(), changedFields, violations);
        boolean active = request.active() == null ? existing.active() : request.active();
        if (active != existing.active()) {
            changedFields.add("active");
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Variant validation failed.", violations);
        }
        return new ProductVariant(
                existing.id(),
                existing.tenantId(),
                existing.productId(),
                sku,
                nextOptionSignature,
                pricePaise,
                compareAt,
                currency,
                active,
                weightG,
                dimensions,
                resolvedOptions,
                existing.version() + 1L,
                existing.createdAt(),
                now);
    }

    private static String resolveUpdatedSku(
            String existingSku, String requestedSku, List<String> changedFields, List<FieldViolation> violations) {
        String sku =
                requestedSku == null ? existingSku : VariantInputPolicy.normalizeSku(requestedSku, "/sku", violations);
        if (!Objects.equals(sku, existingSku)) {
            changedFields.add("sku");
        }
        return sku;
    }

    private static long resolveUpdatedPrice(long existingPrice, Long requestedPrice, List<String> changedFields) {
        long pricePaise = requestedPrice == null ? existingPrice : requestedPrice;
        if (pricePaise != existingPrice) {
            changedFields.add("pricePaise");
        }
        return pricePaise;
    }

    private static Long resolveUpdatedCompareAt(
            Long existingCompareAt, Long requestedCompareAt, Boolean clearCompareAt, List<String> changedFields) {
        Long compareAt = existingCompareAt;
        if (Boolean.TRUE.equals(clearCompareAt)) {
            compareAt = null;
        } else if (requestedCompareAt != null) {
            compareAt = requestedCompareAt;
        }
        if (!Objects.equals(compareAt, existingCompareAt)) {
            changedFields.add("compareAtPaise");
        }
        return compareAt;
    }

    private static int resolveUpdatedWeight(
            int existingWeight, Integer requestedWeight, List<String> changedFields, List<FieldViolation> violations) {
        int weightG = requestedWeight == null ? existingWeight : requestedWeight;
        if (weightG != existingWeight) {
            changedFields.add("weightG");
        }
        VariantInputPolicy.validateWeightG(weightG, "/weightG", violations);
        return weightG;
    }

    private static PackageDimensions resolveUpdatedDimensions(
            PackageDimensions existingDimensions,
            PackageDimensionsDto requestedDimensions,
            Boolean clearDimensions,
            List<String> changedFields,
            List<FieldViolation> violations) {
        if (Boolean.TRUE.equals(clearDimensions)) {
            if (existingDimensions != null) {
                changedFields.add("dimensions");
            }
            return null;
        }
        if (requestedDimensions != null) {
            changedFields.add("dimensions");
            return PackageDimensions.normalizeAndValidate(
                    toDomainDimensions(requestedDimensions), "/dimensions", violations);
        }
        return existingDimensions;
    }

    private static CommerceOsException mapVariantConflict(DuplicateKeyException ex) {
        String msg = ex.getMessage();
        if (msg != null && msg.contains("uk_product_variants_product_option_sig")) {
            return CommerceOsException.conflict(
                    "A variant with the same option axis combination already exists on this product.");
        }
        return CommerceOsException.conflict("A variant with this SKU already exists in this workspace.");
    }

    private static List<OptionSelectionPair> toPairs(List<VariantOptionSelectionRequest> options) {
        if (options == null || options.isEmpty()) {
            return List.of();
        }
        return options.stream()
                .map(o -> o == null ? null : new OptionSelectionPair(o.attributeId(), o.attributeValueId()))
                .toList();
    }

    private static PackageDimensions toDomainDimensions(PackageDimensionsDto dto) {
        if (dto == null) {
            return null;
        }
        return new PackageDimensions(dto.unit(), dto.length(), dto.width(), dto.height());
    }

    private static VariantResponse toResponse(ProductVariant v) {
        PackageDimensionsDto dimDto = v.dimensions() == null
                ? null
                : new PackageDimensionsDto(
                        v.dimensions().unit(),
                        v.dimensions().length(),
                        v.dimensions().width(),
                        v.dimensions().height());
        List<VariantOptionResponse> optDtos = v.selectedOptions().stream()
                .map(o -> new VariantOptionResponse(
                        o.attributeId(),
                        o.attributeCode(),
                        o.attributeLabel(),
                        o.attributeValueId(),
                        o.valueCode(),
                        o.valueLabel()))
                .toList();
        return new VariantResponse(
                v.id(),
                v.productId(),
                v.sku(),
                v.optionSignature(),
                v.pricePaise(),
                v.compareAtPaise(),
                v.currency(),
                v.active(),
                v.weightG(),
                dimDto,
                optDtos,
                v.version(),
                v.createdAt(),
                v.updatedAt());
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, UUID variantId, Map<String, Object> metadata, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                "variant:" + variantId,
                AuditResult.SUCCESS,
                metadata,
                now,
                MDC.get("traceId")));
    }

    private record ValidatedVariantInput(
            String sku,
            String optionSignature,
            long pricePaise,
            Long compareAtPaise,
            String currency,
            int weightG,
            PackageDimensions dimensions,
            List<OptionSelectionPair> optionPairs) {}
}
