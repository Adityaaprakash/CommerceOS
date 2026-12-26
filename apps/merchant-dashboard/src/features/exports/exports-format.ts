import type { MerchantExportJobResponse } from "@commerceos/api-client";
import type { AnalyticsTimezoneValue } from "../analytics/api/analytics-api";
import { getTimezoneShortLabel } from "../analytics/analytics-format";
import type { BadgeTone } from "../orders/order-format";
import type { ExportJobStatusValue, ExportJobTypeValue } from "./api/exports-api";

export const EXPORT_PAGE_SIZE_OPTIONS = [10, 20, 50, 100] as const;
export const EXPORT_POLL_INTERVAL_MS = 3_000;
export const EXPORT_MAX_ROWS_LIMIT = 50_000;
export const EXPORT_MAX_BYTES_LIMIT = 20 * 1024 * 1024;
export const EXPORT_ARTIFACT_TTL_HOURS = 24;
export const EXPORT_SIGNED_URL_TTL_MINUTES = 5;

const NON_TERMINAL_STATUSES = new Set<string>(["PENDING", "PROCESSING", "RETRY_PENDING"]);

export const EXPORT_TYPE_OPTIONS: readonly {
  readonly value: ExportJobTypeValue;
  readonly label: string;
  readonly description: string;
  readonly requiresDateRange: boolean;
}[] = [
  {
    value: "SALES",
    label: "Sales rollup (38 columns)",
    description:
      "Daily revenue, discount, refund, payment capture, and COD metrics aligned with Analytics (UTC or IST). Excludes test and pending-payment orders.",
    requiresDateRange: true,
  },
  {
    value: "INVENTORY",
    label: "Inventory snapshot (18 columns)",
    description:
      "Point-in-time SKU balances (on-hand, reserved, allocated, quarantine, and sellable) captured as of job snapshot time.",
    requiresDateRange: false,
  },
  {
    value: "TAX",
    label: "Tax documents (36 columns)",
    description:
      "Dispatch invoices and credit notes with signed financial values and original invoice links. Operational report only — not a statutory tax filing.",
    requiresDateRange: true,
  },
];

export const EXPORT_STATUS_OPTIONS: readonly {
  readonly value: ExportJobStatusValue;
  readonly label: string;
}[] = [
  { value: "PENDING", label: "Queued" },
  { value: "PROCESSING", label: "Processing" },
  { value: "RETRY_PENDING", label: "Retry pending" },
  { value: "READY", label: "Ready" },
  { value: "FAILED", label: "Failed" },
  { value: "EXPIRED", label: "Expired" },
];

export interface ExportStatusMeta {
  readonly label: string;
  readonly tone: BadgeTone;
  readonly isTerminal: boolean;
}

const STATUS_META_MAP: Readonly<Record<string, ExportStatusMeta>> = {
  PENDING: { label: "Queued", tone: "neutral", isTerminal: false },
  PROCESSING: { label: "Processing", tone: "info", isTerminal: false },
  RETRY_PENDING: { label: "Retry pending", tone: "warning", isTerminal: false },
  READY: { label: "Ready", tone: "success", isTerminal: true },
  FAILED: { label: "Failed", tone: "danger", isTerminal: true },
  EXPIRED: { label: "Expired", tone: "neutral", isTerminal: true },
};

export function getExportStatusMeta(status: string | undefined): ExportStatusMeta {
  if (!status) return { label: "Unknown", tone: "neutral", isTerminal: true };
  return (
    STATUS_META_MAP[status] ?? {
      label: status.replaceAll("_", " "),
      tone: "neutral",
      isTerminal: !NON_TERMINAL_STATUSES.has(status),
    }
  );
}

export function isNonTerminalExportStatus(status: string | undefined): boolean {
  return Boolean(status && NON_TERMINAL_STATUSES.has(status));
}

export function hasNonTerminalExportJobs(
  jobs: readonly MerchantExportJobResponse[] | undefined,
): boolean {
  return Boolean(jobs?.some((j) => isNonTerminalExportStatus(j.status)));
}

export function formatExportTypeLabel(type: string | undefined): string {
  switch (type) {
    case "SALES":
      return "Sales";
    case "INVENTORY":
      return "Inventory";
    case "TAX":
      return "Tax";
    default:
      return type ?? "Export";
  }
}

