package com.commerceos.storefront.application;

import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCategoryRef;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableAttribute;
import com.commerceos.catalog.application.PublicCatalogModels.PublicMediaBinary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductQuery;
import com.commerceos.catalog.application.PublicCatalogModels.PublicSearchSuggestion;
import com.commerceos.catalog.application.PublicCatalogModels.PublicVariantDetail;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.InventorySnapshot;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigurationPreviewRequest;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigurationPreviewResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontMerchantInfo;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontPageResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontSectionResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontThemeResponse;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.StorefrontTheme;
import com.commerceos.storefront.internal.cache.StorefrontCacheService;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import com.commerceos.storefront.internal.persistence.StorefrontJdbcRepository;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Application service orchestrating anonymous, tenant-isolated public storefront reads,
 * rate-limited search suggestions, and sanitized derivative delivery.
 */
@Service
public class StorefrontReadService {

    private static final String SUGGEST_RATE_LIMIT_SCOPE = "storefront-suggest";
    private static final String PREVIEW_RATE_LIMIT_SCOPE = "storefront-config-preview";
    private static final long MAX_SAFE_JS_PAISE = 9_007_199_254_740_991L;

    private final TenantDirectory tenantDirectory;
    private final StorefrontJdbcRepository storefrontRepository;
    private final CatalogReadFacade catalogReadFacade;
    private final InventoryReadFacade inventoryReadFacade;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PublicRateLimiter publicRateLimiter;
    private final StorefrontProperties properties;
    private final StorefrontCacheService cacheService;
    private final UsageQuotaPort usageQuotaPort;

    public StorefrontReadService(
            TenantDirectory tenantDirectory,
            StorefrontJdbcRepository storefrontRepository,
            CatalogReadFacade catalogReadFacade,
            InventoryReadFacade inventoryReadFacade,
            TenantTransactionExecutor tenantTxExecutor,
            PublicRateLimiter publicRateLimiter,
            StorefrontProperties properties,
            StorefrontCacheService cacheService,
            UsageQuotaPort usageQuotaPort) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.storefrontRepository =
                Objects.requireNonNull(storefrontRepository, "storefrontRepository must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.publicRateLimiter = Objects.requireNonNull(publicRateLimiter, "publicRateLimiter must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.cacheService = Objects.requireNonNull(cacheService, "cacheService must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
    }

    public StorefrontConfigResponse getConfig() {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        var cachedTheme = cacheService.getCachedTheme(tenantId);
        var cachedSlugs = cacheService.getCachedPublishedSlugs(tenantId);
        String observedGen = (cachedTheme.isEmpty() || cachedSlugs.isEmpty()) ? cacheService.currentGen(tenantId) : "0";

        var configData = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            PublicTenantProfile profile = tenantDirectory
                    .findPublicTenantProfile(tenantId)
                    .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant not found."));
            StorefrontThemeResponse themeDto = cachedTheme.orElseGet(() -> {
                StorefrontTheme theme = storefrontRepository
                        .findPublishedTheme(tenantId)
                        .orElseThrow(() -> CommerceOsException.of(
                                ApiErrorCode.NOT_FOUND, "Published storefront theme not found."));
                return new StorefrontThemeResponse(
                        theme.id(), theme.presetCode(), theme.revision(), theme.settings(), theme.publishedAt());
            });
            List<String> slugs =
                    cachedSlugs.orElseGet(() -> storefrontRepository.listPublishedPageSlugsExcluding(tenantId, "home"));
            return new Object[] {profile, themeDto, slugs};
        });
        PublicTenantProfile profile = (PublicTenantProfile) configData[0];
        StorefrontThemeResponse themeResponse = (StorefrontThemeResponse) configData[1];
        @SuppressWarnings("unchecked")
        List<String> publishedPageSlugs = (List<String>) configData[2];
        if (cachedTheme.isEmpty()) {
            cacheService.putCachedTheme(tenantId, observedGen, themeResponse);
        }
        if (cachedSlugs.isEmpty()) {
            cacheService.putCachedPublishedSlugs(tenantId, observedGen, publishedPageSlugs);
        }

        List<PublicCategoryRef> categories = catalogReadFacade.listVisibleCategories(tenantId);
        List<PublicFilterableAttribute> filterableAttributes = catalogReadFacade.listFilterableAttributes(tenantId);

