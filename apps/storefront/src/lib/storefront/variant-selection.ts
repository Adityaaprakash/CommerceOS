import type {
  ProductDetailModel,
  ProductGalleryImageModel,
  ProductVariantAxisModel,
  ProductVariantModel,
  ProductVariantPriceModel,
} from "./product-detail-types";
import type { ProductPriceSummaryModel } from "./content-types";

export type VariantSelectionStatus =
  | "AVAILABLE_VARIANT"
  | "UNAVAILABLE_VARIANT"
  | "INCOMPLETE_SELECTION"
  | "INVALID_COMBINATION"
  | "UNAVAILABLE_PRODUCT";

export interface VariantAxisOptionState {
  readonly attributeId: string;
  readonly attributeValueId: string;
  readonly valueCode: string;
  readonly valueLabel: string;
  readonly selected: boolean;
  /** True when at least one backend variant pairs this option with all other currently selected axes. */
  readonly compatibleWithCurrentSelection: boolean;
  /** True when at least one compatible variant is currently in stock. */
  readonly inStockWithCurrentSelection: boolean;
  /** True when at least one variant on this product uses this value anywhere. */
  readonly existsInProduct: boolean;
}

export interface VariantAxisState {
  readonly attributeId: string;
  readonly attributeCode: string;
  readonly attributeLabel: string;
  readonly selectedValueId: string | null;
  readonly options: readonly VariantAxisOptionState[];
}

export interface ProductPurchaseConfigurationBoundary {
  readonly productId: string;
  readonly variantId: string | null;
  readonly sku: string | null;
  readonly selectedAttributeValues: Readonly<Record<string, string>>;
  readonly completeness: "COMPLETE" | "INCOMPLETE" | "INVALID" | "UNAVAILABLE";
  readonly valid: boolean;
  readonly inStock: boolean;
  readonly presentationPrice: ProductVariantPriceModel | null;
}

export interface VariantResolutionState {
  readonly status: VariantSelectionStatus;
  readonly isSingleVariantAutoResolved: boolean;
  readonly selectedOptions: Readonly<Record<string, string>>;
  readonly resolvedVariant: ProductVariantModel | null;
  readonly matchingCandidates: readonly ProductVariantModel[];
  readonly missingAxes: readonly ProductVariantAxisModel[];
  readonly axisStates: readonly VariantAxisState[];
  readonly galleryImages: readonly ProductGalleryImageModel[];
  readonly displayPrice: ProductVariantPriceModel | null;
  readonly displayPriceSummary: ProductPriceSummaryModel;
  readonly availabilityState: "IN_STOCK" | "OUT_OF_STOCK" | "SELECTION_REQUIRED";
  readonly purchaseBoundary: ProductPurchaseConfigurationBoundary;
}

const VALID_UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const VALID_SKU_RE = /^[A-Za-z0-9._:-]{1,64}$/;

function variantMatchesSelections(
  variant: ProductVariantModel,
  selections: Readonly<Record<string, string>>,
): boolean {
  for (const [attributeId, attributeValueId] of Object.entries(selections)) {
    const matched = variant.options.some(
      (opt) => opt.attributeId === attributeId && opt.attributeValueId === attributeValueId,
    );
    if (!matched) {
      return false;
    }
  }
  return true;
}

function sanitizeSelectionsForProduct(
  product: ProductDetailModel,
  rawSelections: Readonly<Record<string, string>>,
): Readonly<Record<string, string>> {
  if (product.variantAxes.length === 0) {
    return {};
  }
  const allowedByAxis = new Map<string, Set<string>>();
  for (const axis of product.variantAxes) {
    allowedByAxis.set(
      axis.attributeId,
      new Set(axis.options.map((option) => option.attributeValueId)),
    );
  }
  const clean: Record<string, string> = {};
  for (const axis of product.variantAxes) {
    const candidateValue = rawSelections[axis.attributeId];
    if (
      typeof candidateValue === "string" &&
      allowedByAxis.get(axis.attributeId)?.has(candidateValue)
    ) {
      clean[axis.attributeId] = candidateValue;
    }
  }
  return clean;
}

export function selectionMapFromVariant(
  variant: ProductVariantModel,
): Readonly<Record<string, string>> {
  const map: Record<string, string> = {};
  for (const opt of variant.options) {
    map[opt.attributeId] = opt.attributeValueId;
  }
  return map;
}

/**
 * Safely resolves an optional query-string ?sku or ?variant parameter ONLY against
 * variants belonging to this tenant's resolved product (rejecting foreign/invalid inputs).
 */
