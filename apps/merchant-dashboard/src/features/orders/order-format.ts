import type {
  MerchantOrderDetailResponse,
  MerchantOrderLineView,
  MerchantOrderSummaryView,
  ShipmentResponse,
} from "@commerceos/api-client";
import { formatMinorInr } from "../catalog/validation/catalog-money";
import type { OrderPaymentMethodValue, OrderStatusValue } from "./api/orders-api";

export type BadgeTone = "neutral" | "success" | "warning" | "danger" | "info";

export const ORDER_PAGE_SIZE_OPTIONS = [10, 20, 50, 100] as const;

export const ORDER_STATUS_OPTIONS: readonly {
  readonly value: OrderStatusValue;
  readonly label: string;
}[] = [
  { value: "PENDING_PAYMENT", label: "Pending payment" },
  { value: "CONFIRMED", label: "Confirmed" },
  { value: "PROCESSING", label: "Processing" },
  { value: "COMPLETED", label: "Completed" },
  { value: "CANCELLED", label: "Cancelled" },
  { value: "EXPIRED", label: "Expired" },
  { value: "RTO_RETURNED", label: "RTO returned" },
];

export const PAYMENT_METHOD_OPTIONS: readonly {
  readonly value: OrderPaymentMethodValue;
  readonly label: string;
}[] = [
  { value: "PREPAID", label: "Prepaid" },
  { value: "COD", label: "Cash on delivery" },
];

const ORDER_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  PENDING_PAYMENT: { label: "Pending payment", tone: "warning" },
  CONFIRMED: { label: "Confirmed", tone: "info" },
  PROCESSING: { label: "Processing", tone: "info" },
  COMPLETED: { label: "Completed", tone: "success" },
  CANCELLED: { label: "Cancelled", tone: "danger" },
  EXPIRED: { label: "Expired", tone: "neutral" },
  RTO_RETURNED: { label: "RTO returned", tone: "warning" },
};

const PAYMENT_METHOD_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  PREPAID: { label: "Prepaid", tone: "info" },
  COD: { label: "COD", tone: "neutral" },
};

const PAYMENT_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  PENDING_PROCESSING: { label: "Pending processing", tone: "warning" },
  CONFIRMED_ORDER: { label: "Captured & confirmed", tone: "success" },
  LATE_CAPTURE_RECOVERED: { label: "Late capture recovered", tone: "info" },
  REFUND_REQUIRED: { label: "Refund required", tone: "danger" },
  DUPLICATE_EXCESS_CAPTURE: { label: "Duplicate capture", tone: "danger" },
  IGNORED_NON_CAPTURE: { label: "Non-capture event", tone: "neutral" },
};

const COD_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  DUE: { label: "COD due", tone: "warning" },
  COLLECTED: { label: "Cash collected", tone: "info" },
  RECONCILED: { label: "Reconciled", tone: "success" },
  FAILED: { label: "Collection failed", tone: "danger" },
  RETURNED: { label: "Returned", tone: "neutral" },
};

const SHIPMENT_STATUS_META: Readonly<
  Record<string, { readonly label: string; readonly tone: BadgeTone }>
> = {
  DRAFT: { label: "Draft", tone: "neutral" },
  PACKED: { label: "Packed", tone: "info" },
  SHIPPED: { label: "Dispatched", tone: "info" },
  DELIVERED: { label: "Delivered", tone: "success" },
  DELIVERY_EXCEPTION: { label: "Delivery exception", tone: "warning" },
  RTO: { label: "RTO in progress", tone: "warning" },
  RETURNED_TO_ORIGIN: { label: "Returned to origin", tone: "danger" },
};

const ORDER_SEARCH_PATTERN = /^[A-Za-z0-9-]+$/;
const DATE_INPUT_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

const timestampFormatter = new Intl.DateTimeFormat("en-IN", {
  day: "2-digit",
  month: "short",
  year: "numeric",
  hour: "2-digit",
  minute: "2-digit",
  timeZone: "Asia/Kolkata",
  timeZoneName: "short",
});

export function formatOrderTimestamp(iso: string | null | undefined): string {
  if (!iso) return "—";
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? "—" : timestampFormatter.format(date);
}

export function getOrderStatusMeta(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  if (!status) return { label: "Unknown", tone: "neutral" };
  return ORDER_STATUS_META[status] ?? { label: status.replaceAll("_", " "), tone: "neutral" };
}

