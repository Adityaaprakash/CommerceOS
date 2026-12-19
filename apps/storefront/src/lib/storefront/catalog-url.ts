import {
  DEFAULT_CATALOG_SORT,
  EMPTY_CATALOG_STATE,
  MAX_CATALOG_CURSOR_LENGTH,
  MAX_CATALOG_FILTER_ATTRIBUTES,
  MAX_CATALOG_PAGE_SIZE,
  MAX_CATALOG_QUERY_LENGTH,
  MAX_CATALOG_TOTAL_FILTER_VALUES,
  type CatalogAttributeSelection,
  type CatalogDiscoveryState,
  type CatalogInvalidParamNotice,
  type CatalogSortMode,
} from "./catalog-state";
import { normalizeContentSlug } from "./presentation";

export type RawCatalogSearchParamsInput =
  | string
  | URLSearchParams
  | Readonly<Record<string, string | readonly string[] | undefined>>;

export interface ParsedCatalogUrlResult {
  readonly state: CatalogDiscoveryState;
  readonly invalidParams: readonly CatalogInvalidParamNotice[];
  readonly hasInvalidCursorParam: boolean;
}

const VALID_SORT_VALUES = new Set<CatalogSortMode>([
  "NEWEST",
  "RELEVANCE",
  "PRICE_ASC",
  "PRICE_DESC",
]);
const ATTR_CODE_RE = /^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?$/;
const SAFE_INTEGER_RE = /^[0-9]{1,16}$/;
const KNOWN_QUERY_KEYS = new Set([
  "q",
  "category",
  "collection",
  "attr",
  "minPrice",
  "maxPrice",
  "sort",
  "cursor",
  "limit",
]);
const TENANT_OVERRIDE_KEYS = new Set([
  "tenantid",
  "tenant_id",
  "tenant",
  "host",
  "x-tenant-id",
  "x_tenant_id",
]);
const UNSUPPORTED_AVAILABILITY_KEYS = new Set(["availability", "instock", "in_stock"]);

function hasProhibitedControlChars(value: string): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (
      (code >= 0x00 && code <= 0x1f) ||
      (code >= 0x7f && code <= 0x9f) ||
      (code >= 0x202a && code <= 0x202e) ||
      (code >= 0x2066 && code <= 0x2069)
    ) {
      return true;
    }
  }
  return false;
}

function collectRawEntries(raw: RawCatalogSearchParamsInput): {
  entries: readonly [string, string][];
  malformedEncoding: boolean;
} {
  if (typeof raw === "string") {
    const query = raw.startsWith("?") ? raw.slice(1) : raw;
    if (query.trim().length === 0) {
      return { entries: [], malformedEncoding: false };
    }
    try {
      // Reject stray '%' sequences that do not form valid UTF-8 percent-encodings before URLSearchParams normalizes them.
      for (const pair of query.split("&")) {
        if (!pair) continue;
        decodeURIComponent(pair.replace(/\+/g, " "));
      }
    } catch {
      return { entries: [], malformedEncoding: true };
    }
    const params = new URLSearchParams(query);
    return { entries: Array.from(params.entries()), malformedEncoding: false };
  }

  if (raw instanceof URLSearchParams) {
    return { entries: Array.from(raw.entries()), malformedEncoding: false };
  }

  const out: [string, string][] = [];
  for (const [key, val] of Object.entries(raw)) {
    if (typeof val === "string") {
      out.push([key, val]);
    } else if (Array.isArray(val)) {
      for (const item of val) {
        if (typeof item === "string") {
          out.push([key, item]);
        }
      }
    }
  }
  return { entries: out, malformedEncoding: false };
}

function parseIntegerPaiseParam(raw: string): number | null {
  const trimmed = raw.trim();
  if (!SAFE_INTEGER_RE.test(trimmed)) {
    return null;
  }
  const parsed = Number.parseInt(trimmed, 10);
  if (!Number.isSafeInteger(parsed) || parsed < 0) {
    return null;
  }
  return parsed;
}

