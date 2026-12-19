import { describe, expect, it } from "vitest";
import {
  applyCatalogFilterPatch,
  buildActiveFilterChips,
  buildCatalogFacetModel,
  clearAllCatalogFilters,
  removeCatalogFilterChip,
  toggleAttributeFilterValue,
  withCatalogCursor,
} from "../lib/storefront/catalog-filters";
import {
  formatPaiseRangeLabel,
  formatPaiseToMajorInput,
  parseMajorInrToPaise,
} from "../lib/storefront/catalog-price";
import { EMPTY_CATALOG_STATE, getAvailableSortOptions } from "../lib/storefront/catalog-state";
import {
  buildCatalogHref,
  parseCatalogSearchParams,
  serializeCatalogStateToSearchParams,
} from "../lib/storefront/catalog-url";
import { adaptCollectionCard } from "../lib/storefront/presentation";
import {
  KITROOM_COLLECTIONS_PAGE_FIXTURE,
  KITROOM_CONFIG_FIXTURE,
  LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE,
  LOOMCRAFT_CONFIG_FIXTURE,
} from "./fixtures/storefront-fixtures";

describe("Phase 8C.1 catalog monetary parsing & formatting", () => {
  it("converts valid INR inputs into exact integer paise without floating-point drift", () => {
    expect(parseMajorInrToPaise("0")).toEqual({ ok: true, paise: 0 });
    expect(parseMajorInrToPaise("1,499")).toEqual({ ok: true, paise: 149900 });
    expect(parseMajorInrToPaise("₹19.99")).toEqual({ ok: true, paise: 1999 });
    expect(parseMajorInrToPaise("999.5")).toEqual({ ok: true, paise: 99950 });
    expect(formatPaiseToMajorInput(199900)).toBe("1999");
    expect(formatPaiseToMajorInput(199950)).toBe("1999.50");
    expect(formatPaiseToMajorInput(0)).toBe("0");
    expect(formatPaiseRangeLabel(100000, 300000)).toBe("₹1,000.00 – ₹3,000.00");
  });

  it("rejects negative, malformed, fractional-overrun, and overflowing price inputs", () => {
    expect(parseMajorInrToPaise("-10").ok).toBe(false);
    expect(parseMajorInrToPaise("12.345").ok).toBe(false);
    expect(parseMajorInrToPaise("1e5").ok).toBe(false);
    expect(parseMajorInrToPaise("abc").ok).toBe(false);
    expect(parseMajorInrToPaise("").ok).toBe(false);
    expect(parseMajorInrToPaise("90071992547409.99").ok).toBe(false);
    expect(parseMajorInrToPaise("999999999999999").ok).toBe(false);
  });
});

