import type { ReturnLineView, ReturnResponse } from "@commerceos/api-client";
import {
  formatOrderTimestamp,
  getSafeInvoiceDownloadHref,
  type BadgeTone,
} from "../orders/order-format";

export const RETURN_REASON_MAX_LENGTH = 500;
export const RETURN_PAGE_SIZE_OPTIONS = [10, 20, 50] as const;
export const MAX_RETURN_EVIDENCE_BYTES = 10 * 1024 * 1024;
export const ALLOWED_RETURN_EVIDENCE_TYPES = [
  "image/jpeg",
  "image/png",
  "application/pdf",
] as const;

const DISALLOWED_CONTROL_OR_BIDI_RE = /[\p{Cc}\u202A-\u202E\u2066-\u2069]/u;
const RTO_REFERENCE_RE = /^rto:([0-9a-f-]+):invoice:([0-9a-f-]+)$/i;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export type ReturnStatusValue = NonNullable<ReturnResponse["status"]>;

export const RETURN_STATUS_OPTIONS: readonly {
  readonly value: ReturnStatusValue;
  readonly label: string;
}[] = [
  { value: "REQUESTED", label: "Requested" },
  { value: "APPROVED", label: "Approved" },
  { value: "IN_TRANSIT", label: "In transit" },
  { value: "RECEIVED", label: "Received" },
  { value: "INSPECTED", label: "Inspected" },
  { value: "RESOLUTION_PENDING", label: "Resolution pending" },
  { value: "RESOLVED", label: "Resolved" },
  { value: "REJECTED", label: "Rejected" },
  { value: "WITHDRAWN", label: "Withdrawn" },
];

const CANCELLATION_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  AUTO_APPROVED: { label: "Auto-approved", tone: "info" },
  PENDING_REVIEW: { label: "Pending review", tone: "warning" },
  APPROVED: { label: "Approved", tone: "success" },
  REJECTED: { label: "Rejected", tone: "danger" },
  APPLIED: { label: "Applied", tone: "info" },
  RECOVERY_REQUIRED: { label: "Recovery required", tone: "warning" },
};

const RETURN_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  REQUESTED: { label: "Requested", tone: "warning" },
  APPROVED: { label: "Approved", tone: "info" },
  REJECTED: { label: "Rejected", tone: "danger" },
  IN_TRANSIT: { label: "In transit", tone: "info" },
  RECEIVED: { label: "Received", tone: "info" },
  INSPECTED: { label: "Inspected", tone: "warning" },
  RESOLUTION_PENDING: { label: "Resolution pending", tone: "warning" },
  WITHDRAWN: { label: "Withdrawn", tone: "neutral" },
  RESOLVED: { label: "Resolved", tone: "success" },
};

const EVIDENCE_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  PENDING_SCAN: { label: "Scanning", tone: "warning" },
  APPROVED: { label: "Clean (Approved)", tone: "success" },
  REJECTED: { label: "Rejected", tone: "danger" },
};

function fallbackBadgeMeta(raw: string | undefined, emptyLabel = "Unknown") {
  if (!raw) return { label: emptyLabel, tone: "neutral" as const };
  return { label: raw.replaceAll("_", " "), tone: "neutral" as const };
}

export function getCancellationStatusMeta(status: string | undefined) {
  if (!status) return fallbackBadgeMeta(status);
  return CANCELLATION_STATUS_META[status] ?? fallbackBadgeMeta(status);
}

export function getReturnStatusMeta(status: string | undefined) {
  if (!status) return fallbackBadgeMeta(status);
  return RETURN_STATUS_META[status] ?? fallbackBadgeMeta(status);
}

export function getEvidenceScanStatusMeta(status: string | undefined) {
  if (!status) return fallbackBadgeMeta(status);
  return EVIDENCE_STATUS_META[status] ?? fallbackBadgeMeta(status);
}

