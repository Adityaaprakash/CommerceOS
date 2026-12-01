package com.commerceos.catalog.domain;

import com.commerceos.catalog.domain.ProductPublicationReadiness.ReadinessEvidence;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Centralized product publication and published-state invariant validator enforcing BR-CAT-01
 * across both explicit {@code publish} transitions and updates to already-published products.
 */
public final class ProductPublicationValidator {

    private ProductPublicationValidator() {}

    public static void validateForPublish(
            Product product,
            TenantStatus tenantStatus,
            GstRegistrationType gstRegistrationType,
            SizeGuide referencedTemplate,
            ReadinessEvidence readiness) {
        Objects.requireNonNull(product, "product must not be null");
        Objects.requireNonNull(tenantStatus, "tenantStatus must not be null");
        Objects.requireNonNull(readiness, "readiness must not be null");

        if (tenantStatus != TenantStatus.ACTIVE) {
            throw CommerceOsException.forbidden("Products can only be published when the tenant workspace is ACTIVE.");
        }

        List<FieldViolation> violations = new ArrayList<>();
        validateMetadataForPublishedState(product, gstRegistrationType, referencedTemplate, true, violations);
        validateReadiness(readiness, violations);

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Product does not satisfy publication requirements.", violations);
        }
    }

    public static void validatePublishedUpdate(
            Product candidate,
            GstRegistrationType gstRegistrationType,
            SizeGuide referencedTemplate,
            boolean sizeGuideSelectionChanged,
            ReadinessEvidence readiness) {
        Objects.requireNonNull(candidate, "candidate must not be null");
        Objects.requireNonNull(readiness, "readiness must not be null");

        List<FieldViolation> violations = new ArrayList<>();
        validateMetadataForPublishedState(
                candidate, gstRegistrationType, referencedTemplate, sizeGuideSelectionChanged, violations);
        validateReadiness(readiness, violations);

        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Updated product would violate publication requirements.", violations);
        }
    }

    private static void validateMetadataForPublishedState(
            Product product,
            GstRegistrationType gstRegistrationType,
            SizeGuide referencedTemplate,
            boolean requireActiveSizeGuideIfSelected,
            List<FieldViolation> violations) {
        CatalogInputPolicy.normalizeSingleLineText(
                product.title(), "/title", "Title", CatalogInputPolicy.MAX_TITLE_LENGTH, true, violations);
        CatalogInputPolicy.normalizeSlug(product.slug(), "/slug", violations);

        if (product.taxClass() == null) {
            violations.add(new FieldViolation("/taxClass", "Tax class is required before publishing.", "REQUIRED"));
        }
        if (product.countryOfOrigin() == null) {
            violations.add(new FieldViolation(
                    "/countryOfOrigin", "Country of origin is required before publishing.", "REQUIRED"));
        } else {
            CatalogInputPolicy.normalizeCountryOfOrigin(product.countryOfOrigin(), "/countryOfOrigin", violations);
        }

        validateTaxHsnPolicy(product.hsnCode(), gstRegistrationType, violations);
        validateSizeGuideSelection(product, referencedTemplate, requireActiveSizeGuideIfSelected, violations);
    }

    private static void validateTaxHsnPolicy(
            String hsnCode, GstRegistrationType gstRegistrationType, List<FieldViolation> violations) {
        if (gstRegistrationType == null) {
            violations.add(new FieldViolation(
                    "/hsnCode", "Tenant GST registration policy could not be verified.", "TAX_POLICY_UNAVAILABLE"));
            return;
        }
        if (gstRegistrationType == GstRegistrationType.REGULAR && (hsnCode == null || hsnCode.isBlank())) {
            violations.add(new FieldViolation(
                    "/hsnCode", "HSN code is required for REGULAR GST registered merchants.", "HSN_REQUIRED"));
            return;
        }
        if (hsnCode != null) {
            CatalogInputPolicy.normalizeHsnCode(hsnCode, "/hsnCode", violations);
        }
    }

    private static void validateSizeGuideSelection(
            Product product,
            SizeGuide referencedTemplate,
            boolean requireActiveIfSelected,
            List<FieldViolation> violations) {
        if (product.sizeGuideId() != null) {
            if (referencedTemplate == null) {
                violations.add(new FieldViolation(
                        "/sizeGuideId",
                        "Referenced size guide was not found in this workspace.",
                        "SIZE_GUIDE_NOT_FOUND"));
            } else if (requireActiveIfSelected && !referencedTemplate.active()) {
                violations.add(new FieldViolation(
                        "/sizeGuideId", "Referenced size guide template is inactive.", "SIZE_GUIDE_INACTIVE"));
            }
        }
        if (product.sizeGuideOverride() != null) {
            SizeGuideOverride.normalizeAndValidate(
                    product.sizeGuideOverride(), product.sizeGuideId() != null, "/sizeGuideOverride", violations);
        }
    }

    private static void validateReadiness(ReadinessEvidence readiness, List<FieldViolation> violations) {
        if (!readiness.hasActiveVariant()) {
            violations.add(new FieldViolation(
                    "/variants",
                    "At least one active SKU variant is required before publishing (Phase 3B dependency).",
                    "ACTIVE_VARIANT_REQUIRED"));
        } else {
            if (!readiness.allActiveVariantsHaveValidNonnegativePrice()) {
                violations.add(new FieldViolation(
                        "/variants",
                        "All active SKU variants must have a valid nonnegative price.",
                        "VALID_VARIANT_PRICE_REQUIRED"));
            }
            if (!readiness.allActiveVariantsHavePositiveWeight()) {
                violations.add(new FieldViolation(
                        "/variants",
                        "All active SKU variants must have a positive weight in grams.",
                        "POSITIVE_VARIANT_WEIGHT_REQUIRED"));
            }
        }
        if (!readiness.hasApprovedSafeImageWithAltText()) {
            violations.add(new FieldViolation(
                    "/images",
                    "At least one approved safe product image with descriptive alt text is required before publishing (Phase 3B dependency).",
                    "APPROVED_IMAGE_ALT_TEXT_REQUIRED"));
        }
    }
}
