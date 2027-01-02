import type { QuotaUsageMetricView } from "@commerceos/api-client";
import { getSafeExportDownloadHref } from "../exports/exports-format";
import { formatIstTimestamp } from "../staff/validation/staff-validation";

export type BillingBadgeTone = "success" | "warning" | "danger" | "info" | "neutral";

export interface BillingStatusMeta {
  readonly label: string;
  readonly tone: BillingBadgeTone;
}

const INR_WHOLE_FORMATTER = new Intl.NumberFormat("en-IN", {
  maximumFractionDigits: 0,
});

/**
 * Formats integer minor currency units (paise) into INR display text without floating-point drift.
 */
export function formatInrPaise(amountPaise: number | null | undefined, currency = "INR"): string {
  if (typeof amountPaise !== "number" || !Number.isSafeInteger(amountPaise) || amountPaise < 0) {
    return "—";
  }
  const rupees = Math.floor(amountPaise / 100);
  const paise = amountPaise % 100;
  const symbol = currency.toUpperCase() === "INR" ? "₹" : `${currency.toUpperCase()} `;
  return `${symbol}${INR_WHOLE_FORMATTER.format(rupees)}.${String(paise).padStart(2, "0")}`;
}

export function formatBillingTimestamp(iso?: string | null): string {
  return formatIstTimestamp(iso ?? undefined);
}

export function formatBillingPeriod(start?: string | null, end?: string | null): string {
  if (!start && !end) return "—";
  return `${formatBillingTimestamp(start)} – ${formatBillingTimestamp(end)}`;
}

export function formatBillingInterval(interval?: string | null): string {
  switch ((interval ?? "").toUpperCase()) {
    case "MONTHLY":
      return "Monthly";
    case "ANNUAL":
      return "Annual";
    default:
      return interval?.trim() || "—";
  }
}

export function formatTaxRateBps(bps?: number | null, provisional = false): string {
  if (typeof bps !== "number" || !Number.isFinite(bps) || bps < 0) {
    return provisional ? "Unconfigured (provisional)" : "—";
  }
  const pct = (bps / 100).toFixed(bps % 100 === 0 ? 0 : 2);
  return provisional && bps === 0 ? "0% (unconfigured)" : `${pct}%`;
}

export function formatSubscriptionState(state?: string | null): BillingStatusMeta {
  switch ((state ?? "").toUpperCase()) {
    case "TRIALING":
      return { label: "Trialing", tone: "info" };
    case "PENDING_AUTHORIZATION":
      return { label: "Awaiting authorization", tone: "warning" };
    case "ACTIVE":
      return { label: "Active", tone: "success" };
    case "PAST_DUE":
      return { label: "Past due (grace period)", tone: "danger" };
    case "PAUSED":
      return { label: "Paused", tone: "warning" };
    case "CANCELLED":
      return { label: "Cancelled", tone: "neutral" };
    case "EXPIRED":
      return { label: "Expired", tone: "danger" };
    case "NONE":
    case "":
      return { label: "Not provisioned", tone: "neutral" };
    default:
      return { label: state ?? "Unknown", tone: "neutral" };
  }
}

export function formatMandateStatus(status?: string | null): BillingStatusMeta {
  switch ((status ?? "").toUpperCase()) {
    case "AUTHORIZED":
      return { label: "Authorized", tone: "success" };
    case "PENDING_AUTHORIZATION":
      return { label: "Pending authorization", tone: "warning" };
    case "FAILED":
      return { label: "Authorization failed", tone: "danger" };
    case "REVOKED":
      return { label: "Revoked", tone: "danger" };
    case "CANCELLED":
      return { label: "Cancelled", tone: "neutral" };
    case "NOT_SETUP":
    case "":
      return { label: "Not set up", tone: "neutral" };
    default:
      return { label: status ?? "Unknown", tone: "neutral" };
  }
}

export function formatPreDebitStatus(status?: string | null): BillingStatusMeta {
  switch ((status ?? "").toUpperCase()) {
    case "ELIGIBLE":
      return { label: "Eligible", tone: "info" };
    case "QUEUED":
      return { label: "Notification queued", tone: "info" };
    case "NOTIFIED_PROVIDER":
      return { label: "Notified by provider", tone: "success" };
    case "FAILED":
      return { label: "Notification failed", tone: "danger" };
    case "NOT_REQUIRED":
      return { label: "Not required", tone: "neutral" };
    case "NOT_SCHEDULED":
    case "":
      return { label: "Not scheduled", tone: "neutral" };
    default:
      return { label: status ?? "Unknown", tone: "neutral" };
  }
}

