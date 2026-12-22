import type { CartMergeSummary, CartMergeWarning } from "@commerceos/api-client";
import type { CartWarningModel } from "./cart-contract";

export type CartMergeOrchestrationState =
  | "NOT_REQUIRED"
  | "READY"
  | "MERGING"
  | "MERGED"
  | "MERGED_WITH_WARNINGS"
  | "OUTCOME_UNKNOWN"
  | "RETRY_REQUIRED"
  | "TERMINAL_ERROR";

export interface CartMergeBannerState {
  readonly status: CartMergeOrchestrationState;
  readonly warnings: readonly CartWarningModel[];
  readonly message: string | null;
}

export const IDLE_CART_MERGE_STATE: CartMergeBannerState = {
  status: "NOT_REQUIRED",
  warnings: [],
  message: null,
};

const PENDING_MERGE_NOTICE_TTL_MS = 60_000;

interface PendingCartMergeNotice {
  readonly sessionIdentityKey: string;
  readonly state: CartMergeBannerState;
  readonly expiresAtMs: number;
}

/**
 * Ephemeral single-tab in-memory handoff for non-sensitive merge status notices across
 * client-side SPA redirects (e.g., `/auth/login` -> `/cart` or `/checkout`).
 * Never uses Web Storage, cookies, tokens, or PII, and never holds authoritative cart items.
 */
let pendingMergeNotice: PendingCartMergeNotice | null = null;

export function recordPendingCartMergeNotice(
  sessionIdentityKey: string,
  state: CartMergeBannerState,
  nowMs = Date.now(),
): void {
  if (
    !sessionIdentityKey.startsWith("AUTH:") ||
    state.status === "NOT_REQUIRED" ||
    state.status === "READY"
  ) {
    pendingMergeNotice = null;
    return;
  }
  pendingMergeNotice = {
    sessionIdentityKey,
    state,
    expiresAtMs: nowMs + PENDING_MERGE_NOTICE_TTL_MS,
  };
}

export function readPendingCartMergeNotice(
  sessionIdentityKey: string,
  nowMs = Date.now(),
): CartMergeBannerState {
  if (!pendingMergeNotice) {
    return IDLE_CART_MERGE_STATE;
  }
  if (
    nowMs > pendingMergeNotice.expiresAtMs ||
    !sessionIdentityKey.startsWith("AUTH:") ||
    pendingMergeNotice.sessionIdentityKey !== sessionIdentityKey
  ) {
    return IDLE_CART_MERGE_STATE;
  }
  return pendingMergeNotice.state;
}

export function clearPendingCartMergeNotice(): void {
  pendingMergeNotice = null;
}

function sanitizeWarningMessage(raw: string | undefined, reasonCode: string): string {
  const trimmed = raw?.trim() ?? "";
  if (trimmed.length > 0 && trimmed.length <= 240) {
    return trimmed;
  }
  switch (reasonCode) {
    case "QUANTITY_ADJUSTED":
    case "QTY_CAPPED":
    case "INSUFFICIENT_STOCK":
      return "Item quantity was adjusted to match current availability.";
    case "ITEM_UNAVAILABLE":
    case "UNPUBLISHED":
    case "PRODUCT_UNAVAILABLE":
      return "An unavailable item could not be carried over during bag combination.";
    case "COUPON_REMOVED":
      return "Your previous coupon is no longer eligible on the combined bag and was removed.";
    case "COUPON_CHANGED":
      return "Your account coupon was retained over the guest bag coupon.";
    case "MERGE_RETRY_REQUIRED":
      return "Your guest shopping bag could not be combined yet and remains preserved.";
    default:
      return "Some items or promotions changed while combining your shopping bags.";
  }
}

export function adaptCartMergeWarnings(
  rawWarnings: readonly CartMergeWarning[] | undefined,
): readonly CartWarningModel[] {
  if (!Array.isArray(rawWarnings) || rawWarnings.length === 0) {
    return [];
  }
  return rawWarnings.map((w) => {
    const reasonCode = w.reasonCode?.trim() || "UNKNOWN";
    return {
      itemId: w.itemId?.trim() ? w.itemId.trim() : null,
      productId: w.productId ?? null,
      variantId: w.variantId ?? null,
      reasonCode,
      requestedQuantity:
        typeof w.requestedQuantity === "number" && Number.isFinite(w.requestedQuantity)
          ? w.requestedQuantity
          : 0,
      retainedQuantity:
        typeof w.retainedQuantity === "number" && Number.isFinite(w.retainedQuantity)
          ? w.retainedQuantity
          : 0,
      message: sanitizeWarningMessage(w.message, reasonCode),
    };
  });
}

/**
 * Classifies the backend-authoritative `SessionResponse.cartMerge` summary returned after login.
 * Never performs client-side merge arithmetic or assumes unconfirmed clearance.
 */
export function classifyCartMergeOutcome(
  summary: CartMergeSummary | null | undefined,
): CartMergeBannerState {
  if (!summary) {
    return IDLE_CART_MERGE_STATE;
  }

  const warnings = adaptCartMergeWarnings(summary.warnings);
  const needsRetry = warnings.some((w) => w.reasonCode === "MERGE_RETRY_REQUIRED");

  if (needsRetry) {
    return {
      status: "RETRY_REQUIRED",
      warnings,
      message:
        "We signed you in, but your guest shopping bag could not be combined right now. It remains preserved so you can retry safely.",
    };
  }

  if (!summary.merged && warnings.length === 0) {
    return IDLE_CART_MERGE_STATE;
  }

  if (warnings.length > 0) {
    return {
      status: "MERGED_WITH_WARNINGS",
      warnings,
      message: "Your shopping bags have been combined. Review the updates below before checkout.",
    };
  }

  return {
    status: "MERGED",
    warnings: [],
    message: "Your guest shopping bag has been combined with your account bag.",
  };
}

export function classifyMergedCartWarnings(
  warnings: readonly CartWarningModel[],
  didAttemptRetry: boolean,
): CartMergeBannerState {
  const needsRetry = warnings.some((w) => w.reasonCode === "MERGE_RETRY_REQUIRED");
  if (needsRetry) {
    return {
      status: "RETRY_REQUIRED",
      warnings,
      message:
        "Your guest shopping bag could not be combined right now and remains preserved. Please retry.",
    };
  }
  if (warnings.length > 0) {
    return {
      status: "MERGED_WITH_WARNINGS",
      warnings,
      message: "Your shopping bags have been combined. Review the updates below before checkout.",
    };
  }
  if (didAttemptRetry) {
    return {
      status: "MERGED",
      warnings: [],
      message: "Your shopping bag is up to date.",
    };
  }
  return IDLE_CART_MERGE_STATE;
}
