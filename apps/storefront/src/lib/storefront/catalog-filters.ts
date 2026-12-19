import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { formatPaiseRangeLabel } from "./catalog-price";
import {
  DEFAULT_CATALOG_SORT,
  type CatalogAttributeSelection,
  type CatalogDiscoveryState,
  type CatalogSortMode,
} from "./catalog-state";
import type { StorefrontCollectionCardModel } from "./content-types";

export interface CatalogFilterOptionModel {
  readonly code: string;
  readonly label: string;
}

export interface CatalogAttributeFacetGroup {
  readonly code: string;
  readonly label: string;
  readonly variantAxis: boolean;
  readonly options: readonly CatalogFilterOptionModel[];
}

export interface CatalogFacetModel {
  readonly collections: readonly CatalogFilterOptionModel[];
  readonly categories: readonly CatalogFilterOptionModel[];
  readonly attributes: readonly CatalogAttributeFacetGroup[];
  readonly currency: "INR";
  readonly availabilitySupported: false;
}

export const EMPTY_CATALOG_FACETS: CatalogFacetModel = {
  collections: [],
  categories: [],
  attributes: [],
  currency: "INR",
  availabilitySupported: false,
};

export type CatalogActiveFilterChip =
  | { readonly kind: "collection"; readonly key: string; readonly label: string }
  | { readonly kind: "category"; readonly key: string; readonly label: string }
  | {
      readonly kind: "attribute";
      readonly key: string;
      readonly attrCode: string;
      readonly valueCode: string;
      readonly label: string;
    }
  | { readonly kind: "price"; readonly key: string; readonly label: string };

export function buildCatalogFacetModel(
  config: StorefrontConfigResponse,
  collections: readonly StorefrontCollectionCardModel[],
  options: { readonly hideCollectionFilter?: boolean } = {},
): CatalogFacetModel {
  const collectionOptions: CatalogFilterOptionModel[] = options.hideCollectionFilter
    ? []
    : collections.map((col) => ({ code: col.slug, label: col.title }));

  const seenCategories = new Set<string>();
  const categoryOptions: CatalogFilterOptionModel[] = [];
  for (const cat of config.categories ?? []) {
    if (!cat.slug || !cat.title || seenCategories.has(cat.slug)) {
      continue;
    }
    seenCategories.add(cat.slug);
    categoryOptions.push({ code: cat.slug, label: cat.title });
  }

  const attributes: CatalogAttributeFacetGroup[] = [];
  const seenAttrCodes = new Set<string>();
  for (const attr of config.filterableAttributes ?? []) {
    if (!attr.code || !attr.label || seenAttrCodes.has(attr.code)) {
      continue;
    }
    const vals: CatalogFilterOptionModel[] = [];
    const seenVals = new Set<string>();
    for (const v of attr.values ?? []) {
      if (!v.code || !v.label || seenVals.has(v.code)) {
        continue;
      }
      seenVals.add(v.code);
      vals.push({ code: v.code, label: v.label });
    }
    if (vals.length === 0) {
      continue;
    }
    seenAttrCodes.add(attr.code);
    attributes.push({
      code: attr.code,
      label: attr.label,
      variantAxis: Boolean(attr.variantAxis),
      options: vals,
    });
  }

  return {
    collections: collectionOptions,
    categories: categoryOptions,
    attributes,
    currency: "INR",
    availabilitySupported: false,
  };
}

export function buildActiveFilterChips(
  state: CatalogDiscoveryState,
  facets: CatalogFacetModel,
  options: { readonly lockedCollectionSlug?: string } = {},
): readonly CatalogActiveFilterChip[] {
  const chips: CatalogActiveFilterChip[] = [];

  if (
    state.collection &&
    (!options.lockedCollectionSlug || state.collection !== options.lockedCollectionSlug)
  ) {
    const match = facets.collections.find((c) => c.code === state.collection);
    chips.push({
      kind: "collection",
      key: `collection:${state.collection}`,
      label: `Collection: ${match?.label ?? state.collection}`,
    });
  }

  if (state.category) {
    const match = facets.categories.find((c) => c.code === state.category);
    chips.push({
      kind: "category",
      key: `category:${state.category}`,
      label: `Category: ${match?.label ?? state.category}`,
    });
  }

  for (const attr of state.attrs) {
    const attrMeta = facets.attributes.find((a) => a.code === attr.code);
    const attrLabel = attrMeta?.label ?? attr.code;
    for (const valCode of attr.values) {
      const valMeta = attrMeta?.options.find((v) => v.code === valCode);
      chips.push({
        kind: "attribute",
        key: `attr:${attr.code}:${valCode}`,
        attrCode: attr.code,
        valueCode: valCode,
        label: `${attrLabel}: ${valMeta?.label ?? valCode}`,
      });
    }
  }

  const priceLabel = formatPaiseRangeLabel(state.minPricePaise, state.maxPricePaise, "INR");
  if (priceLabel) {
    chips.push({
      kind: "price",
      key: `price:${state.minPricePaise ?? ""}-${state.maxPricePaise ?? ""}`,
      label: `Price: ${priceLabel}`,
    });
  }

  return chips;
}

