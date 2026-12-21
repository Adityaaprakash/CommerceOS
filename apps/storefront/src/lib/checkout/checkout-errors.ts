import type { ProblemViolation } from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { mapViolationsToFieldErrors, type CheckoutFieldErrors } from "./checkout-validation";

export type CheckoutErrorKind =
  | "VALIDATION_FAILED"
  | "COUPON_REJECTED"
  | "UNSERVICEABLE_OR_SHIPPING"
  | "COD_INELIGIBLE"
  | "VERSION_CONFLICT"
  | "QUOTE_CHANGED"
  | "EXPIRED_SESSION"
  | "CSRF_INVALID"
  | "RATE_LIMITED"
  | "FORBIDDEN"
  | "AMBIGUOUS_OR_OUTAGE";

export interface CheckoutErrorSummary {
  readonly kind: CheckoutErrorKind;
  readonly status: number;
  readonly code: string;
  readonly message: string;
  readonly fieldErrors: CheckoutFieldErrors;
  readonly violations: readonly ProblemViolation[];
  readonly retryAfterSeconds?: number;
  readonly shouldRefreshCart: boolean;
}

export function classifyCheckoutError(error: unknown): CheckoutErrorSummary {
  if (error instanceof StorefrontApiError) {
    const fieldErrors = mapViolationsToFieldErrors(error.violations);

    if (error.status === 401 || error.code === "AUTHENTICATION_REQUIRED") {
      return {
        kind: "EXPIRED_SESSION",
        status: error.status,
        code: error.code,
        message: "Your checkout session expired. Please verify your bag and retry.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
      };
    }

    if (error.code === "QUOTE_CHANGED") {
      return {
        kind: "QUOTE_CHANGED",
        status: error.status,
        code: error.code,
        message:
          error.detail ||
          "Checkout pricing or availability changed since your quote was created. Refresh your quote to review updated totals.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.status === 412 || error.code === "PRECONDITION_FAILED") {
      return {
        kind: "VERSION_CONFLICT",
        status: error.status,
        code: error.code,
        message: "Your shopping bag changed. We refreshed your bag state while keeping your form.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
      };
    }

    if (error.status === 422 || error.category === "VALIDATION") {
      return {
        kind: "VALIDATION_FAILED",
        status: error.status,
        code: error.code,
        message: error.detail || "Please review the highlighted checkout fields.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.code.startsWith("COUPON_")) {
      return {
        kind: "COUPON_REJECTED",
        status: error.status,
        code: error.code,
        message: error.detail || "That coupon code cannot be applied to your current bag.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.status === 409 && /cash on delivery|cod/i.test(error.detail)) {
      return {
        kind: "COD_INELIGIBLE",
        status: error.status,
        code: error.code,
        message: error.detail || "Cash on Delivery is not available for this destination or bag.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.status === 409 && /serviceable|shipping|origin|pincode|postal/i.test(error.detail)) {
      return {
        kind: "UNSERVICEABLE_OR_SHIPPING",
        status: error.status,
        code: error.code,
        message: error.detail || "Destination postal code is not currently serviceable.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.status === 409) {
      return {
        kind: "VERSION_CONFLICT",
        status: error.status,
        code: error.code,
        message:
          error.detail ||
          "Checkout state changed while calculating your quote. Refreshing your bag.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
      };
    }

    if (error.status === 403 && error.code === "CSRF_INVALID") {
      return {
        kind: "CSRF_INVALID",
        status: error.status,
        code: error.code,
        message: "Security token refreshed. Please submit your checkout request again.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.status === 403) {
      return {
        kind: "FORBIDDEN",
        status: error.status,
        code: error.code,
        message: error.detail || "Checkout is currently unavailable for this storefront.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
      };
    }

    if (error.status === 429) {
      return {
        kind: "RATE_LIMITED",
        status: error.status,
        code: error.code,
        message:
          error.detail || "Too many checkout requests right now. Please wait a moment and retry.",
        fieldErrors,
        violations: error.violations,
        retryAfterSeconds: error.retryAfterSeconds,
        shouldRefreshCart: false,
      };
    }

    return {
      kind: "AMBIGUOUS_OR_OUTAGE",
      status: error.status,
      code: error.code,
      message: error.detail || "Unable to complete checkout quote calculation right now.",
      fieldErrors,
      violations: error.violations,
      shouldRefreshCart: false,
    };
  }

  return {
    kind: "AMBIGUOUS_OR_OUTAGE",
    status: 503,
    code: "CHECKOUT_UNAVAILABLE",
    message:
      error instanceof Error && error.message.trim().length > 0
        ? error.message
        : "Unable to reach checkout services. Your entered details have been kept.",
    fieldErrors: {},
    violations: [],
    shouldRefreshCart: false,
  };
}

export type OrderPlacementOutcomeCategory = "REJECTED_BEFORE_ORDER" | "OUTCOME_UNKNOWN";

export interface OrderPlacementErrorSummary {
  readonly outcomeCategory: OrderPlacementOutcomeCategory;
  readonly targetState:
    | "QUOTE_CHANGED"
    | "REVALIDATION_REQUIRED"
    | "OUTCOME_UNKNOWN"
    | "RECOVERABLE_ERROR"
    | "TERMINAL_ERROR";
  readonly status: number;
  readonly code: string;
  readonly message: string;
  readonly fieldErrors: CheckoutFieldErrors;
  readonly violations: readonly ProblemViolation[];
  readonly retryAfterSeconds?: number;
  readonly shouldRefreshCart: boolean;
  readonly shouldRefreshQuote: boolean;
}

export function classifyOrderPlacementError(error: unknown): OrderPlacementErrorSummary {
  if (error instanceof StorefrontApiError) {
    const fieldErrors = mapViolationsToFieldErrors(error.violations);

    if (
      error.category === "NETWORK" ||
      error.category === "TIMEOUT" ||
      error.category === "ABORTED"
    ) {
      return {
        outcomeCategory: "OUTCOME_UNKNOWN",
        targetState: "OUTCOME_UNKNOWN",
        status: error.status,
        code: error.code,
        message:
          "The connection was interrupted before we could confirm whether your order was created. Check your order status safely before starting another attempt.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: false,
      };
    }

    if (error.status >= 500 || error.category === "MALFORMED_RESPONSE") {
      return {
        outcomeCategory: "OUTCOME_UNKNOWN",
        targetState: "OUTCOME_UNKNOWN",
        status: error.status,
        code: error.code,
        message:
          "Our checkout server could not confirm your order response. Safely re-check this attempt to avoid placing a duplicate order.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: false,
      };
    }

    if (error.code === "QUOTE_CHANGED") {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "QUOTE_CHANGED",
        status: error.status,
        code: error.code,
        message:
          error.detail ||
          "Prices, shipping, coupon, or payment eligibility changed since your quote was created.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: true,
      };
    }

    if (error.code === "QUOTE_EXPIRED") {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "REVALIDATION_REQUIRED",
        status: error.status,
        code: error.code,
        message:
          error.detail ||
          "Your 10-minute checkout quote expired before order placement. Recalculate your quote cleanly to continue.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: true,
      };
    }

    if (error.status === 401 || error.code === "AUTHENTICATION_REQUIRED") {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "REVALIDATION_REQUIRED",
        status: error.status,
        code: error.code,
        message:
          error.detail ||
          "Your shopper or guest checkout session expired before order creation. Refresh bag state to continue.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
        shouldRefreshQuote: false,
      };
    }

    if (error.status === 403 && error.code === "CSRF_INVALID") {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "RECOVERABLE_ERROR",
        status: error.status,
        code: error.code,
        message: "Security token refreshed. No order was created—review and submit again.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: false,
      };
    }

    if (error.status === 403) {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "TERMINAL_ERROR",
        status: error.status,
        code: error.code,
        message: error.detail || "Order placement is currently restricted for this storefront.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: false,
      };
    }

    if (error.status === 404) {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "REVALIDATION_REQUIRED",
        status: error.status,
        code: error.code,
        message:
          error.detail || "Your checkout quote could not be found. Recalculate your quote cleanly.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
        shouldRefreshQuote: true,
      };
    }

    if (error.status === 409) {
      if (/idempotency record is incomplete/i.test(error.detail)) {
        return {
          outcomeCategory: "OUTCOME_UNKNOWN",
          targetState: "OUTCOME_UNKNOWN",
          status: error.status,
          code: error.code,
          message:
            "Your previous order attempt is still settling. Retry with status verification before placing a new order.",
          fieldErrors,
          violations: error.violations,
          shouldRefreshCart: false,
          shouldRefreshQuote: false,
        };
      }
      if (/already been consumed|already exists/i.test(error.detail)) {
        return {
          outcomeCategory: "REJECTED_BEFORE_ORDER",
          targetState: "REVALIDATION_REQUIRED",
          status: error.status,
          code: error.code,
          message:
            error.detail ||
            "This checkout quote has already been used. Refresh your bag and quote cleanly.",
          fieldErrors,
          violations: error.violations,
          shouldRefreshCart: true,
          shouldRefreshQuote: true,
        };
      }
      if (/concurrency|idempotency|different payload|mismatch/i.test(error.detail)) {
        return {
          outcomeCategory: "REJECTED_BEFORE_ORDER",
          targetState: "RECOVERABLE_ERROR",
          status: error.status,
          code: error.code,
          message:
            error.detail ||
            "Temporary checkout concurrency prevented order creation. Your form inputs were kept.",
          fieldErrors,
          violations: error.violations,
          shouldRefreshCart: false,
          shouldRefreshQuote: false,
        };
      }
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "REVALIDATION_REQUIRED",
        status: error.status,
        code: error.code,
        message:
          error.detail ||
          "Stock, coupon eligibility, or shipping conditions prevented order placement. Review your bag and quote.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
        shouldRefreshQuote: true,
      };
    }

    if (error.status === 412 || error.code === "PRECONDITION_FAILED") {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "REVALIDATION_REQUIRED",
        status: error.status,
        code: error.code,
        message:
          "Your shopping bag changed before order creation. We refreshed your bag while keeping your checkout inputs.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: true,
        shouldRefreshQuote: true,
      };
    }

    if (error.status === 422 || error.status === 400 || error.category === "VALIDATION") {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "RECOVERABLE_ERROR",
        status: error.status,
        code: error.code,
        message: error.detail || "Please review the highlighted checkout contact details.",
        fieldErrors,
        violations: error.violations,
        shouldRefreshCart: false,
        shouldRefreshQuote: false,
      };
    }

    if (error.status === 429) {
      return {
        outcomeCategory: "REJECTED_BEFORE_ORDER",
        targetState: "RECOVERABLE_ERROR",
        status: error.status,
        code: error.code,
        message:
          error.detail || "Too many order submission attempts. Please wait briefly and try again.",
        fieldErrors,
        violations: error.violations,
        retryAfterSeconds: error.retryAfterSeconds,
        shouldRefreshCart: false,
        shouldRefreshQuote: false,
      };
    }
  }

  return {
    outcomeCategory: "OUTCOME_UNKNOWN",
    targetState: "OUTCOME_UNKNOWN",
    status: 503,
    code: "ORDER_OUTCOME_UNKNOWN",
    message:
      "We could not verify whether your order was created. Check status safely before submitting again.",
    fieldErrors: {},
    violations: [],
    shouldRefreshCart: false,
    shouldRefreshQuote: false,
  };
}
