import type {
  MerchantRefundDetailResponse,
  OrderRefundSummaryResponse,
} from "@commerceos/api-client";
import { isMerchantApiError } from "../../lib/api/errors";
import type { BadgeTone } from "./order-format";

/** Exact INR 5,000.00 threshold matching backend MerchantRefundService.STEP_UP_THRESHOLD_PAISE. */
export const REFUND_STEP_UP_THRESHOLD_PAISE = 500_000;
export const REFUND_REASON_MAX_LENGTH = 255;
export const REFUND_OFFLINE_REF_MAX_LENGTH = 128;

const DISALLOWED_CONTROL_OR_BIDI_RE = /[\p{Cc}\u202A-\u202E\u2066-\u2069]/u;

export const REFUND_REASON_CODE_OPTIONS = [
  { value: "RETURN_APPROVED", label: "Approved return resolution" },
  { value: "RETURN_FALLBACK", label: "Exchange fallback (stock unavailable)" },
  { value: "ORDER_CANCELLED", label: "Approved order cancellation" },
  { value: "DAMAGED_GOODS", label: "Damaged goods" },
  { value: "DEFECTIVE_ITEM", label: "Defective item" },
  { value: "SERVICE_ADJUSTMENT", label: "Service / goodwill adjustment" },
  { value: "OTHER", label: "Other (audit note required)" },
] as const;

export const COD_REFUND_CHANNELS: readonly {
  readonly value: "BANK_TRANSFER" | "UPI_PAYOUT";
  readonly label: string;
}[] = [
  { value: "BANK_TRANSFER", label: "Bank transfer (NEFT / IMPS / RTGS)" },
  { value: "UPI_PAYOUT", label: "UPI payout" },
];

const REFUND_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  REQUESTED: { label: "Requested", tone: "warning" },
  SUBMITTED: { label: "Processing", tone: "info" },
  SUCCEEDED: { label: "Succeeded", tone: "success" },
  FAILED: { label: "Failed", tone: "danger" },
};

const REFUND_UNCERTAINTY_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  TIMEOUT_AMBIGUOUS: { label: "Timeout — outcome uncertain", tone: "warning" },
  AMBIGUOUS_MULTIPLE_MATCHES: { label: "Multiple matches — review", tone: "danger" },
  LOCAL_PERSIST_FAILED: { label: "Reconcile required", tone: "danger" },
  RECONCILIATION_FAILED: { label: "Reconciliation failed", tone: "danger" },
  CONFLICTING_TERMINAL_STATE: { label: "Conflicting terminal state", tone: "danger" },
};

export function getRefundStatusMeta(status: MerchantRefundDetailResponse["status"]) {
  if (!status) return { label: "Unknown", tone: "neutral" as const };
  return REFUND_STATUS_META[status] ?? { label: status, tone: "neutral" as const };
}

export function getRefundUncertaintyMeta(
  uncertainty: MerchantRefundDetailResponse["outcomeUncertainty"],
) {
  if (!uncertainty || uncertainty === "NONE") return null;
  return (
    REFUND_UNCERTAINTY_META[uncertainty] ?? {
      label: uncertainty.replaceAll("_", " "),
      tone: "warning" as const,
    }
  );
}

export function getRefundChannelLabel(
  channel: MerchantRefundDetailResponse["refundChannel"],
): string {
  if (channel === "GATEWAY") return "Online gateway (Razorpay)";
  if (channel === "BANK_TRANSFER") return "Offline bank transfer";
  if (channel === "UPI_PAYOUT") return "Offline UPI payout";
  return channel ? String(channel).replaceAll("_", " ") : "—";
}

export function getRefundSourceLabel(
  source: MerchantRefundDetailResponse["refundSourceType"],
): string {
  if (source === "RETURN_OBLIGATION") return "Return obligation";
  if (source === "RETURN_FALLBACK") return "Exchange fallback";
  if (source === "CANCELLATION_REQUEST") return "Cancellation request";
  if (source === "SYSTEM_CANCELLATION") return "System cancellation recovery";
  if (source === "SYSTEM_LATE_CAPTURE") return "Late capture recovery";
  if (source === "EXTERNAL_PROVIDER") return "External provider";
  if (source === "MERCHANT_MANUAL") return "Merchant adjustment";
  return source ? String(source).replaceAll("_", " ") : "—";
}

