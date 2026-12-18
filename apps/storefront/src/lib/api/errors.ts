import type { ProblemDetails, ProblemViolation } from "@commerceos/api-client";

export interface SafeProblemSummary {
  readonly status: number;
  readonly code: string;
  readonly title: string;
  readonly detail: string;
  readonly traceId?: string;
  readonly violations: readonly ProblemViolation[];
  readonly retryable: boolean;
}

export class StorefrontApiError extends Error {
  public readonly status: number;
  public readonly code: string;
  public readonly title: string;
  public readonly detail: string;
  public readonly traceId?: string;
  public readonly violations: readonly ProblemViolation[];
  public readonly retryable: boolean;

  constructor(summary: SafeProblemSummary) {
    super(summary.detail || summary.title || `Storefront API error (${summary.status})`);
    this.name = "StorefrontApiError";
    this.status = summary.status;
    this.code = summary.code;
    this.title = summary.title;
    this.detail = summary.detail;
    this.traceId = summary.traceId;
    this.violations = summary.violations;
    this.retryable = summary.retryable;
  }

  public toSafeSummary(): SafeProblemSummary {
    return {
      status: this.status,
      code: this.code,
      title: this.title,
      detail: this.detail,
      ...(this.traceId ? { traceId: this.traceId } : {}),
      violations: this.violations,
      retryable: this.retryable,
    };
  }
}

export function isRetryableHttpStatus(status: number): boolean {
  return status === 408 || status === 429 || status === 502 || status === 503 || status === 504;
}

export function normalizeProblemDetails(status: number, payload: unknown): StorefrontApiError {
  if (payload && typeof payload === "object") {
    const candidate = payload as Partial<ProblemDetails>;
    const normalizedStatus = typeof candidate.status === "number" ? candidate.status : status;
    const code =
      typeof candidate.code === "string" && candidate.code.trim().length > 0
        ? candidate.code.trim()
        : `HTTP_${normalizedStatus}`;
    const title =
      typeof candidate.title === "string" && candidate.title.trim().length > 0
        ? candidate.title.trim()
        : "Request failed";
    const detail =
      typeof candidate.detail === "string" && candidate.detail.trim().length > 0
        ? candidate.detail.trim()
        : "The request could not be completed.";
    const traceId =
      typeof candidate.traceId === "string" && candidate.traceId.trim().length > 0
        ? candidate.traceId.trim()
        : undefined;
    const violations = Array.isArray(candidate.violations)
      ? candidate.violations.filter(
          (v): v is ProblemViolation =>
            Boolean(v) &&
            typeof v === "object" &&
            typeof (v as ProblemViolation).pointer === "string" &&
            typeof (v as ProblemViolation).message === "string",
        )
      : [];

    return new StorefrontApiError({
      status: normalizedStatus,
      code,
      title,
      detail,
      traceId,
      violations,
      retryable: isRetryableHttpStatus(normalizedStatus),
    });
  }

  return new StorefrontApiError({
    status,
    code: `HTTP_${status}`,
    title: "Request failed",
    detail: "The storefront service could not complete this request.",
    violations: [],
    retryable: isRetryableHttpStatus(status),
  });
}