        StorefrontMerchantInfo merchant = new StorefrontMerchantInfo(
                profile.slug(),
                profile.displayName(),
                profile.legalName(),
                profile.supportEmail(),
                profile.supportPhone(),
                profile.grievanceOfficerName(),
                profile.grievanceOfficerContact());
        boolean showPlatformBadge = !usageQuotaPort.canRemovePlatformBadge(tenantId);
        return new StorefrontConfigResponse(
                merchant, themeResponse, publishedPageSlugs, categories, filterableAttributes, showPlatformBadge);
    }

    public StorefrontPageResponse getPage(String rawSlug) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        var cachedPage = cacheService.getCachedPage(tenantId, slug);
        if (cachedPage.isPresent()) {
            return cachedPage.get();
        }
        String observedGen = cacheService.currentGen(tenantId);
        StorefrontPageResponse pageResponse = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            StorefrontPage page = storefrontRepository
                    .findPublishedPageBySlug(tenantId, slug)
                    .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Storefront page not found."));
            List<PageSection> sections = storefrontRepository.findSectionsByPageId(tenantId, page.id());
            List<StorefrontSectionResponse> sectionDtos = sections.stream()
                    .map(s ->
                            new StorefrontSectionResponse(s.id(), s.type(), s.position(), s.props(), s.schemaVersion()))
                    .toList();
            return new StorefrontPageResponse(
                    page.id(), page.slug(), page.title(), page.seo(), page.bodyText(), page.publishedAt(), sectionDtos);
        });
        cacheService.putCachedPage(tenantId, slug, observedGen, pageResponse);
        return pageResponse;
    }

    public PublicProductPage searchProducts(PublicProductQuery query) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return catalogReadFacade.searchPublicProducts(tenantId, query);
    }

    public PublicProductDetail getProductBySlug(String slug) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        PublicProductDetail detail = catalogReadFacade
                .findPublicProductBySlug(tenantId, slug)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Product not found."));

        List<UUID> variantIds =
                detail.variants().stream().map(PublicVariantDetail::id).toList();
        Map<UUID, InventorySnapshot> inventoryByVariant =
                inventoryReadFacade.findActiveInventoryByVariantIds(tenantId, variantIds);
        List<PublicVariantDetail> enrichedVariants = detail.variants().stream()
                .map(v -> {
                    InventorySnapshot snap = inventoryByVariant.get(v.id());
                    boolean available = snap != null && snap.available() > 0;
                    return new PublicVariantDetail(
                            v.id(),
                            v.sku(),
                            v.optionSignature(),
                            v.pricePaise(),
                            v.compareAtPaise(),
                            v.currency(),
                            v.weightG(),
                            v.dimensions(),
                            v.options(),
                            available);
                })
                .toList();

        return new PublicProductDetail(
                detail.id(),
                detail.slug(),
                detail.title(),
                detail.description(),
                detail.countryOfOrigin(),
                detail.codAllowed(),
                detail.minPricePaise(),
                detail.maxPricePaise(),
                detail.compareAtPaise(),
                detail.currency(),
                detail.sizeGuide(),
                enrichedVariants,
                detail.images(),
                detail.categories(),
                detail.attributes(),
                detail.addons(),
                detail.publishedAt());
    }

    public PublicCollectionPage listCollections(String cursor, Integer limit) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return catalogReadFacade.listPublicCollections(tenantId, cursor, limit);
    }

    public PublicCollectionDetail getCollectionBySlug(String slug, String cursor, Integer limit) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return catalogReadFacade
                .findPublicCollectionBySlug(tenantId, slug, cursor, limit)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Collection not found."));
    }

    public List<PublicSearchSuggestion> suggestProducts(String query, Integer limit, HttpServletRequest request) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        StorefrontProperties.RateLimitProperties rateLimit = properties.search().rateLimit();
        publicRateLimiter.checkTenantIpLimit(
                SUGGEST_RATE_LIMIT_SCOPE,
                tenantId,
                request,
                rateLimit.suggestionsMaxPerIp(),
                rateLimit.window(),
                rateLimit.redisOutagePolicy());
        return catalogReadFacade.suggestPublicProducts(tenantId, query, limit);
    }

    public PublicMediaBinary getMediaBinary(UUID mediaId) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        return catalogReadFacade
                .fetchPublicMediaBinary(tenantId, mediaId)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Published media not found."));
    }

    public StorefrontConfigurationPreviewResponse previewProductConfiguration(
            String rawSlug, StorefrontConfigurationPreviewRequest request, HttpServletRequest httpRequest) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        publicRateLimiter.checkTenantIpLimit(
                PREVIEW_RATE_LIMIT_SCOPE, tenantId, httpRequest, 60, Duration.ofMinutes(1), OutagePolicy.FAIL_CLOSED);
        Objects.requireNonNull(request, "request must not be null");
        String slug = StorefrontSchemaPolicy.normalizePageSlug(rawSlug);
        int quantity = request.quantity() == null ? 1 : request.quantity();
        if (quantity < 1 || quantity > 50) {
            throw CommerceOsException.validationFailed(
                    "Invalid configuration quantity.",
                    List.of(new FieldViolation("/quantity", "Quantity must be between 1 and 50.", "INVALID_QUANTITY")));
        }

        PublicProductDetail detail = catalogReadFacade
                .findPublicProductBySlug(tenantId, slug)
                .orElseThrow(() -> CommerceOsException.of(ApiErrorCode.NOT_FOUND, "Product not found."));

        ValidatedProductConfiguration validated =
                catalogReadFacade.validateProductConfiguration(new ValidateProductConfigurationCommand(
                        tenantId,
                        detail.id(),
                        request.variantId(),
                        request.selections() == null ? List.of() : request.selections(),
                        true));

        long configuredUnitPaise = validated.configuredUnitPrice().amountMinor();
        long lineSubtotalPaise;
        try {
            lineSubtotalPaise = Math.multiplyExact(configuredUnitPaise, quantity);
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Configuration subtotal overflow.",
                    List.of(new FieldViolation(
                            "/quantity", "Calculated subtotal exceeds safe bounds.", "MONETARY_OVERFLOW")));
        }
        if (lineSubtotalPaise > MAX_SAFE_JS_PAISE) {
            throw CommerceOsException.validationFailed(
                    "Configuration subtotal overflow.",
                    List.of(new FieldViolation(
                            "/quantity", "Calculated subtotal exceeds safe bounds.", "MONETARY_OVERFLOW")));
        }

        Map<UUID, InventorySnapshot> inventory =
                inventoryReadFacade.findActiveInventoryByVariantIds(tenantId, List.of(validated.variantId()));
        InventorySnapshot snap = inventory.get(validated.variantId());
        boolean inStock = snap != null && snap.available() > 0;

        return new StorefrontConfigurationPreviewResponse(
                validated.productId(),
                validated.variantId(),
                validated.baseSku(),
                quantity,
                validated.configuredUnitPrice().currency(),
                validated.baseUnitPrice().amountMinor(),
                validated.addonTotalDelta().amountMinor(),
                configuredUnitPaise,
                lineSubtotalPaise,
                inStock,
                validated.configurationHash(),
                validated.selections());
    }
}
