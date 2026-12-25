import { formatOrderTimestamp, type BadgeTone } from "../orders/order-format";
import type { PrivacyRequestStatusValue } from "./api/customers-api";

export const CUSTOMER_PAGE_SIZE_OPTIONS = [10, 20, 50, 100] as const;
export const CUSTOMER_SEARCH_MIN_LENGTH = 3;
export const CUSTOMER_SEARCH_MAX_LENGTH = 120;
export const PRIVACY_DECISION_REASON_MAX_LENGTH = 500;

// Mirrors backend CustomerInputPolicy scalar/BiDi control character restrictions.
const DISALLOWED_CONTROL_OR_BIDI_RE = /[\p{Cc}\u202A-\u202E\u2066-\u2069]/u;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export const PRIVACY_REQUEST_STATUS_OPTIONS: readonly {
  readonly value: PrivacyRequestStatusValue;
  readonly label: string;
}[] = [
  { value: "VERIFIED", label: "Verified (ready for review)" },
  { value: "REQUESTED", label: "Requested" },
  { value: "PROCESSING", label: "Processing" },
  { value: "COMPLETED", label: "Completed" },
  { value: "REJECTED", label: "Rejected" },
];

const CUSTOMER_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  ACTIVE: { label: "Active", tone: "success" },
  DISABLED: { label: "Disabled", tone: "warning" },
  ANONYMIZED: { label: "Anonymized", tone: "neutral" },
};

const PRIVACY_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  REQUESTED: { label: "Requested", tone: "neutral" },
  VERIFIED: { label: "Verified", tone: "info" },
  PROCESSING: { label: "Processing", tone: "warning" },
  COMPLETED: { label: "Completed", tone: "success" },
  REJECTED: { label: "Rejected", tone: "danger" },
};

const PRIVACY_TYPE_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  ACCESS: { label: "Access", tone: "info" },
  EXPORT: { label: "Export", tone: "info" },
  CORRECTION: { label: "Correction", tone: "warning" },
  DELETE: { label: "Erasure (Delete)", tone: "danger" },
};

const PRIVACY_DECISION_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  APPROVED: { label: "Approved", tone: "success" },
  FULFILLED: { label: "Fulfilled", tone: "success" },
  REJECTED: { label: "Rejected", tone: "danger" },
  DEFERRED_DOWNSTREAM: { label: "Deferred downstream", tone: "warning" },
};

function fallbackBadgeMeta(raw: string | undefined, emptyLabel = "Unknown") {
  if (!raw) return { label: emptyLabel, tone: "neutral" as const };
  return { label: raw.replaceAll("_", " "), tone: "neutral" as const };
}

export function getCustomerStatusMeta(status: string | undefined) {
  if (!status) return fallbackBadgeMeta(status);
  return CUSTOMER_STATUS_META[status] ?? fallbackBadgeMeta(status);
}

export function getPrivacyStatusMeta(status: string | undefined) {
  if (!status) return fallbackBadgeMeta(status);
  return PRIVACY_STATUS_META[status] ?? fallbackBadgeMeta(status);
}

export function getPrivacyTypeMeta(type: string | undefined) {
  if (!type) return fallbackBadgeMeta(type);
  return PRIVACY_TYPE_META[type] ?? fallbackBadgeMeta(type);
}

export function getPrivacyDecisionMeta(decision: string | undefined) {
  if (!decision) return fallbackBadgeMeta(decision, "Pending");
  return PRIVACY_DECISION_META[decision] ?? fallbackBadgeMeta(decision);
}

export type CustomerSearchValidation =
  | { readonly ok: true; readonly value: string | undefined }
  | { readonly ok: false; readonly message: string };

export function validateCustomerSearchQuery(raw: string): CustomerSearchValidation {
  const trimmed = raw.normalize("NFC").trim();
  if (!trimmed) {
    return { ok: true, value: undefined };
  }
  if (DISALLOWED_CONTROL_OR_BIDI_RE.test(trimmed)) {
    return {
      ok: false,
      message: "Search query contains unsupported control or bidirectional characters.",
    };
  }
  if (trimmed.length < CUSTOMER_SEARCH_MIN_LENGTH) {
    return {
      ok: false,
      message: `Enter at least ${CUSTOMER_SEARCH_MIN_LENGTH} characters (name, exact email, 10-digit phone, or last 4 phone digits) to search.`,
    };
  }
  if (trimmed.length > CUSTOMER_SEARCH_MAX_LENGTH) {
    return {
      ok: false,
      message: `Customer search cannot exceed ${CUSTOMER_SEARCH_MAX_LENGTH} characters.`,
    };
  }
  return { ok: true, value: trimmed };
}

export type PrivacyReasonValidation =
  | { readonly ok: true; readonly value: string | undefined }
  | { readonly ok: false; readonly message: string };

export function validatePrivacyDecisionReason(
  action: "COMPLETE" | "REJECT",
  rawReason: string,
): PrivacyReasonValidation {
  const trimmed = rawReason.normalize("NFC").trim();
  if (DISALLOWED_CONTROL_OR_BIDI_RE.test(trimmed)) {
    return {
      ok: false,
      message: "Decision note contains unsupported control or bidirectional characters.",
    };
  }
  if (action === "REJECT" && !trimmed) {
    return {
      ok: false,
      message:
        "A rejection reason is required so the audit trail records why the request was declined.",
    };
  }
  if (trimmed.length > PRIVACY_DECISION_REASON_MAX_LENGTH) {
    return {
      ok: false,
      message: `Decision reason cannot exceed ${PRIVACY_DECISION_REASON_MAX_LENGTH} characters.`,
    };
  }
  return { ok: true, value: trimmed || undefined };
}

export function isCustomerAnonymized(
  customer: { readonly status?: string; readonly anonymizedAt?: string } | null | undefined,
): boolean {
  return Boolean(customer?.anonymizedAt) || customer?.status === "ANONYMIZED";
}

export function isUuidLike(value: string | undefined): value is string {
  return Boolean(value && UUID_PATTERN.test(value));
}

export function formatCustomerTimestamp(iso: string | null | undefined): string {
  return formatOrderTimestamp(iso);
}

export function formatShortCustomerId(id: string | undefined): string {
  if (!id) return "—";
  return id.length > 10 ? `${id.slice(0, 8)}…` : id;
}

export function formatVerificationMethod(method: string | undefined): string {
  if (!method) return "—";
  if (method === "AUTHENTICATED_SESSION") return "Shopper session";
  if (method === "VERIFIED_EMAIL_OTP") return "Verified email OTP";
  return method.replaceAll("_", " ");
}