export function computeSucceededRefundedPaise(
  summary: Pick<OrderRefundSummaryResponse, "refunds"> | undefined,
): number {
  let total = 0;
  for (const r of summary?.refunds ?? []) {
    if (r.status === "SUCCEEDED" && typeof r.amountPaise === "number") {
      if (Number.isSafeInteger(r.amountPaise) && Number.isSafeInteger(total + r.amountPaise)) {
        total += r.amountPaise;
      }
    }
  }
  return total;
}

export function computePendingCommittedPaise(
  summary: Pick<OrderRefundSummaryResponse, "refunds"> | undefined,
): number {
  let total = 0;
  for (const r of summary?.refunds ?? []) {
    if (
      (r.status === "REQUESTED" || r.status === "SUBMITTED") &&
      typeof r.amountPaise === "number"
    ) {
      if (Number.isSafeInteger(r.amountPaise) && Number.isSafeInteger(total + r.amountPaise)) {
        total += r.amountPaise;
      }
    }
  }
  return total;
}

export function safeAddPaise(values: readonly number[]): number | null {
  let sum = 0;
  for (const v of values) {
    if (!Number.isSafeInteger(v) || v < 0) return null;
    const next = sum + v;
    if (!Number.isSafeInteger(next)) return null;
    sum = next;
  }
  return sum;
}

export function validateRefundReasonText(
  raw: string,
): { readonly ok: true; readonly value: string } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.normalize("NFC").trim();
  if (!trimmed) {
    return { ok: false, error: "Enter a clear refund reason for the financial audit log." };
  }
  if (DISALLOWED_CONTROL_OR_BIDI_RE.test(trimmed)) {
    return {
      ok: false,
      error: "Reason contains unsupported control or bidirectional characters.",
    };
  }
  if (trimmed.length > REFUND_REASON_MAX_LENGTH) {
    return {
      ok: false,
      error: `Reason must be at most ${REFUND_REASON_MAX_LENGTH} characters.`,
    };
  }
  return { ok: true, value: trimmed };
}

export function validateOfflinePayoutRef(
  raw: string,
  required: boolean,
): { readonly ok: true; readonly value?: string } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.normalize("NFC").trim();
  if (!trimmed) {
    return required
      ? {
          ok: false,
          error:
            "Enter the bank UTR, IMPS reference, or UPI transaction reference for this COD refund.",
        }
      : { ok: true };
  }
  if (DISALLOWED_CONTROL_OR_BIDI_RE.test(trimmed)) {
    return { ok: false, error: "Payout reference contains unsupported control characters." };
  }
  if (trimmed.length > REFUND_OFFLINE_REF_MAX_LENGTH) {
    return {
      ok: false,
      error: `Payout reference must be at most ${REFUND_OFFLINE_REF_MAX_LENGTH} characters.`,
    };
  }
  return { ok: true, value: trimmed };
}

export function isUncertainRefundFailure(error: unknown): boolean {
  return (
    !isMerchantApiError(error) ||
    error.kind === "NETWORK" ||
    error.kind === "ABORTED" ||
    error.status >= 500
  );
}

export function makeRefundIdempotencyKey(prefix: string): string {
  return typeof crypto.randomUUID === "function"
    ? `${prefix}-${crypto.randomUUID()}`
    : `${prefix}-${Date.now()}`;
}

export function canExecutePendingGatewayRefund(refund: MerchantRefundDetailResponse): boolean {
  return (
    refund.refundChannel === "GATEWAY" &&
    refund.status === "REQUESTED" &&
    refund.executionStage === "PENDING_CLAIM" &&
    (!refund.outcomeUncertainty || refund.outcomeUncertainty === "NONE")
  );
}

export function canReconcileRefundCreditNotes(refund: MerchantRefundDetailResponse): boolean {
  return (
    refund.status === "SUCCEEDED" &&
    (!refund.outcomeUncertainty || refund.outcomeUncertainty === "NONE")
  );
}
