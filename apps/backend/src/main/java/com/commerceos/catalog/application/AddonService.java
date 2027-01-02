package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonDefinitionResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonPageResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.CreateAddonRequest;
import com.commerceos.catalog.application.CatalogAddonDtos.ProductAddonBindingRequest;
import com.commerceos.catalog.application.CatalogAddonDtos.ProductAddonBindingResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.ProductAddonsResponse;
import com.commerceos.catalog.application.CatalogAddonDtos.ReplaceProductAddonsRequest;
import com.commerceos.catalog.application.CatalogAddonDtos.UpdateAddonRequest;
import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonInputPolicy;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema;
import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductAddonBinding;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.internal.entitlement.CatalogEntitlementPolicy;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedCursor;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Application service managing generic tenant-scoped add-on definitions ({@code addon_definitions})
 * and constrained product bindings ({@code product_addons}) with canonical locking and audit trails.
 */
@Service
public class AddonService {

    private static final String CURSOR_SCOPE = "ADDONS";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final AddonJdbcRepository addonRepository;
    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final CatalogEntitlementPolicy entitlementPolicy;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CatalogCursorCodec cursorCodec;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public AddonService(
            MerchantAuthorizationGuard authorizationGuard,
            AddonJdbcRepository addonRepository,
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            CatalogEntitlementPolicy entitlementPolicy,
            TenantTransactionExecutor tenantTxExecutor,
            CatalogCursorCodec cursorCodec,
            AuditRecorder auditRecorder,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.addonRepository = Objects.requireNonNull(addonRepository, "addonRepository must not be null");
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.entitlementPolicy = Objects.requireNonNull(entitlementPolicy, "entitlementPolicy must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public AddonPageResponse listAddons(
            AuthenticatedActor actor,
            UUID tenantId,
            AddonType typeFilter,
            Boolean activeFilter,
            String cursor,
            Integer limit) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        int pageSize = normalizeLimit(limit);
        String filterFingerprint = "type=" + typeFilter + ";active=" + activeFilter;
        DecodedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeAndVerify(cursor, tenantId, CURSOR_SCOPE, filterFingerprint);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<AddonDefinition> rows = addonRepository.listKeyset(
                    tenantId,
                    typeFilter,
                    activeFilter,
                    decoded == null ? null : decoded.createdAt(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<AddonDefinition> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            List<AddonDefinitionResponse> responses = new ArrayList<>(pageItems.size());
            for (AddonDefinition def : pageItems) {
                responses.add(CatalogAddonMapper.toResponse(def, lookupComponentSku(tenantId, def)));
            }
            String nextCursor = hasMore
                    ? cursorCodec.encode(
                            tenantId,
                            CURSOR_SCOPE,
                            filterFingerprint,
                            pageItems.getLast().createdAt(),
                            pageItems.getLast().id())
                    : null;
            return new AddonPageResponse(responses, nextCursor, hasMore);
        });
    }

