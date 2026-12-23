import type { ProblemDetails, ProblemViolation } from "@commerceos/api-client";

export type MerchantErrorKind =
  | "VALIDATION"
  | "UNAUTHENTICATED"
  | "INVALID_CREDENTIALS"
  | "INVALID_MFA_CODE"
  | "EMAIL_VERIFICATION_REQUIRED"
  | "MFA_ENROLL_REQUIRED"
  | "MFA_VERIFICATION_REQUIRED"
  | "MFA_STEP_UP_REQUIRED"
  | "CSRF_INVALID"
  | "AUDIENCE_MISMATCH"
  | "TENANT_CONTEXT_INVALID"
  | "TENANT_SUSPENDED"
  | "MEMBERSHIP_REQUIRED"
  | "FORBIDDEN"
  | "NOT_FOUND"
  | "CONFLICT"
  | "PRECONDITION_FAILED"
  | "RATE_LIMITED"
  | "SERVICE_UNAVAILABLE"
  | "SERVER_ERROR"
  | "NETWORK"
  | "ABORTED"
  | "UNKNOWN";

export interface MerchantErrorInit {
  readonly kind: MerchantErrorKind;
  readonly status: number;
  readonly code: string;
  readonly title: string;
  readonly detail: string;
  readonly traceId?: string;
  readonly violations?: readonly ProblemViolation[];
  readonly retryAfterSeconds?: number | null;
  readonly retryable?: boolean;
}

const SAFE_FALLBACK_MESSAGE = "Unable to complete this request right now. Please try again.";

export function parseRetryAfterSeconds(rawHeader: string | null | undefined): number | null {
  if (!rawHeader) {
    return null;
  }
  const trimmed = rawHeader.trim();
  if (/^[0-9]+$/.test(trimmed)) {
    const secs = Number.parseInt(trimmed, 10);
    return Number.isSafeInteger(secs) && secs >= 0 ? Math.min(secs, 3600) : null;
  }
  const parsedDate = Date.parse(trimmed);
  if (Number.isNaN(parsedDate)) {
    return null;
  }
  const diffSecs = Math.ceil((parsedDate - Date.now()) / 1000);
  return Math.min(Math.max(0, diffSecs), 3600);
}

export function classifyMerchantErrorKind(status: number, code: string): MerchantErrorKind {
  switch (code) {
    case "INVALID_CREDENTIALS":
      return "INVALID_CREDENTIALS";
    case "INVALID_MFA_CODE":
      return "INVALID_MFA_CODE";
    case "EMAIL_VERIFICATION_REQUIRED":
      return "EMAIL_VERIFICATION_REQUIRED";
    case "MFA_ENROLL_REQUIRED":
      return "MFA_ENROLL_REQUIRED";
    case "MFA_VERIFICATION_REQUIRED":
      return "MFA_VERIFICATION_REQUIRED";
    case "MFA_STEP_UP_REQUIRED":
      return "MFA_STEP_UP_REQUIRED";
    case "CSRF_INVALID":
      return "CSRF_INVALID";
    case "AUDIENCE_MISMATCH":
      return "AUDIENCE_MISMATCH";
    case "TENANT_SUSPENDED":
      return "TENANT_SUSPENDED";
    case "TENANT_SELECTION_REQUIRED":
    case "INVALID_TENANT_SELECTION":
    case "TENANCY_NOT_RESOLVED":
      return "TENANT_CONTEXT_INVALID";
    case "MEMBERSHIP_REQUIRED":
      return "MEMBERSHIP_REQUIRED";
    case "VALIDATION_FAILED":
    case "BAD_REQUEST":
    case "MALFORMED_REQUEST":
    case "INVALID_OR_EXPIRED_TOKEN":
      return "VALIDATION";
    case "AUTHENTICATION_REQUIRED":
      return "UNAUTHENTICATED";
    case "FORBIDDEN":
    case "ORIGIN_REJECTED":
      return "FORBIDDEN";
    case "NOT_FOUND":
      return "NOT_FOUND";
    case "PRECONDITION_FAILED":
      return "PRECONDITION_FAILED";
    case "CONFLICT":
    case "IDEMPOTENCY_CONFLICT":
    case "INVALID_TRANSITION":
    case "LAST_OWNER_CONFLICT":
    case "MFA_ALREADY_ENROLLED":
      return "CONFLICT";
    case "RATE_LIMIT_EXCEEDED":
      return "RATE_LIMITED";
    case "AUTH_INFRASTRUCTURE_UNAVAILABLE":
    case "PROVIDER_UNAVAILABLE":
    case "SHIPPING_PROVIDER_UNAVAILABLE":
    case "MEDIA_STORAGE_UNAVAILABLE":
      return "SERVICE_UNAVAILABLE";
    default:
      break;
  }

  if (status === 401) return "UNAUTHENTICATED";
  if (status === 403) return "FORBIDDEN";
  if (status === 404) return "NOT_FOUND";
  if (status === 409) return "CONFLICT";
  if (status === 412) return "PRECONDITION_FAILED";
  if (status === 422 || status === 400) return "VALIDATION";
  if (status === 429) return "RATE_LIMITED";
  if (status === 503 || status === 502 || status === 504) return "SERVICE_UNAVAILABLE";
  if (status >= 500) return "SERVER_ERROR";
  return "UNKNOWN";
}