export function resolveInitialVariantSelections(
  product: ProductDetailModel,
  params?: { readonly sku?: string | null; readonly variantId?: string | null },
): Readonly<Record<string, string>> {
  if (product.variants.length === 0 || product.variantAxes.length === 0) {
    return {};
  }
  if (product.variants.length === 1) {
    return selectionMapFromVariant(product.variants[0]!);
  }

  const rawSku = typeof params?.sku === "string" ? params.sku.trim() : "";
  if (rawSku.length > 0 && VALID_SKU_RE.test(rawSku)) {
    const bySku = product.variants.find(
      (variant) => variant.sku.toLowerCase() === rawSku.toLowerCase(),
    );
    if (bySku) {
      return selectionMapFromVariant(bySku);
    }
  }

  const rawVariantId =
    typeof params?.variantId === "string" ? params.variantId.trim().toLowerCase() : "";
  if (rawVariantId.length > 0 && VALID_UUID_RE.test(rawVariantId)) {
    const byId = product.variants.find((variant) => variant.id.toLowerCase() === rawVariantId);
    if (byId) {
      return selectionMapFromVariant(byId);
    }
  }

  // If every axis genuinely has only a single choice, pre-select it deterministically.
  if (product.variantAxes.every((axis) => axis.options.length === 1)) {
    const auto: Record<string, string> = {};
    for (const axis of product.variantAxes) {
      auto[axis.attributeId] = axis.options[0]!.attributeValueId;
    }
    return auto;
  }

  return {};
}

/**
 * Computes next axis selections when a shopper clicks an option:
 * - Toggling an already selected value on multi-option axes deselects it (if single-value axis, keeps it).
 * - Choosing a value compatible with existing other axes preserves those other axes.
 * - Choosing a value incompatible with another axis clears only conflicting other axes so the user
 *   never gets trapped in an unrecoverable dead end.
 */
export function selectVariantOption(
  product: ProductDetailModel,
  currentSelections: Readonly<Record<string, string>>,
  attributeId: string,
  attributeValueId: string,
): Readonly<Record<string, string>> {
  const cleanCurrent = sanitizeSelectionsForProduct(product, currentSelections);
  const axis = product.variantAxes.find((item) => item.attributeId === attributeId);
  if (!axis || !axis.options.some((opt) => opt.attributeValueId === attributeValueId)) {
    return cleanCurrent;
  }

  if (cleanCurrent[attributeId] === attributeValueId) {
    if (axis.options.length <= 1) {
      return cleanCurrent;
    }
    const next = { ...cleanCurrent };
    delete next[attributeId];
    return next;
  }

  const candidateVariants = product.variants.filter((variant) =>
    variant.options.some(
      (opt) => opt.attributeId === attributeId && opt.attributeValueId === attributeValueId,
    ),
  );
  if (candidateVariants.length === 0) {
    return cleanCurrent;
  }

  const next: Record<string, string> = {
    ...cleanCurrent,
    [attributeId]: attributeValueId,
  };

  if (!candidateVariants.some((variant) => variantMatchesSelections(variant, next))) {
    // Keep only other axes that have at least one valid combination with the newly picked option.
    for (const otherAxisId of Object.keys(cleanCurrent)) {
      if (otherAxisId === attributeId) {
        continue;
      }
      const otherValueId = cleanCurrent[otherAxisId]!;
      const pairSupported = candidateVariants.some((variant) =>
        variant.options.some(
          (opt) => opt.attributeId === otherAxisId && opt.attributeValueId === otherValueId,
        ),
      );
      if (!pairSupported) {
        delete next[otherAxisId];
      }
    }
  }

  return next;
}

export function clearVariantSelections(): Readonly<Record<string, string>> {
  return {};
}

export function resolveVariantGalleryMedia(
  product: ProductDetailModel,
  selectedOptions: Readonly<Record<string, string>>,
  resolvedVariant: ProductVariantModel | null,
  matchingCandidates: readonly ProductVariantModel[],
): readonly ProductGalleryImageModel[] {
  if (product.images.length === 0) {
    return [];
  }

  const sharedImages = product.images.filter((image) => image.variantId === null);

  if (resolvedVariant) {
    const variantSpecific = product.images.filter(
      (image) => image.variantId === resolvedVariant.id,
    );
    if (variantSpecific.length > 0) {
      const seen = new Set(variantSpecific.map((item) => item.mediaId));
      const combined = [...variantSpecific];
      for (const shared of sharedImages) {
        if (!seen.has(shared.mediaId)) {
          combined.push(shared);
        }
      }
      return combined;
    }
    return sharedImages.length > 0 ? sharedImages : product.images;
  }

  if (Object.keys(selectedOptions).length > 0 && matchingCandidates.length > 0) {
    const matchingVariantIds = new Set(matchingCandidates.map((variant) => variant.id));
    const candidateSpecific = product.images.filter(
      (image) => image.variantId !== null && matchingVariantIds.has(image.variantId),
    );
    if (candidateSpecific.length > 0) {
      const seen = new Set(candidateSpecific.map((item) => item.mediaId));
      const combined = [...candidateSpecific];
      for (const shared of sharedImages) {
        if (!seen.has(shared.mediaId)) {
          combined.push(shared);
        }
      }
      return combined;
    }
  }

  if (sharedImages.length > 0) {
    const seen = new Set(sharedImages.map((item) => item.mediaId));
    const ordered = [...sharedImages];
    for (const img of product.images) {
      if (!seen.has(img.mediaId)) {
        ordered.push(img);
      }
    }
    return ordered;
  }

  return product.images;
}

