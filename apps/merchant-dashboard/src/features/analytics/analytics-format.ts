import { formatOrderMoney } from "../orders/order-format";
import type { AnalyticsTimezoneValue } from "./api/analytics-api";

export const ANALYTICS_MAX_QUERY_DAYS = 93;
export const ANALYTICS_DEFAULT_WINDOW_DAYS = 30;
export const ANALYTICS_DEFAULT_TIMEZONE: AnalyticsTimezoneValue = "Asia/Kolkata";

export type AnalyticsDatePreset =
  | "TODAY"
  | "LAST_7_DAYS"
  | "LAST_30_DAYS"
  | "CURRENT_MONTH"
  | "CUSTOM";

export const ANALYTICS_TIMEZONE_OPTIONS: readonly {
  readonly value: AnalyticsTimezoneValue;
  readonly label: string;
  readonly shortLabel: string;
}[] = [
  { value: "Asia/Kolkata", label: "IST (Asia/Kolkata · UTC+05:30)", shortLabel: "IST" },
  { value: "UTC", label: "UTC (Coordinated Universal Time)", shortLabel: "UTC" },
];

export const ANALYTICS_PRESET_OPTIONS: readonly {
  readonly value: Exclude<AnalyticsDatePreset, "CUSTOM">;
  readonly label: string;
}[] = [
  { value: "TODAY", label: "Today" },
  { value: "LAST_7_DAYS", label: "Last 7 days" },
  { value: "LAST_30_DAYS", label: "Last 30 days" },
  { value: "CURRENT_MONTH", label: "This month" },
];

const ISO_DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

export function getTimezoneShortLabel(timezone: AnalyticsTimezoneValue): string {
  return timezone === "Asia/Kolkata" ? "IST" : "UTC";
}

export function getTodayInTimezone(
  timezone: AnalyticsTimezoneValue,
  now: Date = new Date(),
): string {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: timezone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(now);
  const year = parts.find((p) => p.type === "year")?.value ?? "1970";
  const month = parts.find((p) => p.type === "month")?.value ?? "01";
  const day = parts.find((p) => p.type === "day")?.value ?? "01";
  return `${year}-${month}-${day}`;
}

function parseIsoDateParts(
  value: string,
): { readonly y: number; readonly m: number; readonly d: number } | null {
  if (!ISO_DATE_PATTERN.test(value)) {
    return null;
  }
  const parts = value.split("-");
  const y = Number(parts[0]);
  const m = Number(parts[1]);
  const d = Number(parts[2]);
  if (!Number.isInteger(y) || !Number.isInteger(m) || !Number.isInteger(d)) {
    return null;
  }
  return { y, m, d };
}

export function isValidIsoCalendarDate(value: string): boolean {
  const parts = parseIsoDateParts(value);
  if (!parts || parts.m < 1 || parts.m > 12 || parts.d < 1 || parts.d > 31) {
    return false;
  }
  const utc = new Date(Date.UTC(parts.y, parts.m - 1, parts.d));
  return (
    utc.getUTCFullYear() === parts.y &&
    utc.getUTCMonth() === parts.m - 1 &&
    utc.getUTCDate() === parts.d
  );
}