export function formatExportBytes(bytes: number | null | undefined): string {
  if (typeof bytes !== "number" || !Number.isFinite(bytes) || bytes < 0) return "—";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`;
}

export function formatExportTimestamp(
  isoUtc: string | null | undefined,
  timezone?: string,
): string {
  if (!isoUtc) return "—";
  const parsed = new Date(isoUtc);
  if (Number.isNaN(parsed.getTime())) return isoUtc;
  const tz: AnalyticsTimezoneValue = timezone === "UTC" ? "UTC" : "Asia/Kolkata";
  const formatted = new Intl.DateTimeFormat("en-IN", {
    timeZone: tz,
    day: "2-digit",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    hour12: true,
  }).format(parsed);
  return `${formatted} ${getTimezoneShortLabel(tz)}`;
}

export function formatExportFilterSummary(job: MerchantExportJobResponse): string {
  const filters = job.filters;
  const tz = filters?.timezone === "UTC" ? "UTC" : "IST";
  if (job.type === "INVENTORY") {
    const parts = [`Snapshot (${tz})`];
    if (filters?.lowStockOnly) parts.push("Low stock only");
    if (filters?.locationId) parts.push(`Loc ${filters.locationId.slice(0, 8)}…`);
    return parts.join(" · ");
  }
  const start = filters?.startDate ?? "—";
  const end = filters?.endDate ?? "—";
  return `${start} to ${end} (${tz})`;
}

export function createExportIdempotencyKey(): string {
  const random =
    typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
      ? crypto.randomUUID()
      : `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  return `exp-${random}`;
}

export function isUncertainExportFailure(error: {
  readonly kind?: string;
  readonly status?: number;
}): boolean {
  return (
    error.kind === "NETWORK" ||
    error.kind === "TIMEOUT" ||
    (typeof error.status === "number" && error.status >= 500)
  );
}

export function isExportArtifactUnavailableError(error: {
  readonly status?: number;
  readonly code?: string;
}): boolean {
  return (
    error.status === 409 ||
    error.status === 404 ||
    error.code === "MEDIA_STORAGE_UNAVAILABLE" ||
    error.code === "EXPORT_EXPIRED"
  );
}

export function isExportArtifactDownloadable(
  job: MerchantExportJobResponse | undefined,
  nowMs: number = Date.now(),
): boolean {
  if (!job || !job.id) return false;
  if (job.status !== "READY" || job.artifactAvailable !== true) return false;
  if (!job.expiresAt) return false;
  const expiresMs = Date.parse(job.expiresAt);
  if (Number.isNaN(expiresMs)) return false;
  return expiresMs > nowMs;
}

function hasWhitespaceOrControl(value: string): boolean {
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f) return true;
  }
  return false;
}

function stripUnsafeFilenameChars(value: string): string {
  let out = "";
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    const ch = value[i]!;
    if (code <= 0x1f || code === 0x7f || ch === "\\" || ch === "/" || ch === '"') {
      continue;
    }
    out += ch;
  }
  return out;
}

export function getSafeExportDownloadHref(
  rawUrl: string | undefined | null,
  allowLoopbackHttp = false,
): string | null {
  if (typeof rawUrl !== "string") return null;
  const trimmed = rawUrl.trim();
  if (!trimmed || hasWhitespaceOrControl(trimmed)) return null;
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.username || parsed.password) return null;
  if (parsed.protocol === "https:") return parsed.toString();
  if (
    allowLoopbackHttp &&
    parsed.protocol === "http:" &&
    (parsed.hostname === "127.0.0.1" || parsed.hostname === "localhost")
  ) {
    return parsed.toString();
  }
  return null;
}

export function sanitizeExportDownloadFileName(rawName: string | undefined | null): string | null {
  if (!rawName) return null;
  const base = stripUnsafeFilenameChars(rawName).trim();
  return base.length > 0 ? base : null;
}

export function triggerSecureAttachmentDownload(href: string, fileName?: string | null): void {
  const anchor = document.createElement("a");
  anchor.setAttribute("href", href);
  anchor.setAttribute("rel", "noopener noreferrer");
  anchor.setAttribute("referrerpolicy", "no-referrer");
  anchor.style.display = "none";
  const safeName = sanitizeExportDownloadFileName(fileName);
  if (safeName) {
    anchor.setAttribute("download", safeName);
  }
  document.body.appendChild(anchor);
  try {
    anchor.click();
  } finally {
    anchor.remove();
  }
}