function sanitizeSafeDetail(raw: string | undefined, fallback: string): string {
  if (!raw) {
    return fallback;
  }
  const trimmed = raw.trim();
  if (
    trimmed.length === 0 ||
    trimmed.length > 320 ||
    /sql|syntax error|stacktrace|exception:|at com\.|jdbc:|password\s*=|passwordhash|secret\s*=|api[_-]?key|key_[a-z0-9]/i.test(
      trimmed,
    )
  ) {
    return fallback;
  }
  return trimmed;
}

export class MerchantApiError extends Error {
  readonly kind: MerchantErrorKind;
  readonly status: number;
  readonly code: string;
  readonly title: string;
  readonly detail: string;
  readonly traceId: string;
  readonly violations: readonly ProblemViolation[];
  readonly retryAfterSeconds: number | null;
  readonly retryable: boolean;

  constructor(init: MerchantErrorInit) {
    super(init.detail || init.title || SAFE_FALLBACK_MESSAGE);
    this.name = "MerchantApiError";
    this.kind = init.kind;
    this.status = init.status;
    this.code = init.code;
    this.title = init.title;
    this.detail = init.detail;
    this.traceId = init.traceId ?? "";
    this.violations = init.violations ?? [];
    this.retryAfterSeconds = init.retryAfterSeconds ?? null;
    this.retryable =
      init.retryable ??
      (init.kind === "NETWORK" ||
        init.kind === "SERVICE_UNAVAILABLE" ||
        init.kind === "RATE_LIMITED");
  }

  get fieldErrors(): Readonly<Record<string, string>> {
    const out: Record<string, string> = {};
    for (const v of this.violations) {
      const pointer = v.pointer?.replace(/^\//, "").trim();
      if (pointer && v.message && !(pointer in out)) {
        out[pointer] = sanitizeSafeDetail(v.message, "Invalid value.");
      }
    }
    return out;
  }
}

export function normalizeMerchantProblemResponse(
  status: number,
  body: unknown,
  retryAfterHeader?: string | null,
): MerchantApiError {
  const retryAfterSeconds = parseRetryAfterSeconds(retryAfterHeader);
  const candidate = (body && typeof body === "object" ? body : {}) as Partial<ProblemDetails>;
  const code =
    typeof candidate.code === "string" && candidate.code.trim().length > 0
      ? candidate.code.trim().toUpperCase()
      : status >= 500
        ? "INTERNAL_ERROR"
        : "REQUEST_FAILED";
  const kind = classifyMerchantErrorKind(status, code);
  const title = sanitizeSafeDetail(
    typeof candidate.title === "string" ? candidate.title : undefined,
    status >= 500 ? "Service error" : "Request could not be completed",
  );
  const detail = sanitizeSafeDetail(
    typeof candidate.detail === "string" ? candidate.detail : undefined,
    kind === "RATE_LIMITED"
      ? "Too many attempts. Please wait before trying again."
      : kind === "SERVICE_UNAVAILABLE"
        ? "The service is temporarily unavailable. Please try again shortly."
        : kind === "UNAUTHENTICATED"
          ? "Please sign in to continue."
          : SAFE_FALLBACK_MESSAGE,
  );
  const rawViolations = Array.isArray(candidate.violations) ? candidate.violations : [];
  const violations: ProblemViolation[] = rawViolations
    .filter(
      (v): v is ProblemViolation =>
        Boolean(v) && typeof v === "object" && typeof v.message === "string",
    )
    .map((v) => ({
      pointer: typeof v.pointer === "string" ? v.pointer : "",
      message: sanitizeSafeDetail(v.message, "Invalid value."),
    }));
  const traceId = typeof candidate.traceId === "string" ? candidate.traceId.trim() : "";

  return new MerchantApiError({
    kind,
    status,
    code,
    title,
    detail,
    traceId,
    violations,
    retryAfterSeconds,
  });
}

export function normalizeMerchantTransportError(error: unknown): MerchantApiError {
  if (error instanceof MerchantApiError) {
    return error;
  }
  if (error instanceof DOMException && error.name === "AbortError") {
    return new MerchantApiError({
      kind: "ABORTED",
      status: 0,
      code: "REQUEST_ABORTED",
      title: "Request cancelled",
      detail: "The request was cancelled.",
      retryable: false,
    });
  }
  if (error instanceof Error && error.name === "AbortError") {
    return new MerchantApiError({
      kind: "ABORTED",
      status: 0,
      code: "REQUEST_ABORTED",
      title: "Request cancelled",
      detail: "The request was cancelled.",
      retryable: false,
    });
  }
  return new MerchantApiError({
    kind: "NETWORK",
    status: 0,
    code: "NETWORK_ERROR",
    title: "Network error",
    detail: "Unable to reach the server. Check your connection and try again.",
    retryable: true,
  });
}

export function isMerchantApiError(error: unknown): error is MerchantApiError {
  return error instanceof MerchantApiError;
}

export function getMerchantErrorMessage(error: unknown): string {
  if (error instanceof MerchantApiError) {
    return error.detail || error.title || SAFE_FALLBACK_MESSAGE;
  }
  return SAFE_FALLBACK_MESSAGE;
}
