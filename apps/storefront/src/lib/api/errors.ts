import type { ProblemDetails, ProblemViolation } from "@commerceos/api-client";

export type StorefrontErrorCategory =
  | "BAD_REQUEST"
  | "UNAUTHENTICATED"
  | "FORBIDDEN"
  | "NOT_FOUND"
  | "CONFLICT"
  | "VALIDATION"
  | "RATE_LIMITED"
  | "SERVER_ERROR"
  | "NETWORK"
  | "TIMEOUT"
  | "ABORTED"
  | "MALFORMED_RESPONSE";

export interface SafeProblemSummary {
  readonly status: number;
  readonly category: StorefrontErrorCategory;
  readonly code: string;
  readonly title: string;
  readonly detail: string;
  readonly traceId?: string;
  readonly retryAfterSeconds?: number;
  readonly violations: readonly ProblemViolation[];
  readonly retryable: boolean;
}

const SENSITIVE_DIAGNOSTIC_PATTERN =
  /(?:jdbc:|postgresql:|select\s+.+\s+from|stacktrace|at\s+com\.commerceos\.|bearer\s+[a-z0-9._-]+|x-internal-tenant-|STOREFRONT_HOST|127\.0\.0\.1:\d+|localhost:\d+)/i;

export function redactSensitiveDiagnostic(raw: string | undefined, fallback: string): string {
  if (!raw || raw.trim().length === 0) {
    return fallback;
  }
  const trimmed = raw.trim();
  if (SENSITIVE_DIAGNOSTIC_PATTERN.test(trimmed) || trimmed.length > 300) {
    return fallback;
  }
  return trimmed;
}

export function classifyHttpStatus(status: number): StorefrontErrorCategory {
  if (status === 400) return "BAD_REQUEST";
  if (status === 401) return "UNAUTHENTICATED";
  if (status === 403) return "FORBIDDEN";
  if (status === 404) return "NOT_FOUND";
  if (status === 409) return "CONFLICT";
  if (status === 422) return "VALIDATION";
  if (status === 429) return "RATE_LIMITED";
  if (status >= 500) return "SERVER_ERROR";
  return "BAD_REQUEST";
}

export class StorefrontApiError extends Error {
  public readonly status: number;
  public readonly category: StorefrontErrorCategory;
  public readonly code: string;
  public readonly title: string;
  public readonly detail: string;
  public readonly traceId?: string;
  public readonly retryAfterSeconds?: number;
  public readonly violations: readonly ProblemViolation[];
  public readonly retryable: boolean;

  constructor(
    summary: Omit<SafeProblemSummary, "category"> & { category?: StorefrontErrorCategory },
  ) {
    super(summary.detail || summary.title || `Storefront API error (${summary.status})`);
    this.name = "StorefrontApiError";
    this.status = summary.status;
    this.category = summary.category ?? classifyHttpStatus(summary.status);
    this.code = summary.code;
    this.title = summary.title;
    this.detail = summary.detail;
    this.traceId = summary.traceId;
    this.retryAfterSeconds = summary.retryAfterSeconds;
    this.violations = summary.violations;
    this.retryable = summary.retryable;
  }

  public toSafeSummary(): SafeProblemSummary {
    return {
      status: this.status,
      category: this.category,
      code: this.code,
      title: this.title,
      detail: this.detail,
      ...(this.traceId ? { traceId: this.traceId } : {}),
      ...(this.retryAfterSeconds !== undefined
        ? { retryAfterSeconds: this.retryAfterSeconds }
        : {}),
      violations: this.violations,
      retryable: this.retryable,
    };
  }
}

export function isJsonMediaType(contentType: string | null | undefined): boolean {
  if (!contentType) {
    return false;
  }
  const mime = contentType.split(";")[0]?.trim().toLowerCase() ?? "";
  return (
    mime === "application/json" || mime === "application/problem+json" || mime.endsWith("+json")
  );
}

export function isRetryableHttpStatus(status: number): boolean {
  return status === 408 || status === 429 || status === 502 || status === 503 || status === 504;
}

