package com.commerceos.storefront.api.web;

import com.commerceos.catalog.application.PublicCatalogModels.CatalogSortMode;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicCollectionPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicMediaBinary;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductDetail;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductPage;
import com.commerceos.catalog.application.PublicCatalogModels.PublicProductQuery;
import com.commerceos.catalog.application.PublicCatalogModels.PublicSearchSuggestion;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigurationPreviewRequest;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontConfigurationPreviewResponse;
import com.commerceos.storefront.application.StorefrontDtos.StorefrontPageResponse;
import com.commerceos.storefront.application.StorefrontReadService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Anonymous, tenant-isolated public storefront read endpoints.
 */
@RestController
@RequestMapping("/api/v1/storefront")
@Tag(name = "Public Storefront", description = "Tenant-scoped anonymous storefront catalog, theme, and search APIs")
public class StorefrontController {

    private final StorefrontReadService readService;

    public StorefrontController(StorefrontReadService readService) {
        this.readService = Objects.requireNonNull(readService, "readService must not be null");
    }

    @GetMapping("/config")
    @Operation(summary = "Get active published storefront theme, merchant public profile, categories, and filters")
    public StorefrontConfigResponse getConfig() {
        return readService.getConfig();
    }

    @GetMapping("/pages/{slug}")
    @Operation(summary = "Get published storefront page and validated section blocks")
    public StorefrontPageResponse getPage(@PathVariable String slug) {
        return readService.getPage(slug);
    }

    @GetMapping("/products")
    @Operation(summary = "Search and filter published storefront products with tenant-bound keyset pagination")
    public PublicProductPage searchProducts(
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "category", required = false) String category,
            @RequestParam(name = "collection", required = false) String collection,
            @RequestParam(name = "attr", required = false) List<String> attr,
            @RequestParam(name = "minPrice", required = false) Long minPrice,
            @RequestParam(name = "maxPrice", required = false) Long maxPrice,
            @RequestParam(name = "sort", required = false) String sort,
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "availability", required = false) String availability,
            @RequestParam(name = "inStock", required = false) Boolean inStock) {
        CatalogSortMode sortMode = parseSortMode(sort);
        return readService.searchProducts(new PublicProductQuery(
                q, category, collection, attr, minPrice, maxPrice, sortMode, cursor, limit, availability, inStock));
    }

    @GetMapping("/products/{slug}")
    @Operation(summary = "Get published product detail, active variants, size guide, and sanitized media")
    public PublicProductDetail getProduct(@PathVariable String slug) {
        return readService.getProductBySlug(slug);
    }

    @PostMapping("/products/{slug}/configuration/preview")
    @Operation(summary = "Validate product customization selections and calculate unit/line totals without mutations")
    public ResponseEntity<StorefrontConfigurationPreviewResponse> previewProductConfiguration(
            @PathVariable String slug,
            @Valid @RequestBody StorefrontConfigurationPreviewRequest request,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(readService.previewProductConfiguration(slug, request, httpRequest));
    }

    @GetMapping("/collections")
    @Operation(summary = "List published collections with keyset pagination")
    public PublicCollectionPage listCollections(
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return readService.listCollections(cursor, limit);
    }

    @GetMapping("/collections/{slug}")
    @Operation(summary = "Get published collection detail and ordered published products")
    public PublicCollectionDetail getCollection(
            @PathVariable String slug,
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return readService.getCollectionBySlug(slug, cursor, limit);
    }

    @GetMapping("/search/suggestions")
    @Operation(summary = "Rate-limited trigram and prefix autocomplete suggestions for published products")
    public List<PublicSearchSuggestion> suggestProducts(
            @RequestParam(name = "q") String q,
            @RequestParam(name = "limit", required = false) Integer limit,
            HttpServletRequest request) {
        return readService.suggestProducts(q, limit, request);
    }

    @GetMapping("/media/{mediaId}")
    @Operation(summary = "Stream sanitized published product media derivative bytes safely")
    public ResponseEntity<byte[]> getMedia(@PathVariable UUID mediaId) {
        PublicMediaBinary binary = readService.getMediaBinary(mediaId);
        MediaType mediaType = MediaType.parseMediaType(binary.contentType());
        return ResponseEntity.ok()
                .contentType(mediaType)
                .contentLength(binary.bytes().length)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'")
                .body(binary.bytes());
    }

    private static CatalogSortMode parseSortMode(String sort) {
        if (sort == null || sort.isBlank()) {
            return null;
        }
        try {
            return CatalogSortMode.valueOf(sort.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Unsupported sort parameter: " + sort);
        }
    }
}