function sanitizeOpaqueCursor(raw: string): string | null {
  const trimmed = raw.trim();
  if (trimmed.length === 0 || trimmed.length > MAX_CATALOG_CURSOR_LENGTH) {
    return null;
  }
  for (let i = 0; i < trimmed.length; i++) {
    const code = trimmed.charCodeAt(i);
    if (code <= 0x20 || code >= 0x7f) {
      return null;
    }
  }
  return trimmed;
}

function parseAttributeTokens(
  rawTokens: readonly string[],
  invalidParams: CatalogInvalidParamNotice[],
): readonly CatalogAttributeSelection[] {
  const grouped = new Map<string, Set<string>>();
  let totalValues = 0;

  for (const raw of rawTokens) {
    const trimmed = raw.trim().toLowerCase();
    const colonIdx = trimmed.indexOf(":");
    if (colonIdx <= 0 || colonIdx === trimmed.length - 1) {
      invalidParams.push({
        param: "attr",
        code: "INVALID_ATTRIBUTE",
        message: "Ignored malformed attribute filter parameter.",
      });
      continue;
    }

    const attrCode = trimmed.slice(0, colonIdx).trim();
    if (!ATTR_CODE_RE.test(attrCode)) {
      invalidParams.push({
        param: "attr",
        code: "INVALID_ATTRIBUTE",
        message: "Ignored invalid attribute filter code.",
      });
      continue;
    }

    const valueTokens = trimmed.slice(colonIdx + 1).split(",");
    const validForAttr: string[] = [];
    for (const token of valueTokens) {
      const valCode = token.trim();
      if (!ATTR_CODE_RE.test(valCode)) {
        invalidParams.push({
          param: "attr",
          code: "INVALID_ATTRIBUTE",
          message: "Ignored invalid attribute filter value.",
        });
        continue;
      }
      validForAttr.push(valCode);
    }

    if (validForAttr.length === 0) {
      continue;
    }

    if (!grouped.has(attrCode) && grouped.size >= MAX_CATALOG_FILTER_ATTRIBUTES) {
      invalidParams.push({
        param: "attr",
        code: "TOO_MANY_ATTRIBUTES",
        message: `At most ${MAX_CATALOG_FILTER_ATTRIBUTES} attribute filters may be combined.`,
      });
      continue;
    }

    let bucket = grouped.get(attrCode);
    if (!bucket) {
      bucket = new Set<string>();
      grouped.set(attrCode, bucket);
    }

    for (const valCode of validForAttr) {
      if (bucket.has(valCode)) {
        continue;
      }
      if (totalValues >= MAX_CATALOG_TOTAL_FILTER_VALUES) {
        invalidParams.push({
          param: "attr",
          code: "TOO_MANY_VALUES",
          message: `At most ${MAX_CATALOG_TOTAL_FILTER_VALUES} attribute filter values may be combined.`,
        });
        break;
      }
      bucket.add(valCode);
      totalValues += 1;
    }
  }

  return Array.from(grouped.entries())
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([code, values]) => ({
      code,
      values: Array.from(values).sort((a, b) => a.localeCompare(b)),
    }));
}