/**
 * Applies a state transition and resets stale pagination cursors whenever discovery criteria change.
 */
export function applyCatalogFilterPatch(
  current: CatalogDiscoveryState,
  patch: Partial<Omit<CatalogDiscoveryState, "cursor">>,
): CatalogDiscoveryState {
  const nextQ = patch.q !== undefined ? patch.q : current.q;
  let nextSort: CatalogSortMode = patch.sort !== undefined ? patch.sort : current.sort;
  if (nextSort === "RELEVANCE" && !nextQ) {
    nextSort = DEFAULT_CATALOG_SORT;
  }
  return {
    q: nextQ,
    category: patch.category !== undefined ? patch.category : current.category,
    collection: patch.collection !== undefined ? patch.collection : current.collection,
    attrs: patch.attrs !== undefined ? patch.attrs : current.attrs,
    minPricePaise: patch.minPricePaise !== undefined ? patch.minPricePaise : current.minPricePaise,
    maxPricePaise: patch.maxPricePaise !== undefined ? patch.maxPricePaise : current.maxPricePaise,
    sort: nextSort,
    cursor: null,
    limit: patch.limit !== undefined ? patch.limit : current.limit,
  };
}

export function toggleAttributeFilterValue(
  current: CatalogDiscoveryState,
  attrCode: string,
  valueCode: string,
): CatalogDiscoveryState {
  const existing = current.attrs.find((a) => a.code === attrCode);
  let nextAttrs: CatalogAttributeSelection[];

  if (!existing) {
    nextAttrs = [...current.attrs, { code: attrCode, values: [valueCode] }];
  } else if (existing.values.includes(valueCode)) {
    const remaining = existing.values.filter((v) => v !== valueCode);
    nextAttrs =
      remaining.length > 0
        ? current.attrs.map((a) =>
            a.code === attrCode ? { code: attrCode, values: remaining } : a,
          )
        : current.attrs.filter((a) => a.code !== attrCode);
  } else {
    nextAttrs = current.attrs.map((a) =>
      a.code === attrCode ? { code: attrCode, values: [...a.values, valueCode] } : a,
    );
  }

  return applyCatalogFilterPatch(current, { attrs: nextAttrs });
}

export function removeCatalogFilterChip(
  current: CatalogDiscoveryState,
  chip: CatalogActiveFilterChip,
): CatalogDiscoveryState {
  switch (chip.kind) {
    case "collection":
      return applyCatalogFilterPatch(current, { collection: null });
    case "category":
      return applyCatalogFilterPatch(current, { category: null });
    case "attribute": {
      const nextAttrs = current.attrs
        .map((a) =>
          a.code === chip.attrCode
            ? { code: a.code, values: a.values.filter((v) => v !== chip.valueCode) }
            : a,
        )
        .filter((a) => a.values.length > 0);
      return applyCatalogFilterPatch(current, { attrs: nextAttrs });
    }
    case "price":
      return applyCatalogFilterPatch(current, { minPricePaise: null, maxPricePaise: null });
  }
}

export function clearAllCatalogFilters(
  current: CatalogDiscoveryState,
  options: { readonly lockedCollectionSlug?: string } = {},
): CatalogDiscoveryState {
  return applyCatalogFilterPatch(current, {
    collection: options.lockedCollectionSlug ?? null,
    category: null,
    attrs: [],
    minPricePaise: null,
    maxPricePaise: null,
  });
}

export function withCatalogCursor(
  current: CatalogDiscoveryState,
  nextCursor: string | null,
): CatalogDiscoveryState {
  return {
    ...current,
    cursor: nextCursor,
  };
}
