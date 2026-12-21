import type { ProblemViolation } from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";

export type CartErrorKind =
  | "EXPIRED_SESSION"
  | "VERSION_CONFLICT"
  | "STOCK_UNAVAILABLE"
  | "VALIDATION_FAILED"
  | "NOT_FOUND"
  | "CSRF_INVALID"
  | "RATE_LIMITED"
  | "AMBIGUOUS_NETWORK"
  | "FORBIDDEN"
  | "UNKNOWN";

export interface CartErrorSummary {
  readonly kind: CartErrorKind;
  readonly status: number;
  readonly code: string;
  readonly message: string;
  readonly violations: readonly ProblemViolation[];
  readonly retryAfterSeconds?: number;
  readonly recoverableByRefresh: boolean;
}

export function classifyCartError(error: unknown): CartErrorSummary {
  if (error instanceof StorefrontApiError) {
    if (error.status === 401 || error.code === "AUTHENTICATION_REQUIRED") {
      return {
        kind: "EXPIRED_SESSION",
        status: error.status,
        code: error.code,
        message: "Your shopping bag session has expired. Refreshing your bag.",
        violations: error.violations,
        recoverableByRefresh: true,
      };
    }

    if (error.status === 412 || error.code === "PRECONDITION_FAILED") {
      return {
        kind: "VERSION_CONFLICT",
        status: error.status,
        code: error.code,
        message: "Your shopping bag changed in another request. We refreshed the latest bag state.",
        violations: error.violations,
        recoverableByRefresh: true,
      };
    }

    if (
      error.code === "STOCK_UNAVAILABLE" ||
      (error.status === 409 && /stock/i.test(error.detail))
    ) {
      return {
        kind: "STOCK_UNAVAILABLE",
        status: error.status,
        code: error.code,
        message: error.detail || "Requested quantity exceeds currently available inventory.",
        violations: error.violations,
        recoverableByRefresh: false,
      };
    }

    if (error.status === 422 || error.category === "VALIDATION") {
      return {
        kind: "VALIDATION_FAILED",
        status: error.status,
        code: error.code,
        message: error.detail || "The selected item configuration could not be validated.",
        violations: error.violations,
        recoverableByRefresh: false,
      };
    }

    if (error.status === 404) {
      return {
        kind: "NOT_FOUND",
        status: error.status,
        code: error.code,
        message: error.detail || "That item is no longer in your shopping bag.",
        violations: error.violations,
        recoverableByRefresh: true,
      };
    }

    if (error.status === 403 && error.code === "CSRF_INVALID") {
      return {
        kind: "CSRF_INVALID",
        status: error.status,
        code: error.code,
        message: "Security token expired. Please try your action again.",
        violations: error.violations,
        recoverableByRefresh: true,
      };
    }

    if (error.status === 403) {
      return {
        kind: "FORBIDDEN",
        status: error.status,
        code: error.code,
        message: error.detail || "This shopping bag action is not permitted.",
        violations: error.violations,
        recoverableByRefresh: false,
      };
    }

    if (error.status === 429) {
      return {
        kind: "RATE_LIMITED",
        status: error.status,
        code: error.code,
        message: error.detail || "Too many bag requests right now. Please wait a moment.",
        violations: error.violations,
        retryAfterSeconds: error.retryAfterSeconds,
        recoverableByRefresh: false,
      };
    }

    if (
      error.category === "NETWORK" ||
      error.category === "TIMEOUT" ||
      error.category === "MALFORMED_RESPONSE" ||
      error.status >= 500
    ) {
      return {
        kind: "AMBIGUOUS_NETWORK",
        status: error.status,
        code: error.code,
        message:
          "We could not confirm whether your bag updated due to a connection interruption. Reconciling bag state.",
        violations: error.violations,
        recoverableByRefresh: true,
      };
    }

    return {
      kind: "UNKNOWN",
      status: error.status,
      code: error.code,
      message: error.detail || "Unable to update your shopping bag.",
      violations: error.violations,
      recoverableByRefresh: false,
    };
  }

  return {
    kind: "UNKNOWN",
    status: 500,
    code: "CART_ERROR",
    message: error instanceof Error ? error.message : "Unable to update your shopping bag.",
    violations: [],
    recoverableByRefresh: false,
  };
}
