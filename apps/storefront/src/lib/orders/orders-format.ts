import type {
  ShopperOrderDetailResponse,
  ShopperOrderPaymentSummaryResponse,
  ShopperShipmentResponse,
} from "@commerceos/api-client";

export type BadgeTone = "neutral" | "success" | "warning" | "danger" | "info";

export function formatOrderStatusBadge(status: ShopperOrderDetailResponse["status"]): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (status) {
    case "PENDING_PAYMENT":
      return { label: "Awaiting payment", tone: "warning" };
    case "CONFIRMED":
      return { label: "Confirmed", tone: "info" };
    case "PROCESSING":
      return { label: "In fulfilment", tone: "info" };
    case "COMPLETED":
      return { label: "Completed", tone: "success" };
    case "CANCELLED":
      return { label: "Cancelled", tone: "danger" };
    case "EXPIRED":
      return { label: "Expired", tone: "neutral" };
    case "RTO_RETURNED":
      return { label: "Returned to origin", tone: "warning" };
    default:
      return { label: String(status ?? "Pending").replaceAll("_", " "), tone: "neutral" };
  }
}

export function formatPaymentStatusBadge(
  paymentStatus: ShopperOrderPaymentSummaryResponse["paymentStatus"],
): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (paymentStatus) {
    case "CAPTURED":
      return { label: "Paid", tone: "success" };
    case "PENDING_PAYMENT":
      return { label: "Payment pending", tone: "warning" };
    case "REFUND_PENDING":
      return { label: "Refund pending", tone: "warning" };
    case "PARTIALLY_REFUNDED":
      return { label: "Partially refunded", tone: "info" };
    case "REFUNDED":
      return { label: "Refunded", tone: "neutral" };
    case "COD_DUE":
      return { label: "Cash due on delivery", tone: "warning" };
    case "COD_COLLECTED":
      return { label: "Cash collected", tone: "success" };
    case "COD_RECONCILED":
      return { label: "COD settled", tone: "success" };
    case "COD_FAILED":
      return { label: "COD collection failed", tone: "danger" };
    case "COD_RETURNED":
      return { label: "COD returned", tone: "warning" };
    default:
      return {
        label: String(paymentStatus ?? "Unavailable").replaceAll("_", " "),
        tone: "neutral",
      };
  }
}

export function formatShipmentStateBadge(state: ShopperShipmentResponse["state"]): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  switch (state) {
    case "DRAFT":
      return { label: "Preparing shipment", tone: "neutral" };
    case "PACKED":
      return { label: "Packed", tone: "info" };
    case "SHIPPED":
      return { label: "In transit", tone: "info" };
    case "DELIVERED":
      return { label: "Delivered", tone: "success" };
    case "DELIVERY_EXCEPTION":
      return { label: "Delivery exception", tone: "danger" };
    case "RTO":
      return { label: "Return to origin initiated", tone: "warning" };
    case "RETURNED_TO_ORIGIN":
      return { label: "Returned to origin", tone: "warning" };
    default:
      return { label: String(state ?? "Pending").replaceAll("_", " "), tone: "neutral" };
  }
}

export function sanitizeExternalHttpsUrl(rawUrl: string | null | undefined): string | null {
  if (!rawUrl || rawUrl.trim().length === 0) {
    return null;
  }
  try {
    const parsed = new URL(rawUrl.trim());
    if (parsed.protocol !== "https:" || parsed.username || parsed.password) {
      return null;
    }
    return parsed.toString();
  } catch {
    return null;
  }
}

export function sanitizeSignedDocumentUrl(
  rawUrl: string | null | undefined,
  allowLoopbackHttp = false,
): string | null {
  if (!rawUrl || rawUrl.trim().length === 0) {
    return null;
  }
  try {
    const parsed = new URL(rawUrl.trim());
    if (parsed.username || parsed.password) {
      return null;
    }
    if (parsed.protocol === "https:") {
      return parsed.toString();
    }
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

export function formatOrderTimestamp(iso: string | null | undefined): string {
  if (!iso) {
    return "—";
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return "—";
  }
  return new Intl.DateTimeFormat("en-IN", {
    day: "2-digit",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    hour12: true,
    timeZone: "Asia/Kolkata",
  }).format(date);
}

export function formatOrderDate(iso: string | null | undefined): string {
  if (!iso) {
    return "—";
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return "—";
  }
  return new Intl.DateTimeFormat("en-IN", {
    day: "2-digit",
    month: "short",
    year: "numeric",
    timeZone: "Asia/Kolkata",
  }).format(date);
}

export function safeMinor(value: number | undefined | null): number {
  return typeof value === "number" && Number.isSafeInteger(value) ? Math.max(0, value) : 0;
}