export function shiftIsoDate(isoDate: string, deltaDays: number): string {
  const parts = parseIsoDateParts(isoDate) ?? { y: 1970, m: 1, d: 1 };
  const utc = new Date(Date.UTC(parts.y, parts.m - 1, parts.d + deltaDays));
  const year = String(utc.getUTCFullYear()).padStart(4, "0");
  const month = String(utc.getUTCMonth() + 1).padStart(2, "0");
  const day = String(utc.getUTCDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

export function countInclusiveDays(startDate: string, endDate: string): number {
  const s = parseIsoDateParts(startDate) ?? { y: 1970, m: 1, d: 1 };
  const e = parseIsoDateParts(endDate) ?? { y: 1970, m: 1, d: 1 };
  const startMs = Date.UTC(s.y, s.m - 1, s.d);
  const endMs = Date.UTC(e.y, e.m - 1, e.d);
  return Math.floor((endMs - startMs) / 86_400_000) + 1;
}

export function resolvePresetRange(
  preset: Exclude<AnalyticsDatePreset, "CUSTOM">,
  timezone: AnalyticsTimezoneValue,
  now: Date = new Date(),
): { readonly startDate: string; readonly endDate: string } {
  const today = getTodayInTimezone(timezone, now);
  switch (preset) {
    case "TODAY":
      return { startDate: today, endDate: today };
    case "LAST_7_DAYS":
      return { startDate: shiftIsoDate(today, -6), endDate: today };
    case "LAST_30_DAYS":
      return {
        startDate: shiftIsoDate(today, -(ANALYTICS_DEFAULT_WINDOW_DAYS - 1)),
        endDate: today,
      };
    case "CURRENT_MONTH":
      return { startDate: `${today.slice(0, 7)}-01`, endDate: today };
  }
}

export type AnalyticsDateRangeValidation =
  | { readonly ok: true; readonly inclusiveDays: number }
  | { readonly ok: false; readonly error: string };

export function validateAnalyticsDateRange(
  startDate: string,
  endDate: string,
): AnalyticsDateRangeValidation {
  if (!isValidIsoCalendarDate(startDate)) {
    return { ok: false, error: "Enter a valid start date (YYYY-MM-DD)." };
  }
  if (!isValidIsoCalendarDate(endDate)) {
    return { ok: false, error: "Enter a valid end date (YYYY-MM-DD)." };
  }
  if (startDate > endDate) {
    return { ok: false, error: "Start date must be on or before end date." };
  }
  const inclusiveDays = countInclusiveDays(startDate, endDate);
  if (inclusiveDays > ANALYTICS_MAX_QUERY_DAYS) {
    return {
      ok: false,
      error: `Date range cannot exceed ${ANALYTICS_MAX_QUERY_DAYS} inclusive days.`,
    };
  }
  return { ok: true, inclusiveDays };
}

/**
 * Formats authoritative integer-paise monetary values including negative daily net sales
 * (e.g., when a prior-day order is refunded on a subsequent day) without floating-point drift.
 */
export function formatAnalyticsMoney(paise: number | undefined, currency = "INR"): string {
  const safePaise = typeof paise === "number" && Number.isSafeInteger(paise) ? paise : 0;
  if (safePaise < 0) {
    return `-${formatOrderMoney(Math.abs(safePaise), currency)}`;
  }
  return formatOrderMoney(safePaise, currency);
}

export function formatAnalyticsDayLabel(
  isoDate: string,
  options?: { readonly includeYear?: boolean },
): string {
  const parts = parseIsoDateParts(isoDate);
  if (!parts || !isValidIsoCalendarDate(isoDate)) return isoDate;
  const utc = new Date(Date.UTC(parts.y, parts.m - 1, parts.d));
  return new Intl.DateTimeFormat("en-IN", {
    timeZone: "UTC",
    day: "2-digit",
    month: "short",
    ...(options?.includeYear ? { year: "numeric" } : {}),
  }).format(utc);
}

export function formatFreshnessTimestamp(
  isoUtc: string | null | undefined,
  timezone: AnalyticsTimezoneValue,
): string {
  if (!isoUtc) return "No aggregated buckets yet";
  const parsed = new Date(isoUtc);
  if (Number.isNaN(parsed.getTime())) return isoUtc;
  const formatted = new Intl.DateTimeFormat("en-IN", {
    timeZone: timezone,
    day: "2-digit",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    hour12: true,
  }).format(parsed);
  return `${formatted} ${getTimezoneShortLabel(timezone)}`;
}

export interface AnalyticsKpiDefinition {
  readonly id: "netSales" | "grossSales" | "eligibleOrders" | "averageOrderValueGross";
  readonly title: string;
  readonly shortDefinition: string;
  readonly formulaNote: string;
}

export const ANALYTICS_KPI_DEFINITIONS: readonly AnalyticsKpiDefinition[] = [
  {
    id: "netSales",
    title: "Net sales",
    shortDefinition:
      "Taxable merchandise minus recognized product refunds and unrefunded cancelled merchandise.",
    formulaNote:
      "merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise (can be negative on refund dates).",
  },
  {
    id: "grossSales",
    title: "Gross sales",
    shortDefinition:
      "Total order grand total across eligible confirmed orders (after discounts, incl. shipping, COD fees, and GST).",
    formulaNote:
      "Excludes test orders, pending-payment, expired, and replacement orders; COD due counts as confirmed sales, not collected cash.",
  },
  {
    id: "eligibleOrders",
    title: "Eligible orders",
    shortDefinition:
      "Confirmed non-test commercial orders recognized within the selected reporting window.",
    formulaNote:
      "Equal-price replacement orders are tracked separately and excluded from commercial order counts.",
  },
  {
    id: "averageOrderValueGross",
    title: "Average order value",
    shortDefinition:
      "Backend-computed mean gross order total across eligible confirmed orders (integer paise).",
    formulaNote:
      "Derived server-side as grossSalesPaise ÷ eligibleOrderCount (₹0.00 when eligible orders is 0).",
  },
];

export type TrendSeriesKey =
  | "netSalesPaise"
  | "grossSalesPaise"
  | "eligibleOrderCount"
  | "recognizedProductRefundPaise"
  | "capturedPaymentPaise"
  | "codCollectedPaise";

export interface TrendSeriesOption {
  readonly key: TrendSeriesKey;
  readonly label: string;
  readonly unit: "INR" | "COUNT";
  readonly color: string;
  readonly description: string;
}

export const TREND_SERIES_OPTIONS: readonly TrendSeriesOption[] = [
  {
    key: "netSalesPaise",
    label: "Net sales",
    unit: "INR",
    color: "#18181b",
    description: "Taxable merchandise less recognized product refunds and unrefunded cancels.",
  },
  {
    key: "grossSalesPaise",
    label: "Gross sales",
    unit: "INR",
    color: "#3f3f46",
    description: "Grand total across eligible confirmed orders (after discounts, incl. fees/tax).",
  },
  {
    key: "eligibleOrderCount",
    label: "Eligible orders",
    unit: "COUNT",
    color: "#2563eb",
    description: "Count of non-test confirmed commercial orders (replacements excluded).",
  },
  {
    key: "recognizedProductRefundPaise",
    label: "Product refunds",
    unit: "INR",
    color: "#b45309",
    description: "Ex-tax product refund component recognized on refund settlement date.",
  },
  {
    key: "capturedPaymentPaise",
    label: "Prepaid captured",
    unit: "INR",
    color: "#047857",
    description: "Confirmed online payment capture inflows recorded in the period.",
  },
  {
    key: "codCollectedPaise",
    label: "COD collected",
    unit: "INR",
    color: "#0f766e",
    description: "Verified offline COD cash collections (separate from COD due).",
  },
];
