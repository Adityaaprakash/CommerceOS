import type {
  ProductAddonBindingResponse,
  ProductImageResponse,
  ProductResponse,
  SizeGuideMeasurementsDto,
  VariantResponse,
} from "@commerceos/api-client";
import { sizeGuideCodeSchema } from "@commerceos/validation";
import { isImagePublishedReady } from "./media-validation";

export type SizeGuideUnit = "CM" | "IN";

export const MAX_SIZE_GUIDE_COLUMNS = 20;
export const MAX_SIZE_GUIDE_ROWS = 50;
export const MAX_SIZE_GUIDE_VALUE = 100_000;
export const MAX_COLLECTION_PRODUCTS = 200;

export function isValidSizeGuideCode(raw: string): boolean {
  return sizeGuideCodeSchema.safeParse(raw).success;
}

export function toColumnKey(label: string): string {
  const cleaned = label
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 40);
  return cleaned || "col";
}

function roundHalfUpTwoDecimals(value: number): number {
  const scaled = Math.floor(Math.abs(value) * 100 + 0.5 + 1e-12);
  return (value < 0 ? -scaled : scaled) / 100;
}

/**
 * Deterministic CM <-> IN conversion (1 in = 2.54 cm, HALF_UP to 2 decimals)
 * mirroring backend `MeasurementUnit.convertTo` and storefront `size-guide.ts`.
 */