export function formatOperationStatus(status?: string | null): BillingStatusMeta {
  switch ((status ?? "").toUpperCase()) {
    case "AWAITING_AUTHORIZATION":
      return { label: "Awaiting payment authorization", tone: "warning" };
    case "OUTCOME_UNKNOWN":
      return { label: "Outcome unknown — reconciling", tone: "danger" };
    case "RECONCILIATION_REQUIRED":
      return { label: "Reconciliation required", tone: "danger" };
    case "CONFIRMED":
      return { label: "Confirmed", tone: "success" };
    case "REJECTED":
    case "FAILED":
      return { label: "Rejected", tone: "danger" };
    case "EXPIRED":
      return { label: "Expired", tone: "neutral" };
    case "INITIATING":
      return { label: "Initiating", tone: "info" };
    default:
      return { label: status ?? "Pending", tone: "warning" };
  }
}

export function formatInvoiceState(state?: string | null): BillingStatusMeta {
  switch ((state ?? "").toUpperCase()) {
    case "PAID":
    case "ISSUED":
      return { label: state!.toUpperCase() === "PAID" ? "Paid" : "Issued", tone: "success" };
    case "VOID":
      return { label: "Void", tone: "neutral" };
    default:
      return { label: state ?? "Unknown", tone: "neutral" };
  }
}

export function isAmbiguousOperationStatus(status?: string | null): boolean {
  const upper = (status ?? "").toUpperCase();
  return upper === "OUTCOME_UNKNOWN" || upper === "RECONCILIATION_REQUIRED";
}

export function isBlockingPendingOperation(status?: string | null): boolean {
  const upper = (status ?? "").toUpperCase();
  return (
    upper === "INITIATING" ||
    upper === "AWAITING_AUTHORIZATION" ||
    upper === "OUTCOME_UNKNOWN" ||
    upper === "RECONCILIATION_REQUIRED"
  );
}

export function formatGraceCountdown(
  graceEndIso: string | null | undefined,
  nowMs = Date.now(),
): string | null {
  if (!graceEndIso) return null;
  const endMs = Date.parse(graceEndIso);
  if (Number.isNaN(endMs)) return null;
  const diffMs = endMs - nowMs;
  if (diffMs <= 0) {
    return "Grace period ended";
  }
  const totalMinutes = Math.floor(diffMs / 60_000);
  const days = Math.floor(totalMinutes / (60 * 24));
  const hours = Math.floor((totalMinutes % (60 * 24)) / 60);
  const minutes = totalMinutes % 60;
  if (days > 0) {
    return `${days}d ${hours}h remaining`;
  }
  if (hours > 0) {
    return `${hours}h ${minutes}m remaining`;
  }
  return `${Math.max(1, minutes)}m remaining`;
}

export function formatFeatureLabel(featureCode?: string | null): string {
  if (!featureCode) return "Feature";
  const acronyms: Record<string, string> = {
    csv: "CSV",
    mb: "MB",
    skus: "SKUs",
    sku: "SKU",
    gst: "GST",
    api: "API",
  };
  return featureCode
    .toLowerCase()
    .split("_")
    .filter(Boolean)
    .map((word) => acronyms[word] ?? word.charAt(0).toUpperCase() + word.slice(1))
    .join(" ");
}

export function formatEventLabel(eventKind?: string | null): string {
  if (!eventKind) return "Update";
  return eventKind
    .toLowerCase()
    .split("_")
    .filter(Boolean)
    .map((word) => word.charAt(0).toUpperCase() + word.slice(1))
    .join(" ");
}

export function createBillingIdempotencyKey(
  tenantId: string,
  planCode: string,
  planVersion?: number,
): string {
  const randomPart =
    typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
      ? crypto.randomUUID()
      : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
  const safeTenant = tenantId.replace(/[^a-zA-Z0-9-]/g, "").slice(0, 12) || "tenant";
  const safePlan = planCode.replace(/[^a-zA-Z0-9_-]/g, "").slice(0, 20) || "plan";
  return `sub-${safeTenant}-${safePlan}-v${planVersion ?? 1}-${randomPart}`.slice(0, 128);
}

export function getSafeBillingDownloadHref(
  rawUrl: string | undefined | null,
  allowLoopbackHttp = false,
): string | null {
  return getSafeExportDownloadHref(rawUrl, allowLoopbackHttp);
}

export function getSafeAuthorizationUrl(rawUrl: string | undefined | null): string | null {
  return getSafeExportDownloadHref(rawUrl, false);
}

export function buildSafeInvoiceFileName(
  invoiceNumber?: string | null,
  invoiceId?: string,
): string {
  const raw = (invoiceNumber ?? invoiceId ?? "saas-invoice").trim();
  const sanitized = raw.replace(/[^a-zA-Z0-9._-]/g, "_").replace(/_{2,}/g, "_");
  return sanitized.toLowerCase().endsWith(".pdf") ? sanitized : `${sanitized}.pdf`;
}

