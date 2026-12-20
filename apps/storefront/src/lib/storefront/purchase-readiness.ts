import type { CustomizationSelectionPayloadItem } from "./product-customization";
import type { VariantSelectionStatus } from "./variant-selection";

export const MIN_ITEM_QUANTITY = 1;
export const MAX_ITEM_QUANTITY = 50;

export type PurchaseReadinessState =
  | "INCOMPLETE_VARIANT"
  | "INVALID_VARIANT"
  | "UNAVAILABLE_VARIANT"
  | "INVALID_QUANTITY"
  | "INCOMPLETE_CUSTOMIZATION"
  | "INVALID_CUSTOMIZATION"
  | "VALIDATION_PENDING"
  | "READY_FOR_CART_INTEGRATION";

/**
 * Typed handoff strictly compatible with backend CartDtos.AddCartItemRequest.
 * Deliberately excludes tenant IDs, client-calculated prices, taxes, and auth tokens.
 */
export interface Phase8ECartHandoff {
  readonly productId: string;
  readonly variantId: string;
  readonly quantity: number;
  readonly selections: readonly CustomizationSelectionPayloadItem[];
  readonly readiness: PurchaseReadinessState;
  readonly serverConfigurationHash: string | null;
}

export interface PurchaseReadinessResult {
  readonly state: PurchaseReadinessState;
  readonly ready: boolean;
  readonly label: string;
  readonly detail: string;
  readonly handoff: Phase8ECartHandoff | null;
}

export function validateItemQuantity(raw: string | number): {
  readonly valid: boolean;
  readonly value: number | null;
  readonly error: string | null;
} {
  if (typeof raw === "number") {
    if (!Number.isInteger(raw) || raw < MIN_ITEM_QUANTITY || raw > MAX_ITEM_QUANTITY) {
      return {
        valid: false,
        value: null,
        error: `Quantity must be a whole number between ${MIN_ITEM_QUANTITY} and ${MAX_ITEM_QUANTITY}.`,
      };
    }
    return { valid: true, value: raw, error: null };
  }

  const trimmed = raw.trim();
  if (!/^[0-9]+$/.test(trimmed)) {
    return {
      valid: false,
      value: null,
      error: `Enter a whole number between ${MIN_ITEM_QUANTITY} and ${MAX_ITEM_QUANTITY}.`,
    };
  }
  const parsed = Number.parseInt(trimmed, 10);
  if (!Number.isSafeInteger(parsed) || parsed < MIN_ITEM_QUANTITY || parsed > MAX_ITEM_QUANTITY) {
    return {
      valid: false,
      value: null,
      error: `Quantity must be between ${MIN_ITEM_QUANTITY} and ${MAX_ITEM_QUANTITY}.`,
    };
  }
  return { valid: true, value: parsed, error: null };
}

export function evaluatePurchaseReadiness(input: {
  readonly productId: string;
  readonly variantStatus: VariantSelectionStatus;
  readonly resolvedVariantId: string | null;
  readonly variantInStock: boolean;
  readonly quantityValid: boolean;
  readonly quantity: number;
  readonly hasMissingRequiredCustomization: boolean;
  readonly customizationValid: boolean;
  readonly serverPreviewPending: boolean;
  readonly serverPreviewError: boolean;
  readonly selections: readonly CustomizationSelectionPayloadItem[];
  readonly serverConfigurationHash: string | null;
  readonly missingAxisLabels: readonly string[];
}): PurchaseReadinessResult {
  if (input.variantStatus === "INVALID_COMBINATION") {
    return {
      state: "INVALID_VARIANT",
      ready: false,
      label: "Combination unavailable",
      detail: "Choose an offered option combination before continuing.",
      handoff: null,
    };
  }

  if (input.variantStatus === "INCOMPLETE_SELECTION" || !input.resolvedVariantId) {
    const missingText =
      input.missingAxisLabels.length > 0 ? input.missingAxisLabels.join(" and ") : "options";
    return {
      state: "INCOMPLETE_VARIANT",
      ready: false,
      label: `Select ${missingText}`,
      detail: `Choose ${missingText} to confirm availability and pricing.`,
      handoff: null,
    };
  }

  if (input.variantStatus === "UNAVAILABLE_VARIANT" || !input.variantInStock) {
    return {
      state: "UNAVAILABLE_VARIANT",
      ready: false,
      label: "Out of stock",
      detail: "This configuration currently has no sellable inventory.",
      handoff: null,
    };
  }

  if (!input.quantityValid) {
    return {
      state: "INVALID_QUANTITY",
      ready: false,
      label: "Invalid quantity",
      detail: `Choose a quantity between ${MIN_ITEM_QUANTITY} and ${MAX_ITEM_QUANTITY}.`,
      handoff: null,
    };
  }

  if (input.hasMissingRequiredCustomization) {
    return {
      state: "INCOMPLETE_CUSTOMIZATION",
      ready: false,
      label: "Complete required details",
      detail: "Fill in all required personalization fields to continue.",
      handoff: null,
    };
  }

  if (!input.customizationValid || input.serverPreviewError) {
    return {
      state: "INVALID_CUSTOMIZATION",
      ready: false,
      label: "Review customization",
      detail: "Resolve the highlighted customization errors to continue.",
      handoff: null,
    };
  }

  if (input.serverPreviewPending) {
    return {
      state: "VALIDATION_PENDING",
      ready: false,
      label: "Checking configuration…",
      detail: "Verifying your selection and pricing with the server.",
      handoff: null,
    };
  }

  return {
    state: "READY_FOR_CART_INTEGRATION",
    ready: true,
    label: "Cart checkout coming soon",
    detail:
      "Configuration verified and ready. Adding items to bag is deferred until the upcoming cart release.",
    handoff: {
      productId: input.productId,
      variantId: input.resolvedVariantId,
      quantity: input.quantity,
      selections: input.selections,
      readiness: "READY_FOR_CART_INTEGRATION",
      serverConfigurationHash: input.serverConfigurationHash,
    },
  };
}