export function getPaymentMethodMeta(method: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  if (!method) return { label: "Unknown", tone: "neutral" };
  return PAYMENT_METHOD_META[method] ?? { label: method.replaceAll("_", " "), tone: "neutral" };
}

export function getPaymentStatusMeta(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  if (!status) return { label: "Unknown", tone: "neutral" };
  return PAYMENT_STATUS_META[status] ?? { label: status.replaceAll("_", " "), tone: "neutral" };
}

export function getCodStatusMeta(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  if (!status) return { label: "Unknown", tone: "neutral" };
  return COD_STATUS_META[status] ?? { label: status.replaceAll("_", " "), tone: "neutral" };
}

export function getShipmentStatusMeta(status: string | undefined): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  if (!status) return { label: "Unknown", tone: "neutral" };
  return SHIPMENT_STATUS_META[status] ?? { label: status.replaceAll("_", " "), tone: "neutral" };
}

export function formatOwnershipLabel(
  ownership: MerchantOrderSummaryView["ownershipType"] | string | undefined,
): string {
  if (ownership === "GUEST") return "Guest checkout";
  if (ownership === "ACCOUNT") return "Registered account";
  if (ownership === "ANONYMIZED") return "Anonymized customer";
  if (!ownership) return "—";
  return ownership.replaceAll("_", " ");
}

export function isOrderStatusFilter(raw: string | null): raw is OrderStatusValue {
  return Boolean(raw && ORDER_STATUS_OPTIONS.some((opt) => opt.value === raw));
}

export function isPaymentMethodFilter(raw: string | null): raw is OrderPaymentMethodValue {
  return Boolean(raw && PAYMENT_METHOD_OPTIONS.some((opt) => opt.value === raw));
}

export function validateOrderSearchPrefix(
  raw: string,
):
  | { readonly ok: true; readonly value: string | undefined }
  | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: true, value: undefined };
  }
  if (trimmed.length > 40 || !ORDER_SEARCH_PATTERN.test(trimmed)) {
    return {
      ok: false,
      error: "Order number prefix allows up to 40 letters, digits, or hyphens (-).",
    };
  }
  return { ok: true, value: trimmed };
}

/**
 * Converts YYYY-MM-DD local IST date filter inputs into exact UTC Instant boundaries.
 */
export function buildOrderDateBounds(
  fromDate: string,
  toDate: string,
):
  | { readonly ok: true; readonly from?: string; readonly to?: string }
  | { readonly ok: false; readonly error: string } {
  const cleanFrom = fromDate.trim();
  const cleanTo = toDate.trim();
  if (cleanFrom && !DATE_INPUT_PATTERN.test(cleanFrom)) {
    return { ok: false, error: "Enter a valid start date (YYYY-MM-DD)." };
  }
  if (cleanTo && !DATE_INPUT_PATTERN.test(cleanTo)) {
    return { ok: false, error: "Enter a valid end date (YYYY-MM-DD)." };
  }
  const fromInstant = cleanFrom ? new Date(`${cleanFrom}T00:00:00.000+05:30`) : null;
  const toInstant = cleanTo ? new Date(`${cleanTo}T23:59:59.999+05:30`) : null;
  if (fromInstant && Number.isNaN(fromInstant.getTime())) {
    return { ok: false, error: "Enter a valid start date." };
  }
  if (toInstant && Number.isNaN(toInstant.getTime())) {
    return { ok: false, error: "Enter a valid end date." };
  }
  if (fromInstant && toInstant && fromInstant.getTime() > toInstant.getTime()) {
    return { ok: false, error: "Start date cannot be after end date." };
  }
  return {
    ok: true,
    ...(fromInstant ? { from: fromInstant.toISOString() } : {}),
    ...(toInstant ? { to: toInstant.toISOString() } : {}),
  };
}

export function formatOrderMoney(
  paise: number | undefined | null,
  currency: string | undefined = "INR",
): string {
  if (typeof paise !== "number" || !Number.isSafeInteger(paise)) return "—";
  if (currency && currency !== "INR") return `${paise} (${currency})`;
  return formatMinorInr(paise);
}

export function formatGstRateBps(bps: number | undefined | null): string {
  if (typeof bps !== "number" || !Number.isFinite(bps)) return "—";
  const pct = bps / 100;
  return Number.isInteger(pct) ? `${pct}%` : `${pct.toFixed(2).replace(/\.?0+$/, "")}%`;
}