function buildAxisStates(
  product: ProductDetailModel,
  selectedOptions: Readonly<Record<string, string>>,
): readonly VariantAxisState[] {
  return product.variantAxes.map((axis) => {
    const selectedValueId = selectedOptions[axis.attributeId] ?? null;
    const otherSelections: Record<string, string> = {};
    for (const [k, v] of Object.entries(selectedOptions)) {
      if (k !== axis.attributeId) {
        otherSelections[k] = v;
      }
    }

    const options: VariantAxisOptionState[] = axis.options.map((opt) => {
      const matchingOther = product.variants.filter((variant) => {
        if (
          !variant.options.some(
            (vOpt) =>
              vOpt.attributeId === axis.attributeId &&
              vOpt.attributeValueId === opt.attributeValueId,
          )
        ) {
          return false;
        }
        return variantMatchesSelections(variant, otherSelections);
      });
      const existsInProduct = product.variants.some((variant) =>
        variant.options.some(
          (vOpt) =>
            vOpt.attributeId === axis.attributeId && vOpt.attributeValueId === opt.attributeValueId,
        ),
      );
      return {
        attributeId: axis.attributeId,
        attributeValueId: opt.attributeValueId,
        valueCode: opt.valueCode,
        valueLabel: opt.valueLabel,
        selected: selectedValueId === opt.attributeValueId,
        compatibleWithCurrentSelection: matchingOther.length > 0,
        inStockWithCurrentSelection: matchingOther.some((variant) => variant.inStock),
        existsInProduct,
      };
    });

    return {
      attributeId: axis.attributeId,
      attributeCode: axis.attributeCode,
      attributeLabel: axis.attributeLabel,
      selectedValueId,
      options,
    };
  });
}