describe("Phase 8C.1 URL query parsing, validation & deterministic serialization", () => {
  it("returns default state for empty query params", () => {
    const parsed = parseCatalogSearchParams("");
    expect(parsed.state).toEqual(EMPTY_CATALOG_STATE);
    expect(parsed.invalidParams).toEqual([]);
    expect(parsed.hasInvalidCursorParam).toBe(false);
  });

  it("normalizes, deduplicates, and deterministically serializes multi-value attributes and filters", () => {
    const parsed = parseCatalogSearchParams(
      "?sort=price_asc&attr=size:m&attr=size:l,s,m&attr=color:black&minPrice=100000&maxPrice=300000&collection=field-essentials&category=outerwear&q=%20matchday%20knit%20%E0%A4%9F%E0%A5%89%E0%A4%AA%20",
    );

    expect(parsed.invalidParams).toEqual([]);
    expect(parsed.state).toEqual({
      q: "matchday knit टॉप",
      category: "outerwear",
      collection: "field-essentials",
      attrs: [
        { code: "color", values: ["black"] },
        { code: "size", values: ["l", "m", "s"] },
      ],
      minPricePaise: 100000,
      maxPricePaise: 300000,
      sort: "PRICE_ASC",
      cursor: null,
      limit: null,
    });

    const serialized = serializeCatalogStateToSearchParams(parsed.state).toString();
    expect(serialized).toBe(
      "q=matchday+knit+%E0%A4%9F%E0%A5%89%E0%A4%AA&collection=field-essentials&category=outerwear&attr=color%3Ablack&attr=size%3Al%2Cm%2Cs&minPrice=100000&maxPrice=300000&sort=PRICE_ASC",
    );

    const roundTrip = parseCatalogSearchParams(serialized);
    expect(roundTrip.state).toEqual(parsed.state);
  });

  it("rejects tenant overrides, unsupported availability filters, invalid sorts, reversed price ranges, malformed encoding, and oversized inputs safely", () => {
    const parsed = parseCatalogSearchParams({
      tenantId: "00000000-0000-0000-0000-000000000001",
      "X-Tenant-Id": "evil",
      availability: "in-stock",
      inStock: "true",
      sort: "POPULARITY",
      minPrice: "500000",
      maxPrice: "100000",
      category: "Bad Slug!",
      collection: "field-essentials",
      attr: ["broken", "valid_attr:one"],
      cursor: "bad cursor with spaces",
      limit: "999",
      unknownParam: "raw-ignored",
    });

    const codes = parsed.invalidParams.map((p) => p.code);
    expect(codes).toContain("TENANT_OVERRIDE_BLOCKED");
    expect(codes).toContain("UNSUPPORTED_FILTER");
    expect(codes).toContain("INVALID_SORT");
    expect(codes).toContain("INVALID_PRICE_RANGE");
    expect(codes).toContain("INVALID_SLUG");
    expect(codes).toContain("INVALID_ATTRIBUTE");
    expect(codes).toContain("INVALID_CURSOR");
    expect(codes).toContain("INVALID_LIMIT");
    expect(codes).toContain("UNSUPPORTED_PARAM");
    expect(parsed.hasInvalidCursorParam).toBe(true);
    // Preserves valid unrelated filters while dropping malformed ones
    expect(parsed.state.collection).toBe("field-essentials");
    expect(parsed.state.attrs).toEqual([{ code: "valid_attr", values: ["one"] }]);
    expect(parsed.state.sort).toBe("NEWEST");
    expect(parsed.state.minPricePaise).toBeNull();
    expect(parsed.state.maxPricePaise).toBeNull();
    expect(parsed.state.cursor).toBeNull();

    const relevanceWithoutQuery = parseCatalogSearchParams("?sort=RELEVANCE");
    expect(relevanceWithoutQuery.state.sort).toBe("NEWEST");
    expect(relevanceWithoutQuery.invalidParams[0]?.code).toBe("SORT_REQUIRES_QUERY");

    const malformedEncoding = parseCatalogSearchParams("?q=%E0%A4%A");
    expect(malformedEncoding.invalidParams[0]?.code).toBe("INVALID_QUERY");
    expect(malformedEncoding.state).toEqual(EMPTY_CATALOG_STATE);

    const longQuery = parseCatalogSearchParams(`?q=${"a".repeat(121)}`);
    expect(longQuery.invalidParams[0]?.code).toBe("INVALID_QUERY");
    expect(longQuery.state.q).toBeNull();
  });

  it("caps attribute group and value counts according to backend bounds and preserves state transitions", () => {
    const manyAttrs = Array.from({ length: 12 }, (_, idx) => `attr_${idx}:val_1,val_2`);
    const parsed = parseCatalogSearchParams({ attr: manyAttrs });
    expect(parsed.state.attrs.length).toBeLessThanOrEqual(10);
    expect(parsed.invalidParams.some((p) => p.code === "TOO_MANY_ATTRIBUTES")).toBe(true);

    const withCursor = withCatalogCursor(
      { ...EMPTY_CATALOG_STATE, collection: "matchday-essentials", sort: "PRICE_ASC" },
      "opaqueCursorToken==",
    );
    expect(withCursor.cursor).toBe("opaqueCursorToken==");

    // Changing filter or sort always clears stale pagination cursor while preserving other filters
    const updatedSort = applyCatalogFilterPatch(withCursor, { sort: "PRICE_DESC" });
    expect(updatedSort.cursor).toBeNull();
    expect(updatedSort.collection).toBe("matchday-essentials");

    const toggled = toggleAttributeFilterValue(updatedSort, "fit", "regular");
    expect(toggled.attrs).toEqual([{ code: "fit", values: ["regular"] }]);
    expect(toggled.collection).toBe("matchday-essentials");

    const href = buildCatalogHref("/products", toggled);
    expect(href).toBe(
      "/products?collection=matchday-essentials&attr=fit%3Aregular&sort=PRICE_DESC",
    );

    const facets = buildCatalogFacetModel(
      {
        ...KITROOM_CONFIG_FIXTURE,
        filterableAttributes: [
          {
            code: "fit",
            label: "Fit",
            type: "SELECT",
            variantAxis: false,
            values: [{ code: "regular", label: "Regular Fit", sortOrder: 1 }],
          },
        ],
      },
      (KITROOM_COLLECTIONS_PAGE_FIXTURE.items ?? [])
        .map(adaptCollectionCard)
        .filter((c): c is NonNullable<typeof c> => c !== null),
    );
    expect(facets.availabilitySupported).toBe(false);

    const chips = buildActiveFilterChips(toggled, facets);
    expect(chips.map((c) => c.label)).toEqual([
      "Collection: Matchday Essentials",
      "Fit: Regular Fit",
    ]);

    const afterRemove = removeCatalogFilterChip(toggled, chips[1]!);
    expect(afterRemove.attrs).toEqual([]);
    expect(afterRemove.collection).toBe("matchday-essentials");

    const afterClear = clearAllCatalogFilters(toggled);
    expect(afterClear.collection).toBeNull();
    expect(afterClear.attrs).toEqual([]);
    expect(afterClear.sort).toBe("PRICE_DESC");
  });

  it("derives independent facets per tenant and limits relevance sorting to search queries", () => {
    expect(getAvailableSortOptions(false).map((s) => s.value)).toEqual([
      "NEWEST",
      "PRICE_ASC",
      "PRICE_DESC",
    ]);
    expect(getAvailableSortOptions(true).map((s) => s.value)).toContain("RELEVANCE");

    const loomFacets = buildCatalogFacetModel(
      LOOMCRAFT_CONFIG_FIXTURE,
      (LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE.items ?? [])
        .map(adaptCollectionCard)
        .filter((c): c is NonNullable<typeof c> => c !== null),
    );
    expect(loomFacets.collections.map((c) => c.code)).toEqual(["heritage-weave"]);
    expect(loomFacets.attributes).toEqual([]);
  });
});
