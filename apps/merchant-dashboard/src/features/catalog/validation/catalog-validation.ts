import type {
  AttributeResponse,
  AttributeValueResponse,
  VariantOptionSelectionRequest,
} from "@commerceos/api-client";

const SLUG_PATTERN = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
const HSN_PATTERN = /^[0-9]{4}([0-9]{2}([0-9]{2})?)?$/;
const COUNTRY_PATTERN = /^[A-Z]{2}$/;
const SKU_PATTERN = /^[A-Z0-9](?:[A-Z0-9._-]{0,62}[A-Z0-9])$/;
const CODE_PATTERN = /^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?$/;

export const MAX_MATRIX_COMBINATIONS = 50;

export function slugifyCatalogTitle(raw: string): string {
  return raw
    .trim()
    .toLowerCase()
    .normalize("NFKD")
    .replace(/[\u0300-\u036f]/g, "")
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 160);
}

export function isValidSlug(slug: string): boolean {
  const normalized = slug.trim().toLowerCase();
  return normalized.length >= 2 && normalized.length <= 160 && SLUG_PATTERN.test(normalized);
}

export function isValidHsnCode(hsn: string): boolean {
  const trimmed = hsn.trim();
  return trimmed.length === 0 || HSN_PATTERN.test(trimmed);
}

export function isValidCountryCode(code: string): boolean {
  const trimmed = code.trim().toUpperCase();
  return trimmed.length === 0 || COUNTRY_PATTERN.test(trimmed);
}

export function isValidSku(sku: string): boolean {
  const normalized = sku.trim().toUpperCase();
  return normalized.length >= 2 && normalized.length <= 64 && SKU_PATTERN.test(normalized);
}

export function isValidAttributeCode(code: string): boolean {
  const normalized = code.trim().toLowerCase();
  return normalized.length >= 1 && normalized.length <= 64 && CODE_PATTERN.test(normalized);
}

export function normalizeSkuSegment(raw: string): string {
  return raw
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "");
}

/**
 * Matches backend `VariantInputPolicy.computeCanonicalOptionSignature` so the matrix UI
 * accurately detects already-existing option combinations before sending POST requests.
 */
export function computeOptionSignature(options: readonly VariantOptionSelectionRequest[]): string {
  if (options.length === 0) {
    return "DEFAULT";
  }
  return [...options]
    .sort((a, b) => (a.attributeId ?? "").localeCompare(b.attributeId ?? ""))
    .map((pair) => `attr=${pair.attributeId}:val=${pair.attributeValueId}`)
    .join(";");
}

export interface MatrixAxisSelection {
  readonly attribute: AttributeResponse;
  readonly values: readonly AttributeValueResponse[];
}

export interface MatrixCandidate {
  readonly signature: string;
  readonly label: string;
  readonly skuSuggestion: string;
  readonly options: readonly VariantOptionSelectionRequest[];
}

export function buildVariantMatrix(
  axes: readonly MatrixAxisSelection[],
  skuPrefix: string,
  maxCombinations = MAX_MATRIX_COMBINATIONS,
): { readonly candidates: readonly MatrixCandidate[]; readonly truncated: boolean } {
  const activeAxes = axes.filter((axis) => axis.values.length > 0 && Boolean(axis.attribute.id));
  if (activeAxes.length === 0) {
    return { candidates: [], truncated: false };
  }

  let acc: {
    readonly pairs: readonly VariantOptionSelectionRequest[];
    readonly labels: readonly string[];
    readonly skuParts: readonly string[];
  }[] = [{ pairs: [], labels: [], skuParts: [] }];
  let truncated = false;

  for (const axis of activeAxes) {
    const next: typeof acc = [];
    for (const current of acc) {
      for (const value of axis.values) {
        if (!value.id) continue;
        if (next.length >= maxCombinations) {
          truncated = true;
          break;
        }
        next.push({
          pairs: [
            ...current.pairs,
            { attributeId: axis.attribute.id!, attributeValueId: value.id },
          ],
          labels: [...current.labels, `${axis.attribute.label}: ${value.label}`],
          skuParts: [...current.skuParts, normalizeSkuSegment(value.code ?? value.label ?? "VAL")],
        });
      }
      if (truncated) break;
    }
    acc = next;
    if (truncated) break;
  }

  const normalizedPrefix = normalizeSkuSegment(skuPrefix) || "SKU";
  const candidates: MatrixCandidate[] = acc.map((entry) => {
    const rawSku = [normalizedPrefix, ...entry.skuParts].filter(Boolean).join("-").slice(0, 64);
    const cleanedSku = rawSku.replace(/^[._-]+|[._-]+$/g, "") || normalizedPrefix.slice(0, 64);
    return {
      signature: computeOptionSignature(entry.pairs),
      label: entry.labels.join(" / "),
      skuSuggestion: cleanedSku,
      options: entry.pairs,
    };
  });

  return { candidates, truncated };
}