export function formatReturnReasonLabel(reason: string | undefined): string {
  if (!reason) return "—";
  if (reason === "CHANGE_OF_MIND") return "Change of mind";
  if (reason === "DEFECTIVE") return "Defective";
  if (reason === "DAMAGED") return "Damaged";
  if (reason === "INCORRECT_ITEM") return "Incorrect item";
  if (reason === "OTHER") return "Other";
  return reason.replaceAll("_", " ");
}

export function formatRequestedResolution(resolution: string | undefined): string {
  if (resolution === "REFUND") return "Refund";
  if (resolution === "EXCHANGE") return "Replacement exchange";
  return resolution ?? "—";
}

export function parseRtoResolutionReference(
  ref: string | undefined,
): { readonly shipmentId: string; readonly invoiceId: string } | null {
  if (!ref) return null;
  const m = RTO_REFERENCE_RE.exec(ref.trim());
  if (!m || !m[1] || !m[2]) return null;
  return { shipmentId: m[1], invoiceId: m[2] };
}

export function isRtoReturn(ret: Pick<ReturnResponse, "resolutionReference">): boolean {
  return Boolean(ret.resolutionReference?.startsWith("rto:"));
}

export function formatEvidenceBytes(bytes: number | undefined): string {
  if (bytes === undefined || !Number.isFinite(bytes) || bytes < 0) return "—";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function isPreviewableImageEvidence(contentType: string | undefined): boolean {
  if (!contentType) return false;
  const clean = contentType.trim().toLowerCase().split(";")[0]?.trim();
  return clean === "image/jpeg" || clean === "image/png";
}

export function validateReturnReason(
  raw: string,
  emptyLabel = "A reason is required for the audit log.",
):
  | { readonly ok: true; readonly value: string }
  | { readonly ok: false; readonly message: string } {
  const trimmed = raw.normalize("NFC").trim();
  if (!trimmed) {
    return { ok: false, message: emptyLabel };
  }
  if (DISALLOWED_CONTROL_OR_BIDI_RE.test(trimmed)) {
    return {
      ok: false,
      message: "Reason contains unsupported control or bidirectional characters.",
    };
  }
  if (trimmed.length > RETURN_REASON_MAX_LENGTH) {
    return {
      ok: false,
      message: `Reason cannot exceed ${RETURN_REASON_MAX_LENGTH} characters.`,
    };
  }
  return { ok: true, value: trimmed };
}

export type ReturnEvidenceValidationResult =
  | {
      readonly ok: true;
      readonly contentType: (typeof ALLOWED_RETURN_EVIDENCE_TYPES)[number];
    }
  | { readonly ok: false; readonly message: string };

export function validateReturnEvidenceFile(file: {
  readonly name: string;
  readonly type: string;
  readonly size: number;
}): ReturnEvidenceValidationResult {
  const lowerName = file.name.trim().toLowerCase();
  const normalizedType = file.type.trim().toLowerCase().split(";")[0]?.trim() ?? "";

  if (
    !ALLOWED_RETURN_EVIDENCE_TYPES.includes(
      normalizedType as (typeof ALLOWED_RETURN_EVIDENCE_TYPES)[number],
    )
  ) {
    return {
      ok: false,
      message:
        "Unsupported file format. Only image/jpeg (.jpg/.jpeg), image/png (.png), and application/pdf (.pdf) are allowed.",
    };
  }
  const extValid =
    normalizedType === "image/jpeg"
      ? lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")
      : normalizedType === "image/png"
        ? lowerName.endsWith(".png")
        : lowerName.endsWith(".pdf");
  if (!extValid) {
    return {
      ok: false,
      message: `File extension does not match MIME type (${normalizedType}).`,
    };
  }
  if (!Number.isFinite(file.size) || file.size < 1) {
    return { ok: false, message: "Selected evidence file is empty." };
  }
  if (file.size > MAX_RETURN_EVIDENCE_BYTES) {
    return { ok: false, message: "Evidence file exceeds the 10 MiB limit." };
  }
  return {
    ok: true,
    contentType: normalizedType as (typeof ALLOWED_RETURN_EVIDENCE_TYPES)[number],
  };
}

export function getSafeEvidenceDownloadHref(
  rawUrl: string | undefined,
  allowInsecureLoopback = false,
): string | null {
  return getSafeInvoiceDownloadHref(rawUrl, allowInsecureLoopback);
}

export function isUuidLike(value: string | undefined): value is string {
  return Boolean(value && UUID_PATTERN.test(value));
}

export function formatReturnTimestamp(iso: string | null | undefined): string {
  return formatOrderTimestamp(iso);
}

export function formatShortId(id: string | undefined): string {
  if (!id) return "—";
  return id.length > 10 ? `${id.slice(0, 8)}…` : id;
}

const EXCHANGE_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  REQUESTED: { label: "Requested", tone: "warning" },
  RESERVED: { label: "Reserved", tone: "info" },
  REPLACEMENT_CREATED: { label: "Replacement created", tone: "success" },
  STOCK_UNAVAILABLE_REFUND_FALLBACK: { label: "Refund fallback pending", tone: "warning" },
  COMPLETED: { label: "Completed", tone: "success" },
  CANCELLED: { label: "Cancelled", tone: "danger" },
};

