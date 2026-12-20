import type { ResolvedSizeGuideDto } from "@commerceos/api-client";

export type SizeGuideUnit = "CM" | "IN";

export interface SizeGuideColumnModel {
  readonly key: string;
  readonly label: string;
}

export interface SizeGuideRowModel {
  readonly label: string;
  readonly values: Readonly<Record<string, number | null>>;
}

export interface SizeGuideModel {
  readonly sourceUnit: SizeGuideUnit;
  readonly columns: readonly SizeGuideColumnModel[];
  readonly rows: readonly SizeGuideRowModel[];
  readonly fitNotes: string | null;
}

const MAX_COLUMNS = 20;
const MAX_ROWS = 50;
const MAX_MEASUREMENT_VALUE = 100_000;
const MARKUP_OR_EVENT_RE =
  /<\s*\/?[a-zA-Z!][^>]*>|\bon[a-z]+\s*=|(javascript|data|vbscript|file)\s*:/i;

function sanitizeGuideText(raw: unknown, maxLen: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const cleaned = raw.replace(/\s+/g, " ").trim();
  if (cleaned.length === 0 || MARKUP_OR_EVENT_RE.test(cleaned)) {
    return null;
  }
  return cleaned.length > maxLen ? cleaned.slice(0, maxLen) : cleaned;
}

function roundHalfUpTwoDecimals(value: number): number {
  const scaled = Math.floor(Math.abs(value) * 100 + 0.5 + 1e-12);
  return (value < 0 ? -scaled : scaled) / 100;
}

/**
 * Exact deterministic conversion between CM and IN using 1 in = 2.54 cm,
 * rounded HALF_UP to 2 decimal places — mirroring backend MeasurementUnit.convertTo.
 */
export function convertMeasurement(
  sourceValue: number,
  sourceUnit: SizeGuideUnit,
  targetUnit: SizeGuideUnit,
): number {
  if (sourceUnit === targetUnit) {
    return sourceValue;
  }
  if (sourceUnit === "IN" && targetUnit === "CM") {
    return roundHalfUpTwoDecimals(sourceValue * 2.54);
  }
  return roundHalfUpTwoDecimals(sourceValue / 2.54);
}

export function formatMeasurementValue(value: number | null): string {
  if (value === null || !Number.isFinite(value) || value <= 0) {
    return "—";
  }
  return Number.isInteger(value) ? String(value) : value.toFixed(2).replace(/\.?0+$/, "");
}

export function adaptSizeGuide(
  raw: ResolvedSizeGuideDto | null | undefined,
): SizeGuideModel | null {
  if (!raw || !raw.measurements) {
    return null;
  }
  const sourceUnit: SizeGuideUnit | null =
    raw.unitDefault === "CM" || raw.unitDefault === "IN" ? raw.unitDefault : null;
  if (!sourceUnit) {
    return null;
  }

  const rawCols = Array.isArray(raw.measurements.columns) ? raw.measurements.columns : [];
  const rawRows = Array.isArray(raw.measurements.rows) ? raw.measurements.rows : [];
  if (rawCols.length === 0 || rawRows.length === 0) {
    return null;
  }

  const columns: SizeGuideColumnModel[] = [];
  const seenKeys = new Set<string>();
  for (const col of rawCols) {
    if (columns.length >= MAX_COLUMNS || !col) {
      break;
    }
    const key = typeof col.key === "string" ? col.key.trim().toLowerCase() : "";
    const label = sanitizeGuideText(col.label, 80);
    if (!key || !label || seenKeys.has(key)) {
      continue;
    }
    seenKeys.add(key);
    columns.push({ key, label });
  }
  if (columns.length === 0) {
    return null;
  }

  const rows: SizeGuideRowModel[] = [];
  for (const row of rawRows) {
    if (rows.length >= MAX_ROWS || !row) {
      break;
    }
    const label = sanitizeGuideText(row.label, 60);
    if (!label) {
      continue;
    }
    const rawValues = row.values && typeof row.values === "object" ? row.values : {};
    const values: Record<string, number | null> = {};
    for (const col of columns) {
      const candidate = (rawValues as Record<string, unknown>)[col.key];
      const numeric =
        typeof candidate === "number"
          ? candidate
          : typeof candidate === "string" && /^[0-9]+(?:\.[0-9]{1,4})?$/.test(candidate.trim())
            ? Number(candidate.trim())
            : Number.NaN;
      values[col.key] =
        Number.isFinite(numeric) && numeric > 0 && numeric <= MAX_MEASUREMENT_VALUE
          ? numeric
          : null;
    }
    rows.push({ label, values });
  }
  if (rows.length === 0) {
    return null;
  }

  return {
    sourceUnit,
    columns,
    rows,
    fitNotes: sanitizeGuideText(raw.fitNotes, 1000),
  };
}
