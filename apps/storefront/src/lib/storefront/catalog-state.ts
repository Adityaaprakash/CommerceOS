import type { PublicCatalogSortMode } from "@commerceos/api-client";

export type CatalogSortMode = PublicCatalogSortMode;

export const DEFAULT_CATALOG_SORT: CatalogSortMode = "NEWEST";
export const DEFAULT_CATALOG_PAGE_SIZE = 12;
export const MAX_CATALOG_PAGE_SIZE = 24;
export const MAX_CATALOG_QUERY_LENGTH = 120;
export const MAX_CATALOG_CURSOR_LENGTH = 512;
export const MAX_CATALOG_FILTER_ATTRIBUTES = 10;
export const MAX_CATALOG_TOTAL_FILTER_VALUES = 20;

export interface CatalogSortOption {
  readonly value: CatalogSortMode;
  readonly label: string;
  readonly requiresQuery: boolean;
}

export const CATALOG_SORT_OPTIONS: readonly CatalogSortOption[] = [
  { value: "NEWEST", label: "Newest arrivals", requiresQuery: false },
  { value: "PRICE_ASC", label: "Price: Low to High", requiresQuery: false },
  { value: "PRICE_DESC", label: "Price: High to Low", requiresQuery: false },
  { value: "RELEVANCE", label: "Most relevant", requiresQuery: true },
] as const;

export interface CatalogAttributeSelection {
  readonly code: string;
  readonly values: readonly string[];
}

export interface CatalogDiscoveryState {
  readonly q: string | null;
  readonly category: string | null;
  readonly collection: string | null;
  readonly attrs: readonly CatalogAttributeSelection[];
  readonly minPricePaise: number | null;
  readonly maxPricePaise: number | null;
  readonly sort: CatalogSortMode;
  readonly cursor: string | null;
  readonly limit: number | null;
}

export type CatalogInvalidParamCode =
  | "UNSUPPORTED_PARAM"
  | "UNSUPPORTED_FILTER"
  | "INVALID_SORT"
  | "SORT_REQUIRES_QUERY"
  | "INVALID_PRICE"
  | "INVALID_PRICE_RANGE"
  | "INVALID_SLUG"
  | "INVALID_ATTRIBUTE"
  | "TOO_MANY_ATTRIBUTES"
  | "TOO_MANY_VALUES"
  | "INVALID_CURSOR"
  | "INVALID_LIMIT"
  | "INVALID_QUERY"
  | "TENANT_OVERRIDE_BLOCKED";

export interface CatalogInvalidParamNotice {
  readonly param: string;
  readonly code: CatalogInvalidParamCode;
  readonly message: string;
}

export const EMPTY_CATALOG_STATE: CatalogDiscoveryState = {
  q: null,
  category: null,
  collection: null,
  attrs: [],
  minPricePaise: null,
  maxPricePaise: null,
  sort: DEFAULT_CATALOG_SORT,
  cursor: null,
  limit: null,
};

export function getAvailableSortOptions(hasSearchQuery: boolean): readonly CatalogSortOption[] {
  return CATALOG_SORT_OPTIONS.filter((opt) => !opt.requiresQuery || hasSearchQuery);
}