export function getSafeTrackingHref(rawUrl: string | undefined | null): string | null {
  if (!rawUrl) return null;
  const trimmed = rawUrl.trim();
  if (!trimmed.startsWith("https://")) return null;
  try {
    const parsed = new URL(trimmed);
    return parsed.protocol === "https:" ? parsed.toString() : null;
  } catch {
    return null;
  }
}

export function sanitizeOrderReturnSearch(raw: unknown): string {
  if (typeof raw !== "string" || !raw.startsWith("?")) return "";
  const input = new URLSearchParams(raw);
  const out = new URLSearchParams();
  const q = input.get("q")?.trim();
  if (q && validateOrderSearchPrefix(q).ok) out.set("q", q);
  const status = input.get("status");
  if (isOrderStatusFilter(status)) out.set("status", status);
  const paymentMethod = input.get("paymentMethod");
  if (isPaymentMethodFilter(paymentMethod)) out.set("paymentMethod", paymentMethod);
  const from = input.get("from")?.trim() ?? "";
  const to = input.get("to")?.trim() ?? "";
  if (buildOrderDateBounds(from, to).ok) {
    if (from) out.set("from", from);
    if (to) out.set("to", to);
  }
  const limitRaw = input.get("limit");
  if (limitRaw) {
    const parsed = Number.parseInt(limitRaw, 10);
    if ((ORDER_PAGE_SIZE_OPTIONS as readonly number[]).includes(parsed) && parsed !== 20) {
      out.set("limit", String(parsed));
    }
  }
  const encoded = out.toString();
  return encoded ? `?${encoded}` : "";
}

export function computeRemainingUnshippedQty(item: MerchantOrderLineView): number {
  const ordered = item.orderedQty ?? 0;
  const cancelled = item.cancelledQty ?? 0;
  const allocated = item.allocatedQty ?? 0;
  const shipped = item.shippedQty ?? 0;
  return Math.max(0, Math.min(allocated, ordered - cancelled) - shipped);
}

export function computeCommittedQtyByOrderItem(
  shipments: readonly ShipmentResponse[],
): ReadonlyMap<string, number> {
  const map = new Map<string, number>();
  for (const shipment of shipments) {
    for (const si of shipment.items ?? []) {
      if (!si.orderItemId) continue;
      map.set(si.orderItemId, (map.get(si.orderItemId) ?? 0) + (si.quantity ?? 0));
    }
  }
  return map;
}

export function computeEligibleToShipQty(
  item: MerchantOrderLineView,
  committedByOrderItem: ReadonlyMap<string, number>,
): number {
  const ordered = item.orderedQty ?? 0;
  const cancelled = item.cancelledQty ?? 0;
  const allocated = item.allocatedQty ?? 0;
  const committed = item.itemId ? (committedByOrderItem.get(item.itemId) ?? 0) : 0;
  const alreadyShipped = item.shippedQty ?? 0;
  return Math.max(
    0,
    Math.min(allocated, ordered - cancelled) - Math.max(committed, alreadyShipped),
  );
}

export function calculateCancellableQty(
  item: MerchantOrderLineView,
  orderStatus?: MerchantOrderDetailResponse["status"],
): number {
  const ordered = item.orderedQty ?? 0;
  const cancelled = item.cancelledQty ?? 0;
  if (orderStatus === "PENDING_PAYMENT") {
    return Math.max(0, ordered - cancelled);
  }
  const allocated = item.allocatedQty ?? 0;
  const shipped = item.shippedQty ?? 0;
  return Math.max(0, Math.min(allocated, ordered - cancelled) - shipped);
}

export function validateOptionalHttpsUrl(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  if (!trimmed.startsWith("https://")) {
    return "Tracking URL must start with https://";
  }
  try {
    const parsed = new URL(trimmed);
    return parsed.protocol === "https:" ? null : "Tracking URL must start with https://";
  } catch {
    return "Enter a valid https:// tracking URL.";
  }
}

export function getSafeInvoiceDownloadHref(
  rawUrl: string | undefined | null,
  allowLoopbackHttp = false,
): string | null {
  if (!rawUrl) return null;
  try {
    const parsed = new URL(rawUrl.trim());
    if (parsed.protocol === "https:") return parsed.toString();
    if (
      allowLoopbackHttp &&
      parsed.protocol === "http:" &&
      (parsed.hostname === "127.0.0.1" || parsed.hostname === "localhost")
    ) {
      return parsed.toString();
    }
    return null;
  } catch {
    return null;
  }
}
