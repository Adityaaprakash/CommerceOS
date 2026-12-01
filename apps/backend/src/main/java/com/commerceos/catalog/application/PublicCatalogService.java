package com.commerceos.catalog.application;

import com.commerceos.catalog.application.CatalogDtos.ResolvedSizeGuideDto;
import com.commerceos.catalog.application.CatalogVariantDtos.PackageDimensionsDto;
import com.commerceos.catalog.application.CatalogVariantDtos.VariantOptionResponse;
import com.commerceos.catalog.application.PublicCatalogModels.CatalogSortMode;
import com.commerceos.catalog.application.PublicCatalogModels.PublicAddonConstraints;
import com.commerceos.catalog.application.PublicCatalogModels.PublicAttributeTag;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCategoryRef;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionSummary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableAttribute;
import com.commerceos.catalog.application.PublicCatalogModels.PublicFilterableValue;
import com.commerceos.catalog.application.PublicCatalogModels.PublicMediaBinary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicMediaSummary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductAddon;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductCard;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductQuery;
import com.commerceos.catalog.application.PublicCatalogModels.PublicSearchSuggestion;
import com.commerceos.catalog.application.PublicCatalogModels.PublicVariantDetail;
import com.commerceos.catalog.domain.AddonDefinition;
import com.commerceos.catalog.domain.AddonInputPolicy;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.AddonValidationSchema.NumberAddonSchema;
import com.commerceos.catalog.domain.AddonValidationSchema.TextAddonSchema;
import com.commerceos.catalog.domain.AttributeDefinition;
import com.commerceos.catalog.domain.AttributeValue;
import com.commerceos.catalog.domain.CatalogCollection;
import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.Category;
import com.commerceos.catalog.domain.CategoryInputPolicy;
import com.commerceos.catalog.domain.MediaInputPolicy;
import com.commerceos.catalog.domain.PackageDimensions;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductAddonConstraints;
import com.commerceos.catalog.domain.ProductAttributeAssignment;
import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.domain.SizeGuide;
import com.commerceos.catalog.domain.SizeGuideOverride;
import com.commerceos.catalog.domain.VariantInputPolicy;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository;
import com.commerceos.catalog.internal.persistence.AddonJdbcRepository.BoundAddonDetail;
import com.commerceos.catalog.internal.persistence.AttributeJdbcRepository;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec;
import com.commerceos.catalog.internal.persistence.CatalogCursorCodec.DecodedTypedCursor;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository;
import com.commerceos.catalog.internal.persistence.CategoryJdbcRepository.VisibleCategoryNode;
import com.commerceos.catalog.internal.persistence.CollectionJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.AttributeFilterClause;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.CollectionCardRow;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.PublicMediaRef;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.PublicProductCardRow;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.PublicProductSearchCriteria;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.PublicSortMode;
import com.commerceos.catalog.internal.persistence.ProductSearchRepository.PublicSuggestionRow;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.catalog.internal.persistence.SizeGuideJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.StorageObjectNotFoundException;
import com.commerceos.shared.storage.StoragePort.StorageUnavailableException;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Package-private catalog query orchestrator serving published-only public catalog listings,
 * product details, manual collections, pg_trgm autocomplete suggestions, and safe derivative bytes.
 */
@Service
class PublicCatalogService {

    private static final String SCOPE_PUBLIC_PRODUCTS = "PUBLIC_PRODUCTS";
    private static final String SCOPE_PUBLIC_COLLECTIONS = "PUBLIC_COLLECTIONS";
    private static final String SCOPE_PUBLIC_COLLECTION_PRODUCTS = "PUBLIC_COLLECTION_PRODUCTS";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_SUGGESTION_LIMIT = 8;
    private static final int MAX_SUGGESTION_LIMIT = 15;
    private static final Pattern SEARCH_TOKEN_PATTERN = Pattern.compile("[\\p{L}\\p{N}]+");

    private final ProductJdbcRepository productRepository;
    private final ProductVariantJdbcRepository variantRepository;
    private final SizeGuideJdbcRepository sizeGuideRepository;
    private final AttributeJdbcRepository attributeRepository;
    private final CategoryJdbcRepository categoryRepository;
    private final CollectionJdbcRepository collectionRepository;
    private final AddonJdbcRepository addonRepository;
    private final ProductSearchRepository searchRepository;
    private final CatalogCursorCodec cursorCodec;
    private final StoragePort storagePort;
    private final TenantTransactionExecutor tenantTxExecutor;