export function parseRetryAfterSeconds(headers?: Headers | null): number | undefined {
  const raw = headers?.get("retry-after")?.trim();
  if (!raw) {
    return undefined;
  }
  if (/^[0-9]+$/.test(raw)) {
    const val = Number.parseInt(raw, 10);
    return Number.isFinite(val) && val >= 0 ? Math.min(val, 3600) : undefined;
  }
  return undefined;
}

export function normalizeProblemDetails(
  status: number,
  payload: unknown,
  headers?: Headers | null,
): StorefrontApiError {
  const retryAfterSeconds = parseRetryAfterSeconds(headers);
  const category = classifyHttpStatus(status);
  const safeFallbackDetail =
    status >= 500
      ? "The storefront service encountered an unexpected error. Please try again shortly."
      : "The request could not be completed.";

  if (payload && typeof payload === "object") {
    const candidate = payload as Partial<ProblemDetails>;
    const normalizedStatus = typeof candidate.status === "number" ? candidate.status : status;
    const code =
      typeof candidate.code === "string" && candidate.code.trim().length > 0
        ? candidate.code.trim()
        : `HTTP_${normalizedStatus}`;
    const title = redactSensitiveDiagnostic(
      typeof candidate.title === "string" ? candidate.title : undefined,
      "Request failed",
    );
    const detail = redactSensitiveDiagnostic(
      typeof candidate.detail === "string" ? candidate.detail : undefined,
      safeFallbackDetail,
    );
    const traceId =
      typeof candidate.traceId === "string" && candidate.traceId.trim().length > 0
        ? candidate.traceId.trim()
        : undefined;
    const violations = Array.isArray(candidate.violations)
      ? candidate.violations
          .filter(
            (v): v is ProblemViolation =>
              Boolean(v) &&
              typeof v === "object" &&
              typeof (v as ProblemViolation).pointer === "string" &&
              typeof (v as ProblemViolation).message === "string",
          )
          .map((v) => ({
            pointer: v.pointer,
            message: redactSensitiveDiagnostic(v.message, "Invalid field value."),
          }))
      : [];

    return new StorefrontApiError({
      status: normalizedStatus,
      category: classifyHttpStatus(normalizedStatus),
      code,
      title,
      detail,
      traceId,
      retryAfterSeconds,
      violations,
      retryable: isRetryableHttpStatus(normalizedStatus),
    });
  }

  return new StorefrontApiError({
    status,
    category,
    code: `HTTP_${status}`,
    title: "Request failed",
    detail: safeFallbackDetail,
    retryAfterSeconds,
    violations: [],
    retryable: isRetryableHttpStatus(status),
  });
}

export function normalizeTransportFailure(error: unknown): StorefrontApiError {
  if (error instanceof StorefrontApiError) {
    return error;
  }
  if (error instanceof DOMException && error.name === "AbortError") {
    return new StorefrontApiError({
      status: 504,
      category: "TIMEOUT",
      code: "REQUEST_TIMEOUT",
      title: "Request timed out",
      detail: "The storefront service did not respond in time. Please try again.",
      violations: [],
      retryable: true,
    });
  }
  if (error instanceof Error && error.name === "AbortError") {
    return new StorefrontApiError({
      status: 499,
      category: "ABORTED",
      code: "REQUEST_ABORTED",
      title: "Request cancelled",
      detail: "The request was cancelled before completion.",
      violations: [],
      retryable: false,
    });
  }
  return new StorefrontApiError({
    status: 503,
    category: "NETWORK",
    code: "NETWORK_UNAVAILABLE",
    title: "Network unavailable",
    detail: "Unable to reach the storefront service right now.",
    violations: [],
    retryable: true,
  });
}

export function createMalformedResponseError(): StorefrontApiError {
  return new StorefrontApiError({
    status: 502,
    category: "MALFORMED_RESPONSE",
    code: "MALFORMED_RESPONSE",
    title: "Unexpected response",
    detail: "The storefront service returned an unexpected response.",
    violations: [],
    retryable: true,
  });
}