export function convertSizeGuideMeasurement(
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

export function formatSizeGuideValue(value: number | null): string {
  if (value === null || !Number.isFinite(value) || value <= 0) {
    return "—";
  }
  return Number.isInteger(value) ? String(value) : value.toFixed(2).replace(/\.?0+$/, "");
}

export interface EditableColumn {
  readonly id: string;
  readonly key: string;
  readonly label: string;
}

export interface EditableRow {
  readonly id: string;
  readonly label: string;
  readonly values: Readonly<Record<string, string>>;
}

export type SizeGuideValidationResult =
  | { readonly ok: true; readonly measurements: SizeGuideMeasurementsDto }
  | { readonly ok: false; readonly error: string };

export function validateSizeGuideTable(
  columns: readonly EditableColumn[],
  rows: readonly EditableRow[],
): SizeGuideValidationResult {
  if (columns.length < 1 || columns.length > MAX_SIZE_GUIDE_COLUMNS) {
    return {
      ok: false,
      error: `Provide between 1 and ${MAX_SIZE_GUIDE_COLUMNS} measurement columns.`,
    };
  }
  if (rows.length < 1 || rows.length > MAX_SIZE_GUIDE_ROWS) {
    return {
      ok: false,
      error: `Provide between 1 and ${MAX_SIZE_GUIDE_ROWS} measurement rows.`,
    };
  }

  const seenKeys = new Set<string>();
  const normalizedCols: { key: string; label: string }[] = [];
  for (let i = 0; i < columns.length; i++) {
    const col = columns[i]!;
    const key = col.key.trim().toLowerCase();
    const label = col.label.trim();
    if (!/^[a-z0-9][a-z0-9_-]{0,39}$/.test(key)) {
      return {
        ok: false,
        error: `Column ${i + 1} key "${col.key}" must use lowercase letters, digits, '-' or '_'.`,
      };
    }
    if (seenKeys.has(key)) {
      return { ok: false, error: `Duplicate column key: "${key}".` };
    }
    if (!label || label.length > 80) {
      return { ok: false, error: `Column "${key}" requires a label (1–80 characters).` };
    }
    seenKeys.add(key);
    normalizedCols.push({ key, label });
  }

  const seenRowLabels = new Set<string>();
  const normalizedRows: { label: string; values: Record<string, number> }[] = [];
  for (let r = 0; r < rows.length; r++) {
    const row = rows[r]!;
    const label = row.label.trim();
    if (!label || label.length > 60) {
      return { ok: false, error: `Row ${r + 1} requires a label (1–60 characters).` };
    }
    const lowerLabel = label.toLowerCase();
    if (seenRowLabels.has(lowerLabel)) {
      return { ok: false, error: `Duplicate row label: "${label}".` };
    }
    seenRowLabels.add(lowerLabel);

    const parsedValues: Record<string, number> = {};
    for (const col of normalizedCols) {
      const raw = (row.values[col.key] ?? "").trim();
      if (!/^[0-9]+(?:\.[0-9]{1,4})?$/.test(raw)) {
        return {
          ok: false,
          error: `Row "${label}", column "${col.label}" must be a positive number (up to 4 decimals).`,
        };
      }
      const num = Number(raw);
      if (!Number.isFinite(num) || num <= 0 || num > MAX_SIZE_GUIDE_VALUE) {
        return {
          ok: false,
          error: `Row "${label}", column "${col.label}" must be > 0 and <= ${MAX_SIZE_GUIDE_VALUE}.`,
        };
      }
      parsedValues[col.key] = num;
    }
    normalizedRows.push({ label, values: parsedValues });
  }

  return {
    ok: true,
    measurements: {
      columns: normalizedCols,
      rows: normalizedRows,
    },
  };
}

export interface ReadinessCheckItem {
  readonly id: string;
  readonly label: string;
  readonly ready: boolean;
  readonly detail: string;
}

/**
 * Advisory client-side publication readiness checklist aligned with
 * `ProductPublicationValidator` and `RealProductPublicationReadiness`.
 * Backend `POST /merchant/products/{id}/publish` remains the sole authority.
 */
export function evaluateProductPublicationReadiness(input: {
  readonly product: ProductResponse;
  readonly variants: readonly VariantResponse[];
  readonly images: readonly ProductImageResponse[];
  readonly bindings: readonly ProductAddonBindingResponse[];
}): readonly ReadinessCheckItem[] {
  const { product, variants, images, bindings } = input;
  const hasMetadata = Boolean(
    product.title?.trim() &&
    product.slug?.trim() &&
    product.taxClass &&
    product.countryOfOrigin &&
    /^[A-Z]{2}$/.test(product.countryOfOrigin),
  );

  const activeVariants = variants.filter((v) => v.active);
  const variantsReady =
    activeVariants.length > 0 &&
    activeVariants.every(
      (v) =>
        v.currency === "INR" &&
        typeof v.pricePaise === "number" &&
        v.pricePaise >= 0 &&
        (v.compareAtPaise == null || v.compareAtPaise >= v.pricePaise) &&
        typeof v.weightG === "number" &&
        v.weightG > 0,
    );

  const readyImageCount = images.filter(isImagePublishedReady).length;
  const requiredAddons = bindings.filter((b) => b.constraints?.required);
  const requiredAddonsReady = requiredAddons.every(
    (b) => b.active && (b.type !== "OPTION_COMPONENT" || b.componentAvailable !== false),
  );

  return [
    {
      id: "metadata",
      label: "Metadata, tax class & country of origin",
      ready: hasMetadata,
      detail: hasMetadata
        ? `Tax class ${product.taxClass}, origin ${product.countryOfOrigin}${product.hsnCode ? `, HSN ${product.hsnCode}` : " (HSN enforced for REGULAR GST merchants by backend)"}.`
        : "Set title, slug, tax class, and ISO 3166-1 alpha-2 country of origin.",
    },
    {
      id: "variants",
      label: "Active SKU variants with valid price & shipping weight",
      ready: variantsReady,
      detail: variantsReady
        ? `${activeVariants.length} active variant${activeVariants.length === 1 ? "" : "s"} with INR pricing and positive weight.`
        : "At least one active INR variant with nonnegative price and positive shipping weight (g) is required.",
    },
    {
      id: "media",
      label: "Approved, ClamAV-verified image with alt text",
      ready: readyImageCount > 0,
      detail:
        readyImageCount > 0
          ? `${readyImageCount} active Published image${readyImageCount === 1 ? "" : "s"} ready.`
          : "At least one active image in Published status (clean ClamAV scan + alt text) is required.",
    },
    {
      id: "addons",
      label: "Required customization add-ons active & available",
      ready: requiredAddonsReady,
      detail:
        requiredAddons.length === 0
          ? "No mandatory customization add-ons bound."
          : requiredAddonsReady
            ? `${requiredAddons.length} mandatory add-on${requiredAddons.length === 1 ? "" : "s"} active and available.`
            : "One or more mandatory add-ons are inactive or have an unavailable linked component SKU.",
    },
  ];
}
