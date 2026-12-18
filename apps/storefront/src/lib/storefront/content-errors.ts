import { StorefrontApiError } from "../api/errors";

export type StorefrontContentFailureKind = "NOT_FOUND" | "UNAVAILABLE" | "ERROR";

export interface ClassifiedStorefrontFailure {
  readonly kind: StorefrontContentFailureKind;
  readonly httpStatus: number;
}

export function classifyStorefrontReadError(error: unknown): ClassifiedStorefrontFailure {
  if (error instanceof StorefrontApiError) {
    if (error.code === "TENANCY_NOT_RESOLVED" || error.status === 403) {
      return { kind: "UNAVAILABLE", httpStatus: 404 };
    }
    if (error.status === 404 || error.code === "NOT_FOUND") {
      return { kind: "NOT_FOUND", httpStatus: 404 };
    }
    if (error.status === 400 || error.status === 422) {
      return { kind: "NOT_FOUND", httpStatus: 404 };
    }
    return { kind: "ERROR", httpStatus: error.status >= 500 ? error.status : 502 };
  }
  return { kind: "ERROR", httpStatus: 502 };
}