export function getExchangeStatusMeta(status: string | undefined) {
  if (!status) return fallbackBadgeMeta(status);
  return EXCHANGE_STATUS_META[status] ?? fallbackBadgeMeta(status);
}

export function getRemainingToReceiveQty(item: ReturnLineView): number {
  return Math.max(0, (item.approvedQuantity ?? 0) - (item.receivedQuantity ?? 0));
}

export function getRemainingToInspectQty(item: ReturnLineView): number {
  return Math.max(0, (item.receivedQuantity ?? 0) - (item.inspectedQuantity ?? 0));
}

export function validateInspectionDisposition(input: {
  readonly maxQty: number;
  readonly restockQty: number;
  readonly quarantineQty: number;
  readonly isCustomized: boolean;
  readonly reason: string;
}):
  | { readonly ok: true; readonly reason: string }
  | { readonly ok: false; readonly message: string } {
  if (!Number.isInteger(input.restockQty) || input.restockQty < 0) {
    return { ok: false, message: "Restock quantity must be a non-negative integer." };
  }
  if (!Number.isInteger(input.quarantineQty) || input.quarantineQty < 0) {
    return { ok: false, message: "Quarantine quantity must be a non-negative integer." };
  }
  const total = input.restockQty + input.quarantineQty;
  if (total < 1) {
    return {
      ok: false,
      message: "Enter at least 1 unit across restockable and quarantine dispositions.",
    };
  }
  if (total > input.maxQty) {
    return {
      ok: false,
      message: `Total inspected quantity (${total}) exceeds remaining received units (${input.maxQty}).`,
    };
  }
  if (input.isCustomized && input.restockQty > 0) {
    return {
      ok: false,
      message:
        "Customized items cannot be returned to sellable restock and must be quarantined instead.",
    };
  }
  const reasonCheck = validateReturnReason(
    input.reason,
    "An inspection note is required for the inventory disposition ledger.",
  );
  if (!reasonCheck.ok) {
    return reasonCheck;
  }
  return { ok: true, reason: reasonCheck.value };
}

export function computeExchangeTargetUnitPricePaise(
  variantPricePaise: number | undefined,
  addonPricesPaise: readonly number[],
): number | null {
  if (typeof variantPricePaise !== "number" || !Number.isSafeInteger(variantPricePaise)) {
    return null;
  }
  let total = variantPricePaise;
  for (const p of addonPricesPaise) {
    if (!Number.isSafeInteger(p)) return null;
    total += p;
  }
  return Number.isSafeInteger(total) ? total : null;
}