export function resolveVariantSelectionState(
  product: ProductDetailModel,
  rawSelections: Readonly<Record<string, string>>,
): VariantResolutionState {
  if (product.variants.length === 0) {
    return {
      status: "UNAVAILABLE_PRODUCT",
      isSingleVariantAutoResolved: false,
      selectedOptions: {},
      resolvedVariant: null,
      matchingCandidates: [],
      missingAxes: product.variantAxes,
      axisStates: buildAxisStates(product, {}),
      galleryImages: resolveVariantGalleryMedia(product, {}, null, []),
      displayPrice: null,
      displayPriceSummary: product.priceSummary,
      availabilityState: "OUT_OF_STOCK",
      purchaseBoundary: {
        productId: product.id,
        variantId: null,
        sku: null,
        selectedAttributeValues: {},
        completeness: "UNAVAILABLE",
        valid: false,
        inStock: false,
        presentationPrice: null,
      },
    };
  }

  // Case A: Single backend variant without selectable axes (auto-resolved immediately).
  if (product.variants.length === 1 && product.variantAxes.length === 0) {
    const onlyVariant = product.variants[0]!;
    const galleryImages = resolveVariantGalleryMedia(product, {}, onlyVariant, [onlyVariant]);
    const status: VariantSelectionStatus = onlyVariant.inStock
      ? "AVAILABLE_VARIANT"
      : "UNAVAILABLE_VARIANT";
    return {
      status,
      isSingleVariantAutoResolved: true,
      selectedOptions: {},
      resolvedVariant: onlyVariant,
      matchingCandidates: [onlyVariant],
      missingAxes: [],
      axisStates: [],
      galleryImages,
      displayPrice: onlyVariant.price,
      displayPriceSummary: product.priceSummary,
      availabilityState: onlyVariant.inStock ? "IN_STOCK" : "OUT_OF_STOCK",
      purchaseBoundary: {
        productId: product.id,
        variantId: onlyVariant.id,
        sku: onlyVariant.sku,
        selectedAttributeValues: {},
        completeness: onlyVariant.inStock ? "COMPLETE" : "UNAVAILABLE",
        valid: onlyVariant.inStock,
        inStock: onlyVariant.inStock,
        presentationPrice: onlyVariant.price,
      },
    };
  }

  // Multi-variant product without structured variant axes (legacy/fallback projection).
  if (product.variantAxes.length === 0) {
    const anyInStock = product.variants.some((variant) => variant.inStock);
    return {
      status: "INCOMPLETE_SELECTION",
      isSingleVariantAutoResolved: false,
      selectedOptions: {},
      resolvedVariant: null,
      matchingCandidates: product.variants,
      missingAxes: [],
      axisStates: [],
      galleryImages: resolveVariantGalleryMedia(product, {}, null, product.variants),
      displayPrice: null,
      displayPriceSummary: product.priceSummary,
      availabilityState: anyInStock ? "IN_STOCK" : "OUT_OF_STOCK",
      purchaseBoundary: {
        productId: product.id,
        variantId: null,
        sku: null,
        selectedAttributeValues: {},
        completeness: "INCOMPLETE",
        valid: false,
        inStock: false,
        presentationPrice: null,
      },
    };
  }

  const selectedOptions = sanitizeSelectionsForProduct(product, rawSelections);
  const axisStates = buildAxisStates(product, selectedOptions);
  const missingAxes = product.variantAxes.filter((axis) => !selectedOptions[axis.attributeId]);
  const matchingCandidates = product.variants.filter((variant) =>
    variantMatchesSelections(variant, selectedOptions),
  );

  // Explicit incomplete selection before all axes are populated.
  if (missingAxes.length > 0) {
    const status: VariantSelectionStatus =
      matchingCandidates.length === 0 ? "INVALID_COMBINATION" : "INCOMPLETE_SELECTION";
    return {
      status,
      isSingleVariantAutoResolved: false,
      selectedOptions,
      resolvedVariant: null,
      matchingCandidates,
      missingAxes,
      axisStates,
      galleryImages: resolveVariantGalleryMedia(product, selectedOptions, null, matchingCandidates),
      displayPrice: null,
      displayPriceSummary: product.priceSummary,
      availabilityState:
        matchingCandidates.length > 0 && matchingCandidates.some((v) => v.inStock)
          ? "SELECTION_REQUIRED"
          : "OUT_OF_STOCK",
      purchaseBoundary: {
        productId: product.id,
        variantId: null,
        sku: null,
        selectedAttributeValues: selectedOptions,
        completeness: status === "INVALID_COMBINATION" ? "INVALID" : "INCOMPLETE",
        valid: false,
        inStock: false,
        presentationPrice: null,
      },
    };
  }

  // All axes selected.
  if (matchingCandidates.length !== 1) {
    return {
      status: "INVALID_COMBINATION",
      isSingleVariantAutoResolved: false,
      selectedOptions,
      resolvedVariant: null,
      matchingCandidates,
      missingAxes: [],
      axisStates,
      galleryImages: resolveVariantGalleryMedia(product, selectedOptions, null, matchingCandidates),
      displayPrice: null,
      displayPriceSummary: product.priceSummary,
      availabilityState: "OUT_OF_STOCK",
      purchaseBoundary: {
        productId: product.id,
        variantId: null,
        sku: null,
        selectedAttributeValues: selectedOptions,
        completeness: "INVALID",
        valid: false,
        inStock: false,
        presentationPrice: null,
      },
    };
  }

  const resolvedVariant = matchingCandidates[0]!;
  const status: VariantSelectionStatus = resolvedVariant.inStock
    ? "AVAILABLE_VARIANT"
    : "UNAVAILABLE_VARIANT";

  return {
    status,
    isSingleVariantAutoResolved:
      product.variants.length === 1 &&
      product.variantAxes.every((axis) => axis.options.length === 1),
    selectedOptions,
    resolvedVariant,
    matchingCandidates,
    missingAxes: [],
    axisStates,
    galleryImages: resolveVariantGalleryMedia(
      product,
      selectedOptions,
      resolvedVariant,
      matchingCandidates,
    ),
    displayPrice: resolvedVariant.price,
    displayPriceSummary: product.priceSummary,
    availabilityState: resolvedVariant.inStock ? "IN_STOCK" : "OUT_OF_STOCK",
    purchaseBoundary: {
      productId: product.id,
      variantId: resolvedVariant.id,
      sku: resolvedVariant.sku,
      selectedAttributeValues: selectedOptions,
      completeness: resolvedVariant.inStock ? "COMPLETE" : "UNAVAILABLE",
      valid: resolvedVariant.inStock,
      inStock: resolvedVariant.inStock,
      presentationPrice: resolvedVariant.price,
    },
  };
}