export interface EntitlementGateMeta {
  readonly code: string;
  readonly label: string;
  readonly tone: BillingBadgeTone;
  readonly title: string;
  readonly description: string;
}

export function formatEntitlementGateMeta(
  gate?: string | null,
  workspaceStatus?: string | null,
): EntitlementGateMeta {
  const normalizedGate = (gate ?? "").toUpperCase();
  const normalizedWorkspace = (workspaceStatus ?? "").toUpperCase();

  if (normalizedGate === "TENANT_RESTRICTED" || normalizedWorkspace === "RESTRICTED") {
    return {
      code: normalizedGate || "TENANT_RESTRICTED",
      label: "Restricted mode",
      tone: "danger",
      title: "Workspace is in RESTRICTED mode",
      description:
        "New storefront checkouts and resource creation/publishing are paused until billing is recovered. Existing order fulfilment, refunds, invoices, analytics, compliance CSV exports, and billing recovery remain available.",
    };
  }
  if (normalizedGate === "TENANT_SUSPENDED" || normalizedWorkspace === "SUSPENDED") {
    return {
      code: normalizedGate || "TENANT_SUSPENDED",
      label: "Suspended",
      tone: "danger",
      title: "Workspace suspended",
      description:
        "This workspace is currently suspended. All runtime commerce and mutation capabilities are paused pending platform operator review.",
    };
  }
  if (normalizedGate === "SUBSCRIPTION_EXPIRED") {
    return {
      code: normalizedGate,
      label: "Subscription expired",
      tone: "danger",
      title: "Subscription period or trial expired",
      description:
        "New storefront checkouts and plan-gated mutations fail closed until a subscription renewal or plan activation is confirmed.",
    };
  }
  if (normalizedGate === "SUBSCRIPTION_INACTIVE") {
    return {
      code: normalizedGate,
      label: "Subscription inactive",
      tone: "warning",
      title: "Subscription inactive",
      description:
        "Authoritative plan entitlements require an active, trialing, or grace-period subscription before commercial actions resume.",
    };
  }
  if (normalizedGate === "ENFORCED") {
    return {
      code: "ENFORCED",
      label: "Entitlements active",
      tone: "success",
      title: "Plan quotas & entitlements active",
      description:
        "Authoritative PostgreSQL plan limits and feature entitlements are actively enforced for this workspace.",
    };
  }
  return {
    code: normalizedGate || "UNKNOWN",
    label: normalizedGate || "Entitlement status",
    tone: "info",
    title: "Runtime entitlement status",
    description: `Current runtime entitlement gate reported by the server: ${normalizedGate || "UNKNOWN"}.`,
  };
}

export function formatBytesCompact(bytes: number | null | undefined): string {
  const safe = Math.max(0, bytes ?? 0);
  if (safe >= 1_073_741_824) {
    return `${(safe / 1_073_741_824).toFixed(2)} GB`;
  }
  if (safe >= 1_048_576) {
    const mb = safe / 1_048_576;
    return `${mb % 1 === 0 ? mb.toFixed(0) : mb.toFixed(1)} MB`;
  }
  if (safe >= 1024) {
    return `${Math.round(safe / 1024)} KB`;
  }
  return `${safe} B`;
}

export function formatQuotaUsageSummary(metric: QuotaUsageMetricView): string {
  const unit = (metric.unit ?? "COUNT").toUpperCase();
  const used = metric.usedValue ?? 0;
  const limit = metric.limitValue;

  if (unit === "BYTES") {
    return limit == null
      ? formatBytesCompact(used)
      : `${formatBytesCompact(used)} / ${formatBytesCompact(limit)}`;
  }
  if (unit === "DAYS") {
    return limit == null ? "Unlimited retention" : `${limit.toLocaleString("en-IN")} days`;
  }
  if (unit === "BOOLEAN") {
    return metric.featureEnabled ? "Included on plan" : "Upgrade required";
  }
  if (!metric.featureEnabled && (limit == null || limit === 0)) {
    return used > 0
      ? `${used.toLocaleString("en-IN")} active (upgrade required)`
      : "Not included on plan";
  }
  return limit == null
    ? `${used.toLocaleString("en-IN")} used`
    : `${used.toLocaleString("en-IN")} / ${limit.toLocaleString("en-IN")}`;
}

export function formatQuotaPeriodLabel(period?: string | null): string {
  if (!period || period === "LIFETIME") return "Workspace total";
  if (period === "PLAN") return "Plan capability";
  return `Month ${period}`;
}