export function parseCatalogSearchParams(raw: RawCatalogSearchParamsInput): ParsedCatalogUrlResult {
  const { entries, malformedEncoding } = collectRawEntries(raw);
  const invalidParams: CatalogInvalidParamNotice[] = [];

  if (malformedEncoding) {
    invalidParams.push({
      param: "url",
      code: "INVALID_QUERY",
      message: "Ignored malformed URL-encoded query parameters.",
    });
    return {
      state: EMPTY_CATALOG_STATE,
      invalidParams,
      hasInvalidCursorParam: false,
    };
  }

  const singleValues = new Map<string, string>();
  const attrValues: string[] = [];

  for (const [key, value] of entries) {
    const lowerKey = key.toLowerCase();
    if (TENANT_OVERRIDE_KEYS.has(lowerKey)) {
      invalidParams.push({
        param: key,
        code: "TENANT_OVERRIDE_BLOCKED",
        message: "Tenant override query parameters are not permitted.",
      });
      continue;
    }
    if (UNSUPPORTED_AVAILABILITY_KEYS.has(lowerKey)) {
      invalidParams.push({
        param: key,
        code: "UNSUPPORTED_FILTER",
        message: "Inventory availability filtering is not currently supported by the catalog API.",
      });
      continue;
    }
    if (!KNOWN_QUERY_KEYS.has(key)) {
      invalidParams.push({
        param: key,
        code: "UNSUPPORTED_PARAM",
        message: `Unsupported filter parameter "${key}" was ignored.`,
      });
      continue;
    }
    if (key === "attr") {
      attrValues.push(value);
      continue;
    }
    // Single-value parameters resolve deterministically to their first supplied occurrence.
    if (!singleValues.has(key)) {
      singleValues.set(key, value);
    }
  }

  let q: string | null = null;
  const rawQ = singleValues.get("q");
  if (rawQ !== undefined && rawQ.trim().length > 0) {
    const normalizedQ = rawQ.trim().normalize("NFC");
    if (normalizedQ.length > MAX_CATALOG_QUERY_LENGTH || hasProhibitedControlChars(normalizedQ)) {
      invalidParams.push({
        param: "q",
        code: "INVALID_QUERY",
        message: `Search query must be at most ${MAX_CATALOG_QUERY_LENGTH} valid characters.`,
      });
    } else {
      q = normalizedQ;
    }
  }

  let category: string | null = null;
  const rawCategory = singleValues.get("category");
  if (rawCategory !== undefined && rawCategory.trim().length > 0) {
    const normalizedCat = normalizeContentSlug(rawCategory);
    if (!normalizedCat) {
      invalidParams.push({
        param: "category",
        code: "INVALID_SLUG",
        message: "Ignored invalid category filter slug.",
      });
    } else {
      category = normalizedCat;
    }
  }

  let collection: string | null = null;
  const rawCollection = singleValues.get("collection");
  if (rawCollection !== undefined && rawCollection.trim().length > 0) {
    const normalizedCol = normalizeContentSlug(rawCollection);
    if (!normalizedCol) {
      invalidParams.push({
        param: "collection",
        code: "INVALID_SLUG",
        message: "Ignored invalid collection filter slug.",
      });
    } else {
      collection = normalizedCol;
    }
  }

  const attrs = parseAttributeTokens(attrValues, invalidParams);

  let minPricePaise: number | null = null;
  const rawMin = singleValues.get("minPrice");
  if (rawMin !== undefined && rawMin.trim().length > 0) {
    const parsedMin = parseIntegerPaiseParam(rawMin);
    if (parsedMin === null) {
      invalidParams.push({
        param: "minPrice",
        code: "INVALID_PRICE",
        message: "Ignored invalid minimum price filter.",
      });
    } else {
      minPricePaise = parsedMin;
    }
  }

  let maxPricePaise: number | null = null;
  const rawMax = singleValues.get("maxPrice");
  if (rawMax !== undefined && rawMax.trim().length > 0) {
    const parsedMax = parseIntegerPaiseParam(rawMax);
    if (parsedMax === null) {
      invalidParams.push({
        param: "maxPrice",
        code: "INVALID_PRICE",
        message: "Ignored invalid maximum price filter.",
      });
    } else {
      maxPricePaise = parsedMax;
    }
  }

  if (minPricePaise !== null && maxPricePaise !== null && minPricePaise > maxPricePaise) {
    invalidParams.push({
      param: "minPrice",
      code: "INVALID_PRICE_RANGE",
      message: "Minimum price cannot exceed maximum price.",
    });
    minPricePaise = null;
    maxPricePaise = null;
  }

  let sort: CatalogSortMode = q ? "RELEVANCE" : DEFAULT_CATALOG_SORT;
  const rawSort = singleValues.get("sort");
  if (rawSort !== undefined && rawSort.trim().length > 0) {
    const normalizedSort = rawSort.trim().toUpperCase() as CatalogSortMode;
    if (!VALID_SORT_VALUES.has(normalizedSort)) {
      invalidParams.push({
        param: "sort",
        code: "INVALID_SORT",
        message: "Unsupported sort option; defaulted to newest arrivals.",
      });
      sort = q ? "RELEVANCE" : DEFAULT_CATALOG_SORT;
    } else if (normalizedSort === "RELEVANCE" && !q) {
      invalidParams.push({
        param: "sort",
        code: "SORT_REQUIRES_QUERY",
        message: "Relevance sorting requires a search query; defaulted to newest arrivals.",
      });
      sort = DEFAULT_CATALOG_SORT;
    } else {
      sort = normalizedSort;
    }
  }

  let cursor: string | null = null;
  let hasInvalidCursorParam = false;
  const rawCursor = singleValues.get("cursor");
  if (rawCursor !== undefined && rawCursor.trim().length > 0) {
    const sanitizedCursor = sanitizeOpaqueCursor(rawCursor);
    if (!sanitizedCursor) {
      hasInvalidCursorParam = true;
      invalidParams.push({
        param: "cursor",
        code: "INVALID_CURSOR",
        message: "Pagination token was invalid and has been reset.",
      });
    } else {
      cursor = sanitizedCursor;
    }
  }

  let limit: number | null = null;
  const rawLimit = singleValues.get("limit");
  if (rawLimit !== undefined && rawLimit.trim().length > 0) {
    const parsedLimit = SAFE_INTEGER_RE.test(rawLimit.trim())
      ? Number.parseInt(rawLimit.trim(), 10)
      : Number.NaN;
    if (!Number.isInteger(parsedLimit) || parsedLimit < 1 || parsedLimit > MAX_CATALOG_PAGE_SIZE) {
      invalidParams.push({
        param: "limit",
        code: "INVALID_LIMIT",
        message: `Page limit must be between 1 and ${MAX_CATALOG_PAGE_SIZE}.`,
      });
    } else {
      limit = parsedLimit;
    }
  }

  return {
    state: {
      q,
      category,
      collection,
      attrs,
      minPricePaise,
      maxPricePaise,
      sort,
      cursor,
      limit,
    },
    invalidParams,
    hasInvalidCursorParam,
  };
}