    public AddonDefinitionResponse getAddon(AuthenticatedActor actor, UUID tenantId, UUID addonId) {
        Objects.requireNonNull(addonId, "addonId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            AddonDefinition def = addonRepository
                    .findById(tenantId, addonId)
                    .orElseThrow(() -> CommerceOsException.notFound("Add-on definition was not found."));
            return CatalogAddonMapper.toResponse(def, lookupComponentSku(tenantId, def));
        });
    }

    public AddonDefinitionResponse createAddon(AuthenticatedActor actor, UUID tenantId, CreateAddonRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        List<FieldViolation> violations = new ArrayList<>();
        String code = AddonInputPolicy.normalizeAddonCode(request.code(), "/code", violations);
        String label = CatalogInputPolicy.normalizeSingleLineText(
                request.label(), "/label", "Add-on label", AddonInputPolicy.MAX_ADDON_LABEL_LENGTH, true, violations);
        long pricePaise = AddonInputPolicy.validatePricePaise(request.pricePaise(), "/pricePaise", violations);
        String currency = VariantInputPolicy.validateAndNormalizeCurrency(request.currency(), "/currency", violations);
        if (request.type() == null) {
            violations.add(new FieldViolation("/type", "Add-on type is required.", "REQUIRED"));
        }
        AddonValidationSchema schema = request.type() == null
                ? null
                : CatalogAddonMapper.parseSchemaDto(
                        request.type(), request.validationSchema(), "/validationSchema", violations);
        validateComponentPresenceForType(request.type(), request.componentVariantId(), violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Add-on validation failed.", violations);
        }

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            boolean initialActive = request.active() == null || request.active();
            entitlementPolicy.checkAddonCreationAllowed(tenantId, tenant.status(), initialActive);

            String componentSku = null;
            if (request.type() == AddonType.OPTION_COMPONENT) {
                componentSku = validateAndLockComponentVariant(tenantId, request.componentVariantId());
            }

            AddonDefinition def = new AddonDefinition(
                    UUID.randomUUID(),
                    tenantId,
                    code,
                    request.type(),
                    label,
                    pricePaise,
                    currency,
                    schema,
                    request.componentVariantId(),
                    request.active() == null || request.active(),
                    1L,
                    now,
                    now);
            try {
                addonRepository.insertDefinition(def);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict(
                        "An add-on with code '" + code + "' already exists in this workspace.");
            }

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "ADDON_CREATED",
                    "addon:" + def.id(),
                    Map.of(
                            "code", def.code(),
                            "type", def.type().name(),
                            "pricePaise", def.pricePaise(),
                            "active", def.active(),
                            "version", def.version()),
                    now);
            return CatalogAddonMapper.toResponse(def, componentSku);
        });
    }

    public AddonDefinitionResponse updateAddon(
            AuthenticatedActor actor, UUID tenantId, UUID addonId, long expectedVersion, UpdateAddonRequest request) {
        Objects.requireNonNull(addonId, "addonId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        return txTemplate.execute(status -> {
            TenantRecord tenant = authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.CATALOG_WRITE);
            entitlementPolicy.lockAddonCounterBeforeDomain(tenantId);

            AddonDefinition existing = addonRepository
                    .lockById(tenantId, addonId)
                    .orElseThrow(() -> CommerceOsException.notFound("Add-on definition was not found."));
            if (existing.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Add-on ETag version mismatch; reload and retry.");
            }

            AddonDefinition candidate = validateAndPrepareUpdate(existing, request, now);
            String componentSku = resolveComponentSkuForUpdate(tenantId, existing, candidate);
            if (candidate.validationSchema() instanceof AddonValidationSchema.NumberAddonSchema nextNum
                    && !nextNum.equals(existing.validationSchema())
                    && addonRepository.existsIncompatibleNumberBinding(
                            tenantId, addonId, nextNum.minDigits(), nextNum.maxDigits())) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Updated NUMBER schema digit bounds conflict with existing product add-on constraints.");
            }
            if (existing.active()
                    && !candidate.active()
                    && addonRepository.existsPublishedRequiredBinding(tenantId, addonId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Add-on cannot be deactivated while required by a PUBLISHED product.");
            }

            int rows = addonRepository.updateWithVersion(candidate, expectedVersion);
            if (rows != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent add-on modification detected.");
            }
            entitlementPolicy.handleAddonActivationTransition(
                    tenantId, tenant.status(), existing.active(), candidate.active());

            recordUpdateAudit(tenantId, workspace.merchantUserId(), existing, candidate, now);
            return CatalogAddonMapper.toResponse(candidate, componentSku);
        });
    }

    private String resolveComponentSkuForUpdate(UUID tenantId, AddonDefinition existing, AddonDefinition candidate) {
        if (candidate.type() != AddonType.OPTION_COMPONENT || candidate.componentVariantId() == null) {
            return null;
        }
        boolean componentChanged = !Objects.equals(candidate.componentVariantId(), existing.componentVariantId());
        boolean validateStrict = candidate.active() || componentChanged;
        String sku = validateStrict
                ? validateAndLockComponentVariant(tenantId, candidate.componentVariantId())
                : lookupComponentSku(tenantId, candidate);
        if (componentChanged) {
            ProductVariant variant = variantRepository
                    .lockForShareById(tenantId, candidate.componentVariantId())
                    .orElse(null);
            if (variant != null
                    && addonRepository.existsBindingToProduct(tenantId, existing.id(), variant.productId())) {
                throw CommerceOsException.validationFailed(
                        "Self-component binding is forbidden.",
                        List.of(new FieldViolation(
                                "/componentVariantId",
                                "Add-on cannot reference a variant belonging to a product already bound to this add-on.",
                                "SELF_COMPONENT_BINDING")));
            }
        }
        return sku;
    }

    private void recordUpdateAudit(
            UUID tenantId, UUID actorUserId, AddonDefinition existing, AddonDefinition candidate, Instant now) {
        String action = candidate.active() != existing.active()
                ? (candidate.active() ? "ADDON_ACTIVATED" : "ADDON_DEACTIVATED")
                : "ADDON_UPDATED";
        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("code", candidate.code());
        auditMeta.put("type", candidate.type().name());
        auditMeta.put("pricePaise", candidate.pricePaise());
        auditMeta.put("active", candidate.active());
        auditMeta.put("version", candidate.version());
        if (candidate.componentVariantId() != null) {
            auditMeta.put("componentVariantId", candidate.componentVariantId().toString());
        }
        recordAudit(tenantId, actorUserId, action, "addon:" + candidate.id(), auditMeta, now);
    }

    public ProductAddonsResponse getProductAddons(AuthenticatedActor actor, UUID tenantId, UUID productId) {
        Objects.requireNonNull(productId, "productId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_READ);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Product product = productRepository
                    .findById(tenantId, productId)
                    .orElseThrow(() -> CommerceOsException.notFound("Product was not found."));
            List<ProductAddonBindingResponse> items =
                    addonRepository.findBoundAddonsWithDetails(tenantId, productId).stream()
                            .map(CatalogAddonMapper::toBindingResponse)
                            .toList();
            return new ProductAddonsResponse(product.id(), product.version(), items);
        });
    }

    public ProductAddonsResponse replaceProductAddons(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID productId,
            long expectedVersion,
            ReplaceProductAddonsRequest request) {
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        AuthorizedMerchantWorkspace workspace =
                authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.CATALOG_WRITE);
        Instant now = clock.instant();

        List<ProductAddonBindingRequest> rawBindings = validateDistinctBindingsInput(request.bindings());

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
                        ApiErrorCode.INVALID_TRANSITION, "Archived products cannot modify add-on bindings.");
            }

            List<ProductAddonBinding> prepared = validateAndBuildBindings(tenantId, product, rawBindings, now);
            addonRepository.replaceProductAddons(tenantId, productId, prepared);
            int bumped = productRepository.bumpVersion(tenantId, productId, expectedVersion, now);
            if (bumped != 1) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Concurrent product modification detected.");
            }

            recordAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "PRODUCT_ADDONS_UPDATED",
                    "product:" + productId,
                    Map.of(
                            "addonCount", prepared.size(),
                            "addonIds",
                                    prepared.stream()
                                            .map(b -> b.addonId().toString())
                                            .toList(),
                            "productVersion", expectedVersion + 1L),
                    now);

            List<ProductAddonBindingResponse> items =
                    addonRepository.findBoundAddonsWithDetails(tenantId, productId).stream()
                            .map(CatalogAddonMapper::toBindingResponse)
                            .toList();
            return new ProductAddonsResponse(productId, expectedVersion + 1L, items);
        });
    }

    private AddonDefinition validateAndPrepareUpdate(
            AddonDefinition existing, UpdateAddonRequest request, Instant now) {
        List<FieldViolation> violations = new ArrayList<>();
        String nextLabel = existing.label();
        if (request.label() != null) {
            nextLabel = CatalogInputPolicy.normalizeSingleLineText(
                    request.label(),
                    "/label",
                    "Add-on label",
                    AddonInputPolicy.MAX_ADDON_LABEL_LENGTH,
                    true,
                    violations);
        }
        long nextPrice = existing.pricePaise();
        if (request.pricePaise() != null) {
            nextPrice = AddonInputPolicy.validatePricePaise(request.pricePaise(), "/pricePaise", violations);
        }
        AddonValidationSchema nextSchema = existing.validationSchema();
        if (request.validationSchema() != null) {
            nextSchema = CatalogAddonMapper.parseSchemaDto(
                    existing.type(), request.validationSchema(), "/validationSchema", violations);
        }
        UUID nextComponentId = existing.componentVariantId();
        if (request.componentVariantId() != null) {
            if (existing.type() != AddonType.OPTION_COMPONENT) {
                violations.add(new FieldViolation(
                        "/componentVariantId",
                        "componentVariantId applies strictly to OPTION_COMPONENT add-ons.",
                        "INCOMPATIBLE_COMPONENT_REFERENCE"));
            } else {
                nextComponentId = request.componentVariantId();
            }
        }
        boolean nextActive = request.active() != null ? request.active() : existing.active();
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Add-on validation failed.", violations);
        }
        return new AddonDefinition(
                existing.id(),
                existing.tenantId(),
                existing.code(),
                existing.type(),
                nextLabel,
                nextPrice,
                existing.currency(),
                nextSchema,
                nextComponentId,
                nextActive,
                existing.version() + 1L,
                existing.createdAt(),
                now);
    }

    private List<ProductAddonBinding> validateAndBuildBindings(
            UUID tenantId, Product product, List<ProductAddonBindingRequest> rawBindings, Instant now) {
        if (rawBindings.isEmpty()) {
            return List.of();
        }
        List<UUID> sortedAddonIds = rawBindings.stream()
                .map(ProductAddonBindingRequest::addonId)
                .distinct()
                .sorted()
                .toList();
        List<AddonDefinition> lockedDefs = addonRepository.lockForShareByIds(tenantId, sortedAddonIds);
        Map<UUID, AddonDefinition> defMap = new LinkedHashMap<>();
        for (AddonDefinition def : lockedDefs) {
            defMap.put(def.id(), def);
        }

        List<FieldViolation> violations = new ArrayList<>();
        List<ProductAddonBinding> result = new ArrayList<>(rawBindings.size());
        for (int i = 0; i < rawBindings.size(); i++) {
            ProductAddonBindingRequest req = rawBindings.get(i);
            String ptr = "/bindings/" + i;
            AddonDefinition def = defMap.get(req.addonId());
            if (def == null) {
                violations.add(new FieldViolation(
                        ptr + "/addonId", "Referenced add-on was not found in this workspace.", "ADDON_NOT_FOUND"));
                continue;
            }
            ProductAddonConstraints constraints = CatalogAddonMapper.parseConstraintsDto(req.constraints());
            AddonInputPolicy.validateBindingConstraints(
                    def.validationSchema(), constraints, ptr + "/constraints", violations);

            if (def.type() == AddonType.OPTION_COMPONENT) {
                validateComponentBindingEligibility(
                        tenantId, product.id(), def, constraints.required(), ptr, violations);
            } else if (constraints.required() && !def.active()) {
                violations.add(new FieldViolation(
                        ptr + "/addonId",
                        "Required add-on '" + def.code() + "' must be active.",
                        "REQUIRED_ADDON_INACTIVE"));
            }

            result.add(new ProductAddonBinding(
                    UUID.randomUUID(), tenantId, product.id(), def.id(), def.type(), constraints, i, now));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product add-on binding failed.", violations);
        }
        return result;
    }

    private void validateComponentBindingEligibility(
            UUID tenantId,
            UUID productId,
            AddonDefinition def,
            boolean requiredBinding,
            String pointer,
            List<FieldViolation> violations) {
        ProductVariant component = variantRepository
                .lockForShareById(tenantId, def.componentVariantId())
                .orElse(null);
        if (component == null) {
            violations.add(new FieldViolation(
                    pointer + "/addonId", "Component variant was not found in this workspace.", "COMPONENT_NOT_FOUND"));
            return;
        }
        if (component.productId().equals(productId)) {
            violations.add(new FieldViolation(
                    pointer + "/addonId",
                    "Product cannot bind an OPTION_COMPONENT add-on referencing its own variant.",
                    "SELF_COMPONENT_BINDING"));
            return;
        }
        if (requiredBinding && !def.active()) {
            violations.add(new FieldViolation(
                    pointer + "/addonId", "Required component add-on must be active.", "REQUIRED_ADDON_INACTIVE"));
            return;
        }
        if (requiredBinding) {
            Product componentParent =
                    productRepository.findById(tenantId, component.productId()).orElse(null);
            if (componentParent == null
                    || !CatalogAddonMapper.isVariantEligibleForComponent(component, componentParent.status())) {
                violations.add(new FieldViolation(
                        pointer + "/addonId",
                        "Required component variant must be active and non-archived.",
                        "COMPONENT_UNAVAILABLE"));
            }
        }
    }

    private String validateAndLockComponentVariant(UUID tenantId, UUID componentVariantId) {
        List<FieldViolation> violations = new ArrayList<>();
        ProductVariant variant =
                variantRepository.lockForShareById(tenantId, componentVariantId).orElse(null);
        if (variant == null) {
            violations.add(new FieldViolation(
                    "/componentVariantId",
                    "Referenced component variant was not found in this workspace.",
                    "COMPONENT_VARIANT_NOT_FOUND"));
            throw CommerceOsException.validationFailed("Component variant validation failed.", violations);
        }
        Product parent =
                productRepository.findById(tenantId, variant.productId()).orElse(null);
        if (parent == null || parent.status() == ProductStatus.ARCHIVED) {
            violations.add(new FieldViolation(
                    "/componentVariantId",
                    "Component parent product is archived or unavailable.",
                    "COMPONENT_PRODUCT_ARCHIVED"));
        } else if (!variant.active()
                || !Money.INR.equals(variant.currency())
                || variant.weightG() <= 0
                || variant.pricePaise() < 0L) {
            violations.add(new FieldViolation(
                    "/componentVariantId",
                    "Referenced component variant must be active with valid INR price and shipping weight.",
                    "COMPONENT_VARIANT_INACTIVE"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Component variant validation failed.", violations);
        }
        return variant.sku();
    }

    private String lookupComponentSku(UUID tenantId, AddonDefinition def) {
        if (def.componentVariantId() == null) {
            return null;
        }
        return variantRepository
                .findById(tenantId, def.componentVariantId())
                .map(ProductVariant::sku)
                .orElse(null);
    }

    private static void validateComponentPresenceForType(
            AddonType type, UUID componentVariantId, List<FieldViolation> violations) {
        if (type == null) {
            return;
        }
        if (type == AddonType.OPTION_COMPONENT && componentVariantId == null) {
            violations.add(new FieldViolation(
                    "/componentVariantId", "componentVariantId is required for OPTION_COMPONENT add-ons.", "REQUIRED"));
        } else if (type != AddonType.OPTION_COMPONENT && componentVariantId != null) {
            violations.add(new FieldViolation(
                    "/componentVariantId",
                    "componentVariantId is forbidden for " + type + " add-ons.",
                    "INCOMPATIBLE_COMPONENT_REFERENCE"));
        }
    }

    private static List<ProductAddonBindingRequest> validateDistinctBindingsInput(
            List<ProductAddonBindingRequest> rawBindings) {
        List<FieldViolation> violations = new ArrayList<>();
        if (rawBindings == null) {
            violations.add(new FieldViolation("/bindings", "Bindings list is required.", "REQUIRED"));
            throw CommerceOsException.validationFailed("Product add-on binding failed.", violations);
        }
        if (rawBindings.size() > AddonInputPolicy.MAX_ADDONS_PER_PRODUCT) {
            violations.add(new FieldViolation(
                    "/bindings",
                    "A product supports at most " + AddonInputPolicy.MAX_ADDONS_PER_PRODUCT + " add-on bindings.",
                    "MAX_ITEMS"));
        }
        Set<UUID> seen = new LinkedHashSet<>();
        for (int i = 0; i < rawBindings.size(); i++) {
            ProductAddonBindingRequest entry = rawBindings.get(i);
            if (entry == null || entry.addonId() == null) {
                violations.add(new FieldViolation(
                        "/bindings/" + i + "/addonId", "Add-on identifier is required.", "REQUIRED"));
            } else if (!seen.add(entry.addonId())) {
                violations.add(new FieldViolation(
                        "/bindings/" + i + "/addonId",
                        "Duplicate add-on identifier in product bindings: " + entry.addonId(),
                        "DUPLICATE_ADDON"));
            }
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Product add-on binding failed.", violations);
        }
        return rawBindings;
    }

    private void recordAudit(
            UUID tenantId, UUID actorUserId, String action, String target, Map<String, Object> meta, Instant now) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorUserId.toString(),
                ActorType.MERCHANT_USER,
                null,
                action,
                target,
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