    PublicCatalogService(
            ProductJdbcRepository productRepository,
            ProductVariantJdbcRepository variantRepository,
            SizeGuideJdbcRepository sizeGuideRepository,
            AttributeJdbcRepository attributeRepository,
            CategoryJdbcRepository categoryRepository,
            CollectionJdbcRepository collectionRepository,
            AddonJdbcRepository addonRepository,
            ProductSearchRepository searchRepository,
            CatalogCursorCodec cursorCodec,
            StoragePort storagePort,
            TenantTransactionExecutor tenantTxExecutor) {
        this.productRepository = Objects.requireNonNull(productRepository, "productRepository must not be null");
        this.variantRepository = Objects.requireNonNull(variantRepository, "variantRepository must not be null");
        this.sizeGuideRepository = Objects.requireNonNull(sizeGuideRepository, "sizeGuideRepository must not be null");
        this.attributeRepository = Objects.requireNonNull(attributeRepository, "attributeRepository must not be null");
        this.categoryRepository = Objects.requireNonNull(categoryRepository, "categoryRepository must not be null");
        this.collectionRepository =
                Objects.requireNonNull(collectionRepository, "collectionRepository must not be null");
        this.addonRepository = Objects.requireNonNull(addonRepository, "addonRepository must not be null");
        this.searchRepository = Objects.requireNonNull(searchRepository, "searchRepository must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    PublicProductPage searchPublicProducts(UUID tenantId, PublicProductQuery request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        ValidatedPublicQuery validated = validatePublicQuery(request);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            ResolvedFilterInputs filters = resolveFilters(tenantId, validated);
            DecodedTypedCursor cursor = decodePublicProductCursor(
                    tenantId, request.cursor(), validated, filters.fingerprint(), validated.sort());
            if (validated.hasQueryTextWithoutTokens() || filters.shortCircuitEmpty()) {
                return new PublicProductPage(List.of(), null, false);
            }

            List<PublicProductCardRow> rows = searchRepository.searchPublicProducts(
                    tenantId,
                    new PublicProductSearchCriteria(
                            validated.tsQueryExpression(),
                            filters.visibleCategoryIds(),
                            filters.publishedCollectionId(),
                            filters.descriptiveFilters(),
                            filters.variantAxisFilters(),
                            validated.minPricePaise(),
                            validated.maxPricePaise(),
                            toRepoSort(validated.sort()),
                            cursor,
                            validated.limit() + 1));

            boolean hasMore = rows.size() > validated.limit();
            List<PublicProductCardRow> pageRows = hasMore ? rows.subList(0, validated.limit()) : rows;
            List<PublicProductCard> cards = enrichCardRows(tenantId, pageRows);
            String nextCursor = hasMore
                    ? encodePublicProductCursor(tenantId, filters.fingerprint(), validated.sort(), pageRows.getLast())
                    : null;
            return new PublicProductPage(cards, nextCursor, hasMore);
        });
    }

    Optional<PublicProductDetail> findPublicProductDetailBySlug(UUID tenantId, String rawSlug) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<FieldViolation> violations = new ArrayList<>();
        String slug = CatalogInputPolicy.normalizeSlug(rawSlug, "/slug", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid product slug.", violations);
        }

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<Product> maybeProduct = productRepository.findBySlug(tenantId, slug);
            if (maybeProduct.isEmpty() || maybeProduct.get().status() != ProductStatus.PUBLISHED) {
                return Optional.empty();
            }
            Product product = maybeProduct.get();

            List<ProductVariant> activeVariants = variantRepository.listByProductId(tenantId, product.id()).stream()
                    .filter(v ->
                            v.active() && v.pricePaise() >= 0L && Money.INR.equals(v.currency()) && v.weightG() > 0)
                    .toList();
            List<ProductImage> publishedImages =
                    searchRepository.findPublishedImagesByProductId(tenantId, product.id());
            if (activeVariants.isEmpty() || publishedImages.isEmpty()) {
                return Optional.empty();
            }

            long minPrice = activeVariants.stream()
                    .mapToLong(ProductVariant::pricePaise)
                    .min()
                    .orElse(0L);
            long maxPrice = activeVariants.stream()
                    .mapToLong(ProductVariant::pricePaise)
                    .max()
                    .orElse(0L);
            Long anchorCompareAt = activeVariants.stream()
                    .min(java.util.Comparator.comparingLong(ProductVariant::pricePaise)
                            .thenComparing(ProductVariant::id))
                    .map(ProductVariant::compareAtPaise)
                    .orElse(null);

            SizeGuide template = product.sizeGuideId() == null
                    ? null
                    : sizeGuideRepository
                            .findById(tenantId, product.sizeGuideId())
                            .orElse(null);
            ResolvedSizeGuideDto resolvedSizeGuide =
                    CatalogMapper.toResolvedDto(SizeGuideOverride.resolve(template, product.sizeGuideOverride()));

            Map<UUID, VisibleCategoryNode> visibleById = loadVisibleCategoriesMap(tenantId);
            List<PublicCategoryRef> categories =
                    categoryRepository.findProductCategories(tenantId, product.id()).stream()
                            .map(c -> visibleById.get(c.id()))
                            .filter(Objects::nonNull)
                            .map(PublicCatalogService::toCategoryRef)
                            .toList();
            List<PublicAttributeTag> attributes =
                    attributeRepository.findProductAttributes(tenantId, product.id()).stream()
                            .map(PublicCatalogService::toAttributeTag)
                            .toList();
            List<PublicProductAddon> addons = loadPublicProductAddons(tenantId, product.id());

            return Optional.of(new PublicProductDetail(
                    product.id(),
                    product.slug(),
                    product.title(),
                    product.description(),
                    product.countryOfOrigin(),
                    product.codAllowed(),
                    minPrice,
                    maxPrice,
                    anchorCompareAt,
                    Money.INR,
                    resolvedSizeGuide,
                    activeVariants.stream()
                            .map(PublicCatalogService::toVariantDetail)
                            .toList(),
                    publishedImages.stream()
                            .map(PublicCatalogService::toMediaSummary)
                            .toList(),
                    categories,
                    attributes,
                    addons,
                    product.publishedAt()));
        });
    }

    PublicCollectionPage listPublicCollections(UUID tenantId, String cursor, Integer limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int pageSize = normalizeLimit(limit, DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE);
        DecodedTypedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeTypedAndVerify(
                        cursor, tenantId, SCOPE_PUBLIC_COLLECTIONS, "collections", "PUBLISHED_DESC");

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            java.time.Instant cursorPub = decoded == null
                    ? null
                    : java.time.Instant.ofEpochSecond(decoded.primaryKey(), decoded.secondaryKey());
            List<CatalogCollection> rows = collectionRepository.listPublishedKeyset(
                    tenantId, cursorPub, decoded == null ? null : decoded.id(), pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<CatalogCollection> pageItems = hasMore ? rows.subList(0, pageSize) : rows;
            String nextCursor = hasMore
                    ? cursorCodec.encodeTyped(
                            tenantId,
                            SCOPE_PUBLIC_COLLECTIONS,
                            "collections",
                            "PUBLISHED_DESC",
                            pageItems.getLast().publishedAt().getEpochSecond(),
                            pageItems.getLast().publishedAt().getNano(),
                            pageItems.getLast().id())
                    : null;
            return new PublicCollectionPage(
                    pageItems.stream()
                            .map(PublicCatalogService::toCollectionSummary)
                            .toList(),
                    nextCursor,
                    hasMore);
        });
    }

    Optional<PublicCollectionDetail> findPublicCollectionBySlug(
            UUID tenantId, String rawSlug, String cursor, Integer limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<FieldViolation> violations = new ArrayList<>();
        String slug = CategoryInputPolicy.normalizeCollectionSlug(rawSlug, "/slug", violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid collection slug.", violations);
        }
        int pageSize = normalizeLimit(limit, DEFAULT_PAGE_SIZE, MAX_PAGE_SIZE);
        String fingerprint = "collection=" + slug;
        DecodedTypedCursor decoded = cursor == null || cursor.isBlank()
                ? null
                : cursorCodec.decodeTypedAndVerify(
                        cursor, tenantId, SCOPE_PUBLIC_COLLECTION_PRODUCTS, fingerprint, "POSITION_ASC");

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<CatalogCollection> maybe = collectionRepository.findPublishedBySlug(tenantId, slug);
            if (maybe.isEmpty()) {
                return Optional.empty();
            }
            CatalogCollection collection = maybe.get();
            List<CollectionCardRow> rows = searchRepository.listPublishedCollectionProducts(
                    tenantId,
                    collection.id(),
                    decoded == null ? null : (int) decoded.primaryKey(),
                    decoded == null ? null : decoded.id(),
                    pageSize + 1);
            boolean hasMore = rows.size() > pageSize;
            List<CollectionCardRow> pageRows = hasMore ? rows.subList(0, pageSize) : rows;
            List<PublicProductCard> cards = enrichCardRows(
                    tenantId, pageRows.stream().map(CollectionCardRow::card).toList());
            String nextCursor = hasMore
                    ? cursorCodec.encodeTyped(
                            tenantId,
                            SCOPE_PUBLIC_COLLECTION_PRODUCTS,
                            fingerprint,
                            "POSITION_ASC",
                            pageRows.getLast().position(),
                            0L,
                            pageRows.getLast().collectionProductId())
                    : null;
            return Optional.of(new PublicCollectionDetail(
                    collection.id(),
                    collection.slug(),
                    collection.title(),
                    collection.description(),
                    collection.revision(),
                    collection.publishedAt(),
                    cards,
                    nextCursor,
                    hasMore));
        });
    }

    List<PublicSearchSuggestion> suggestPublicProducts(UUID tenantId, String rawQuery, Integer limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int cappedLimit = normalizeLimit(limit, DEFAULT_SUGGESTION_LIMIT, MAX_SUGGESTION_LIMIT);
        List<FieldViolation> violations = new ArrayList<>();
        String normalized = CatalogInputPolicy.normalizeSingleLineText(
                rawQuery, "/q", "Search query", CategoryInputPolicy.MAX_SUGGESTION_QUERY_LENGTH, true, violations);
        if (normalized != null && normalized.length() < CategoryInputPolicy.MIN_SUGGESTION_QUERY_LENGTH) {
            violations.add(new FieldViolation(
                    "/q",
                    "Search suggestion query must be at least "
                            + CategoryInputPolicy.MIN_SUGGESTION_QUERY_LENGTH
                            + " characters.",
                    "MIN_LENGTH"));
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid search suggestion query.", violations);
        }

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<PublicSuggestionRow> rows =
                    searchRepository.suggestPublishedProducts(tenantId, normalized, cappedLimit);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<UUID> productIds =
                    rows.stream().map(PublicSuggestionRow::productId).toList();
            Map<UUID, ProductImage> primaryImages =
                    searchRepository.findPrimaryPublishedImages(tenantId, productIds).stream()
                            .collect(Collectors.toMap(ProductImage::productId, img -> img, (a, b) -> a));
            return rows.stream()
                    .map(row -> new PublicSearchSuggestion(
                            row.productId(),
                            row.slug(),
                            row.title(),
                            row.matchedSku(),
                            row.suggestionType(),
                            row.minPricePaise(),
                            row.currency(),
                            toMediaSummary(primaryImages.get(row.productId()))))
                    .toList();
        });
    }

    List<PublicCategoryRef> listVisibleCategories(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> categoryRepository.findPublicVisibleCategories(tenantId).stream()
                        .map(PublicCatalogService::toCategoryRef)
                        .toList());
    }

    List<PublicFilterableAttribute> listFilterableAttributes(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<AttributeDefinition> defs = attributeRepository.findFilterableAttributesWithValues(tenantId);
            if (defs.isEmpty()) {
                return List.of();
            }
            List<UUID> attrIds = defs.stream().map(AttributeDefinition::id).toList();
            Map<UUID, List<AttributeValue>> valuesByAttr = new LinkedHashMap<>();
            for (AttributeValue val : attributeRepository.findValuesByAttributeIds(tenantId, attrIds)) {
                valuesByAttr
                        .computeIfAbsent(val.attributeId(), k -> new ArrayList<>())
                        .add(val);
            }
            return defs.stream()
                    .map(def -> new PublicFilterableAttribute(
                            def.code(),
                            def.label(),
                            def.type().name(),
                            def.variantAxis(),
                            valuesByAttr.getOrDefault(def.id(), List.of()).stream()
                                    .map(v -> new PublicFilterableValue(v.code(), v.label(), v.sortOrder()))
                                    .toList()))
                    .toList();
        });
    }

    Optional<PublicMediaBinary> fetchPublicMediaBinary(UUID tenantId, UUID mediaId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(mediaId, "mediaId must not be null");
        Optional<PublicMediaRef> ref = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> searchRepository.findPublicMediaDerivative(tenantId, mediaId));
        if (ref.isEmpty()) {
            return Optional.empty();
        }
        PublicMediaRef media = ref.get();
        try {
            byte[] bytes = storagePort.readBoundedBytes(
                    new StoredObjectRef(StorageBucketPurpose.MEDIA, media.objectKey()),
                    MediaInputPolicy.MAX_UPLOAD_BYTES);
            return Optional.of(new PublicMediaBinary(media.id(), media.contentType(), bytes));
        } catch (StorageObjectNotFoundException ex) {
            return Optional.empty();
        } catch (StorageUnavailableException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.MEDIA_STORAGE_UNAVAILABLE, "Media storage is temporarily unavailable.");
        }
    }

    private List<PublicProductCard> enrichCardRows(UUID tenantId, List<PublicProductCardRow> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<UUID> productIds = rows.stream().map(PublicProductCardRow::id).toList();
        Map<UUID, ProductImage> primaryImages =
                searchRepository.findPrimaryPublishedImages(tenantId, productIds).stream()
                        .collect(Collectors.toMap(ProductImage::productId, img -> img, (a, b) -> a));
        Map<UUID, VisibleCategoryNode> visibleCategories = loadVisibleCategoriesMap(tenantId);
        Map<UUID, List<Category>> productCats =
                categoryRepository.findProductCategoriesByProductIds(tenantId, productIds);
        Map<UUID, List<ProductAttributeAssignment>> productAttrs =
                attributeRepository.findProductAttributesByProductIds(tenantId, productIds);

        return rows.stream()
                .map(row -> {
                    List<PublicCategoryRef> catRefs = productCats.getOrDefault(row.id(), List.of()).stream()
                            .map(c -> visibleCategories.get(c.id()))
                            .filter(Objects::nonNull)
                            .map(PublicCatalogService::toCategoryRef)
                            .toList();
                    List<PublicAttributeTag> attrTags = productAttrs.getOrDefault(row.id(), List.of()).stream()
                            .map(PublicCatalogService::toAttributeTag)
                            .toList();
                    return new PublicProductCard(
                            row.id(),
                            row.slug(),
                            row.title(),
                            row.description(),
                            row.codAllowed(),
                            row.minPricePaise(),
                            row.maxPricePaise(),
                            row.compareAtPaise(),
                            row.currency(),
                            toMediaSummary(primaryImages.get(row.id())),
                            catRefs,
                            attrTags,
                            row.publishedAt());
                })
                .toList();
    }

    private ValidatedPublicQuery validatePublicQuery(PublicProductQuery req) {
        List<FieldViolation> violations = new ArrayList<>();
        if ((req.availability() != null && !req.availability().isBlank()) || req.inStock() != null) {
            violations.add(new FieldViolation(
                    "/availability",
                    "Inventory availability filtering requires Phase 4 inventory tracking and is not supported yet.",
                    "UNSUPPORTED_FILTER"));
        }

        String normalizedQuery = CatalogInputPolicy.normalizeSingleLineText(
                req.query(), "/q", "Search query", CategoryInputPolicy.MAX_SEARCH_QUERY_LENGTH, false, violations);
        String tsQueryExpression = null;
        boolean hasQueryTextWithoutTokens = false;
        if (normalizedQuery != null) {
            List<String> tokens = extractSearchTokens(normalizedQuery);
            if (tokens.isEmpty()) {
                hasQueryTextWithoutTokens = true;
            } else {
                tsQueryExpression = tokens.stream().map(t -> t + ":*").collect(Collectors.joining(" & "));
            }
        }

        String categorySlug = null;
        if (req.categorySlug() != null && !req.categorySlug().isBlank()) {
            categorySlug = CategoryInputPolicy.normalizeCategorySlug(req.categorySlug(), "/category", violations);
        }
        String collectionSlug = null;
        if (req.collectionSlug() != null && !req.collectionSlug().isBlank()) {
            collectionSlug =
                    CategoryInputPolicy.normalizeCollectionSlug(req.collectionSlug(), "/collection", violations);
        }

        Map<String, Set<String>> parsedAttrs = parseAttributeFilterStrings(req.attributeFilters(), violations);

        validatePriceBounds(req.minPricePaise(), req.maxPricePaise(), violations);
        int limit = validateLimitOrAddViolation(req.limit(), violations);
        CatalogSortMode sort = resolveSortMode(req.sort(), normalizedQuery != null, violations);

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid catalog search parameters.", violations);
        }
        return new ValidatedPublicQuery(
                normalizedQuery,
                tsQueryExpression,
                hasQueryTextWithoutTokens,
                categorySlug,
                collectionSlug,
                parsedAttrs,
                req.minPricePaise(),
                req.maxPricePaise(),
                sort,
                limit);
    }

    private void resolveSingleAttributeFilter(
            UUID tenantId,
            String attrCode,
            Set<String> rawValues,
            List<AttributeFilterClause> descriptive,
            List<AttributeFilterClause> variantAxes,
            List<FieldViolation> filterViolations,
            StringBuilder attrFingerprint) {
        Optional<AttributeDefinition> maybeDef = attributeRepository.findAttributeByCode(tenantId, attrCode);
        if (maybeDef.isEmpty() || !maybeDef.get().filterable()) {
            filterViolations.add(new FieldViolation(
                    "/attr",
                    "Attribute '" + attrCode + "' is unknown or not enabled for public filtering.",
                    "UNSUPPORTED_FILTER_ATTRIBUTE"));
            return;
        }
        AttributeDefinition def = maybeDef.get();
        Map<String, UUID> valueIdsByCode = attributeRepository.findValuesByAttributeId(tenantId, def.id()).stream()
                .collect(Collectors.toMap(AttributeValue::code, AttributeValue::id));
        List<UUID> selectedValueIds = new ArrayList<>();
        List<String> sortedValCodes = rawValues.stream().sorted().toList();
        for (String valCode : sortedValCodes) {
            UUID valId = valueIdsByCode.get(valCode);
            if (valId == null) {
                filterViolations.add(new FieldViolation(
                        "/attr",
                        "Unknown filter value '" + valCode + "' for attribute '" + attrCode + "'.",
                        "INVALID_FILTER_VALUE"));
            } else {
                selectedValueIds.add(valId);
            }
        }
        if (!selectedValueIds.isEmpty()) {
            AttributeFilterClause clause = new AttributeFilterClause(def.id(), selectedValueIds);
            if (def.variantAxis()) {
                variantAxes.add(clause);
            } else {
                descriptive.add(clause);
            }
            attrFingerprint.append(attrCode).append("=").append(sortedValCodes).append(";");
        }
    }

    private ResolvedFilterInputs resolveFilters(UUID tenantId, ValidatedPublicQuery validated) {
        List<UUID> visibleCatIds = null;
        boolean shortCircuit = false;
        if (validated.categorySlug() != null) {
            visibleCatIds = categoryRepository.findVisibleSubtreeCategoryIdsBySlug(tenantId, validated.categorySlug());
            if (visibleCatIds.isEmpty()) {
                shortCircuit = true;
            }
        }

        UUID publishedCollectionId = null;
        if (validated.collectionSlug() != null) {
            Optional<CatalogCollection> col =
                    collectionRepository.findPublishedBySlug(tenantId, validated.collectionSlug());
            if (col.isEmpty()) {
                shortCircuit = true;
            } else {
                publishedCollectionId = col.get().id();
            }
        }

        List<AttributeFilterClause> descriptive = new ArrayList<>();
        List<AttributeFilterClause> variantAxes = new ArrayList<>();
        List<FieldViolation> filterViolations = new ArrayList<>();
        StringBuilder attrFingerprint = new StringBuilder();

        for (Map.Entry<String, Set<String>> entry : validated.attributeFilters().entrySet()) {
            resolveSingleAttributeFilter(
                    tenantId,
                    entry.getKey(),
                    entry.getValue(),
                    descriptive,
                    variantAxes,
                    filterViolations,
                    attrFingerprint);
        }
        if (!filterViolations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid attribute filter parameters.", filterViolations);
        }

        String fingerprint = "q=" + validated.normalizedQuery()
                + ";cat=" + validated.categorySlug()
                + ";col=" + validated.collectionSlug()
                + ";attrs=" + attrFingerprint
                + ";min=" + validated.minPricePaise()
                + ";max=" + validated.maxPricePaise()
                + ";sort=" + validated.sort();

        return new ResolvedFilterInputs(
                visibleCatIds,
                publishedCollectionId,
                List.copyOf(descriptive),
                List.copyOf(variantAxes),
                shortCircuit,
                fingerprint);
    }

    private DecodedTypedCursor decodePublicProductCursor(
            UUID tenantId, String rawCursor, ValidatedPublicQuery q, String fingerprint, CatalogSortMode sort) {
        if (rawCursor == null || rawCursor.isBlank()) {
            return null;
        }
        return cursorCodec.decodeTypedAndVerify(rawCursor, tenantId, SCOPE_PUBLIC_PRODUCTS, fingerprint, sort.name());
    }

    private String encodePublicProductCursor(
            UUID tenantId, String fingerprint, CatalogSortMode sort, PublicProductCardRow last) {
        return switch (sort) {
            case NEWEST ->
                cursorCodec.encodeTyped(
                        tenantId,
                        SCOPE_PUBLIC_PRODUCTS,
                        fingerprint,
                        sort.name(),
                        last.publishedAt().getEpochSecond(),
                        last.publishedAt().getNano(),
                        last.id());
            case PRICE_ASC, PRICE_DESC ->
                cursorCodec.encodeTyped(
                        tenantId, SCOPE_PUBLIC_PRODUCTS, fingerprint, sort.name(), last.minPricePaise(), 0L, last.id());
            case RELEVANCE ->
                cursorCodec.encodeTyped(
                        tenantId,
                        SCOPE_PUBLIC_PRODUCTS,
                        fingerprint,
                        sort.name(),
                        last.scaledRank(),
                        last.publishedAt().getEpochSecond(),
                        last.id());
        };
    }

    private Map<UUID, VisibleCategoryNode> loadVisibleCategoriesMap(UUID tenantId) {
        return categoryRepository.findPublicVisibleCategories(tenantId).stream()
                .collect(Collectors.toMap(VisibleCategoryNode::id, node -> node));
    }

    private static List<String> extractSearchTokens(String normalizedQuery) {
        Matcher matcher = SEARCH_TOKEN_PATTERN.matcher(normalizedQuery.toLowerCase(Locale.ROOT));
        List<String> tokens = new ArrayList<>();
        while (matcher.find() && tokens.size() < CategoryInputPolicy.MAX_SEARCH_TOKENS) {
            tokens.add(matcher.group());
        }
        return tokens;
    }

    private static int parseSingleAttributeFilter(
            String raw, String ptr, Map<String, Set<String>> grouped, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(ptr, "Attribute filter parameter must not be blank.", "INVALID_FILTER"));
            return 0;
        }
        int colonIdx = raw.indexOf(':');
        if (colonIdx <= 0 || colonIdx == raw.length() - 1) {
            violations.add(
                    new FieldViolation(ptr, "Attribute filter must follow 'code:val1,val2' format.", "INVALID_FILTER"));
            return 0;
        }
        String attrCode = VariantInputPolicy.normalizeAttributeOrValueCode(
                raw.substring(0, colonIdx), ptr, "Filter attribute", violations);
        String[] valTokens = raw.substring(colonIdx + 1).split(",", -1);
        Set<String> targetSet =
                grouped.computeIfAbsent(attrCode == null ? "invalid" : attrCode, k -> new LinkedHashSet<>());
        int added = 0;
        for (String valToken : valTokens) {
            String valCode =
                    VariantInputPolicy.normalizeAttributeOrValueCode(valToken, ptr, "Filter value", violations);
            if (valCode != null && targetSet.add(valCode)) {
                added++;
            }
        }
        return added;
    }

    private static Map<String, Set<String>> parseAttributeFilterStrings(
            List<String> rawFilters, List<FieldViolation> violations) {
        if (rawFilters == null || rawFilters.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> grouped = new TreeMap<>();
        int totalValues = 0;
        for (int i = 0; i < rawFilters.size(); i++) {
            totalValues += parseSingleAttributeFilter(rawFilters.get(i), "/attr/" + i, grouped, violations);
        }
        if (grouped.size() > CategoryInputPolicy.MAX_FILTER_ATTRIBUTES) {
            violations.add(new FieldViolation(
                    "/attr",
                    "At most " + CategoryInputPolicy.MAX_FILTER_ATTRIBUTES + " attribute filters may be combined.",
                    "MAX_FILTER_ATTRIBUTES"));
        }
        if (totalValues > CategoryInputPolicy.MAX_TOTAL_FILTER_VALUES) {
            violations.add(new FieldViolation(
                    "/attr",
                    "At most " + CategoryInputPolicy.MAX_TOTAL_FILTER_VALUES + " filter values may be combined.",
                    "MAX_FILTER_VALUES"));
        }
        return grouped;
    }

    private static void validatePriceBounds(Long minPrice, Long maxPrice, List<FieldViolation> violations) {
        if (minPrice != null && (minPrice < 0L || minPrice > VariantInputPolicy.MAX_SAFE_JS_PAISE)) {
            violations.add(new FieldViolation(
                    "/minPricePaise",
                    "Minimum price must be between 0 and " + VariantInputPolicy.MAX_SAFE_JS_PAISE + ".",
                    "OUT_OF_RANGE"));
        }
        if (maxPrice != null && (maxPrice < 0L || maxPrice > VariantInputPolicy.MAX_SAFE_JS_PAISE)) {
            violations.add(new FieldViolation(
                    "/maxPricePaise",
                    "Maximum price must be between 0 and " + VariantInputPolicy.MAX_SAFE_JS_PAISE + ".",
                    "OUT_OF_RANGE"));
        }
        if (minPrice != null && maxPrice != null && minPrice > maxPrice) {
            violations.add(new FieldViolation(
                    "/minPricePaise", "Minimum price cannot exceed maximum price.", "INVALID_PRICE_RANGE"));
        }
    }

    private static int validateLimitOrAddViolation(Integer rawLimit, List<FieldViolation> violations) {
        if (rawLimit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (rawLimit < 1 || rawLimit > MAX_PAGE_SIZE) {
            violations.add(
                    new FieldViolation("/limit", "Limit must be between 1 and " + MAX_PAGE_SIZE + ".", "OUT_OF_RANGE"));
            return DEFAULT_PAGE_SIZE;
        }
        return rawLimit;
    }

    private static CatalogSortMode resolveSortMode(
            CatalogSortMode requested, boolean hasQuery, List<FieldViolation> violations) {
        CatalogSortMode effective =
                requested != null ? requested : (hasQuery ? CatalogSortMode.RELEVANCE : CatalogSortMode.NEWEST);
        if (effective == CatalogSortMode.RELEVANCE && !hasQuery) {
            violations.add(new FieldViolation(
                    "/sort", "RELEVANCE sort requires a non-empty search query parameter 'q'.", "SORT_REQUIRES_QUERY"));
        }
        return effective;
    }

    private static PublicSortMode toRepoSort(CatalogSortMode mode) {
        return switch (mode) {
            case NEWEST -> PublicSortMode.NEWEST;
            case RELEVANCE -> PublicSortMode.RELEVANCE;
            case PRICE_ASC -> PublicSortMode.PRICE_ASC;
            case PRICE_DESC -> PublicSortMode.PRICE_DESC;
        };
    }

    private static PublicMediaSummary toMediaSummary(ProductImage img) {
        if (img == null) {
            return null;
        }
        return new PublicMediaSummary(
                img.id(),
                img.variantId(),
                "/api/v1/storefront/media/" + img.id(),
                img.altText(),
                img.verifiedContentType(),
                img.derivativeWidth(),
                img.derivativeHeight(),
                img.sortOrder());
    }

    private static PublicVariantDetail toVariantDetail(ProductVariant v) {
        PackageDimensions dims = v.dimensions();
        PackageDimensionsDto dimsDto =
                dims == null ? null : new PackageDimensionsDto(dims.unit(), dims.length(), dims.width(), dims.height());
        List<VariantOptionResponse> opts = v.selectedOptions().stream()
                .map(o -> new VariantOptionResponse(
                        o.attributeId(),
                        o.attributeCode(),
                        o.attributeLabel(),
                        o.attributeValueId(),
                        o.valueCode(),
                        o.valueLabel()))
                .toList();
        return new PublicVariantDetail(
                v.id(),
                v.sku(),
                v.optionSignature(),
                v.pricePaise(),
                v.compareAtPaise(),
                v.currency(),
                v.weightG(),
                dimsDto,
                opts);
    }

    private List<PublicProductAddon> loadPublicProductAddons(UUID tenantId, UUID productId) {
        return addonRepository.findBoundAddonsWithDetails(tenantId, productId).stream()
                .filter(detail -> detail.definition().active() && CatalogAddonMapper.isComponentAvailable(detail))
                .map(PublicCatalogService::toPublicProductAddon)
                .toList();
    }

    private static PublicProductAddon toPublicProductAddon(BoundAddonDetail detail) {
        AddonDefinition def = detail.definition();
        ProductAddonConstraints c = detail.binding().constraints();
        PublicAddonConstraints publicConstraints = switch (def.type()) {
            case TEXT -> {
                TextAddonSchema effective =
                        AddonInputPolicy.resolveEffectiveTextSchema((TextAddonSchema) def.validationSchema(), c);
                yield new PublicAddonConstraints(
                        c.required(),
                        effective.minGraphemes(),
                        effective.maxGraphemes(),
                        effective.characterClass(),
                        effective.uppercaseFold(),
                        null,
                        null);
            }
            case NUMBER -> {
                NumberAddonSchema effective =
                        AddonInputPolicy.resolveEffectiveNumberSchema((NumberAddonSchema) def.validationSchema(), c);
                yield new PublicAddonConstraints(
                        c.required(), null, null, null, false, effective.minDigits(), effective.maxDigits());
            }
            case OPTION_COMPONENT -> new PublicAddonConstraints(c.required(), null, null, null, false, null, null);
        };
        UUID componentVariantId = def.type() == AddonType.OPTION_COMPONENT ? def.componentVariantId() : null;
        return new PublicProductAddon(
                def.id(),
                def.code(),
                def.type(),
                def.label(),
                def.pricePaise(),
                def.currency(),
                publicConstraints,
                componentVariantId,
                CatalogAddonMapper.resolveEffectiveComponentSku(componentVariantId, detail));
    }

    private static PublicCategoryRef toCategoryRef(VisibleCategoryNode node) {
        return new PublicCategoryRef(
                node.id(), node.parentId(), node.slug(), node.title(), node.sortOrder(), node.depth());
    }

    private static PublicAttributeTag toAttributeTag(ProductAttributeAssignment a) {
        return new PublicAttributeTag(a.attributeCode(), a.attributeLabel(), a.valueCode(), a.valueLabel());
    }

    private static PublicCollectionSummary toCollectionSummary(CatalogCollection c) {
        return new PublicCollectionSummary(c.id(), c.slug(), c.title(), c.description(), c.revision(), c.publishedAt());
    }

    private static int normalizeLimit(Integer limit, int defaultVal, int maxVal) {
        if (limit == null) {
            return defaultVal;
        }
        if (limit < 1 || limit > maxVal) {
            throw CommerceOsException.validationFailed(
                    "Page size limit is out of bounds.",
                    List.of(new FieldViolation(
                            "/limit", "Limit must be between 1 and " + maxVal + ".", "OUT_OF_RANGE")));
        }
        return limit;
    }

    private record ValidatedPublicQuery(
            String normalizedQuery,
            String tsQueryExpression,
            boolean hasQueryTextWithoutTokens,
            String categorySlug,
            String collectionSlug,
            Map<String, Set<String>> attributeFilters,
            Long minPricePaise,
            Long maxPricePaise,
            CatalogSortMode sort,
            int limit) {}

    private record ResolvedFilterInputs(
            List<UUID> visibleCategoryIds,
            UUID publishedCollectionId,
            List<AttributeFilterClause> descriptiveFilters,
            List<AttributeFilterClause> variantAxisFilters,
            boolean shortCircuitEmpty,
            String fingerprint) {}
}