export interface SerializeCatalogUrlOptions {
  readonly lockedCollectionSlug?: string;
}

/**
 * Deterministically serializes normalized discovery state into canonical URLSearchParams.
 */
export function serializeCatalogStateToSearchParams(
  state: CatalogDiscoveryState,
  options: SerializeCatalogUrlOptions = {},
): URLSearchParams {
  const params = new URLSearchParams();

  if (state.q && state.q.trim().length > 0) {
    params.set("q", state.q.trim());
  }
  if (
    state.collection &&
    (!options.lockedCollectionSlug || state.collection !== options.lockedCollectionSlug)
  ) {
    params.set("collection", state.collection);
  }
  if (state.category) {
    params.set("category", state.category);
  }

  const sortedAttrs = [...state.attrs]
    .filter((entry) => entry.values.length > 0)
    .sort((a, b) => a.code.localeCompare(b.code));
  for (const attr of sortedAttrs) {
    const sortedVals = Array.from(new Set(attr.values)).sort((a, b) => a.localeCompare(b));
    params.append("attr", `${attr.code}:${sortedVals.join(",")}`);
  }

  if (state.minPricePaise !== null) {
    params.set("minPrice", String(state.minPricePaise));
  }
  if (state.maxPricePaise !== null) {
    params.set("maxPrice", String(state.maxPricePaise));
  }

  const defaultSort: CatalogSortMode = state.q ? "RELEVANCE" : DEFAULT_CATALOG_SORT;
  if (state.sort !== defaultSort) {
    params.set("sort", state.sort);
  }

  if (state.cursor) {
    params.set("cursor", state.cursor);
  }
  if (state.limit !== null) {
    params.set("limit", String(state.limit));
  }

  return params;
}

export function buildCatalogHref(
  basePath: string,
  state: CatalogDiscoveryState,
  options: SerializeCatalogUrlOptions = {},
): string {
  const qs = serializeCatalogStateToSearchParams(state, options).toString();
  return qs.length > 0 ? `${basePath}?${qs}` : basePath;
}
