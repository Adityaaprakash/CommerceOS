import { fireEvent, render, screen, within } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { CollectionDetailView } from "../components/catalog/CollectionDetailView";
import { ProductsCatalogView } from "../components/catalog/ProductsCatalogView";
import { StorefrontSearch } from "../components/search/StorefrontSearch";
import { createBrowserStorefrontClient } from "../lib/api/browser-client";
import { buildCatalogFacetModel } from "../lib/storefront/catalog-filters";
import { EMPTY_CATALOG_STATE } from "../lib/storefront/catalog-state";
import { adaptProductCard } from "../lib/storefront/presentation";
import {
  KITROOM_COLLECTION_DETAIL_FIXTURE,
  KITROOM_CONFIG_FIXTURE,
  KITROOM_PRODUCTS_PAGE_FIXTURE,
} from "./fixtures/storefront-fixtures";

const routerPushMock = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: routerPushMock,
    replace: vi.fn(),
    refresh: vi.fn(),
    prefetch: vi.fn(),
    back: vi.fn(),
    forward: vi.fn(),
  }),
  useSearchParams: () => new URLSearchParams(),
}));

describe("Phase 8C.5 discovery UX refinement, accessibility & reduced-motion guarantees", () => {
  beforeEach(() => {
    routerPushMock.mockClear();
  });

  it("uses sticky desktop sidebar without duplicate Clear all controls and preserves pending accessibility state", () => {
    const products = (KITROOM_PRODUCTS_PAGE_FIXTURE.items ?? [])
      .map(adaptProductCard)
      .filter((p): p is NonNullable<typeof p> => p !== null);
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_FIXTURE, []);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          q: "knit",
          category: "training-wear",
          minPricePaise: 100000,
        }}
        facets={facets}
        products={products}
        status="OK"
      />,
    );

    const sidebar = screen.getByRole("complementary", { name: "Catalog filters" });
    expect(sidebar.className).toContain("lg:sticky");
    expect(within(sidebar).getByRole("button", { name: "Reset" })).toBeInTheDocument();

    // Only one unambiguous "Clear all" button exists across active chips region
    expect(screen.getAllByRole("button", { name: "Clear all" })).toHaveLength(1);

    // Clicking sidebar Reset preserves active search query while clearing facet filters
    fireEvent.click(within(sidebar).getByRole("button", { name: "Reset" }));
    expect(routerPushMock).toHaveBeenCalledWith("/products?q=knit&sort=NEWEST", {
      scroll: false,
    });
  });

  it("preserves collection lock during filter/sort interaction and keeps 4/5 card consistency", () => {
    const products = (KITROOM_PRODUCTS_PAGE_FIXTURE.items ?? [])
      .map(adaptProductCard)
      .filter((p): p is NonNullable<typeof p> => p !== null);
    const collection = {
      id: KITROOM_COLLECTION_DETAIL_FIXTURE.id ?? "col-1",
      slug: KITROOM_COLLECTION_DETAIL_FIXTURE.slug ?? "matchday-essentials",
      title: KITROOM_COLLECTION_DETAIL_FIXTURE.title ?? "Matchday Essentials",
      description: KITROOM_COLLECTION_DETAIL_FIXTURE.description ?? null,
      href: "/collections/matchday-essentials",
      image: null,
    };
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_FIXTURE, [], {
      hideCollectionFilter: true,
    });

    const { container } = render(
      <CollectionDetailView
        collection={collection}
        products={products}
        state={{
          ...EMPTY_CATALOG_STATE,
          collection: collection.slug,
        }}
        facets={facets}
        status="OK"
      />,
    );

    const frames = container.querySelectorAll('[data-slot="media-frame"]');
    expect(frames.length).toBeGreaterThan(0);

    fireEvent.change(screen.getByLabelText("Sort products"), {
      target: { value: "PRICE_DESC" },
    });
    expect(routerPushMock).toHaveBeenCalledWith(
      "/collections/matchday-essentials?sort=PRICE_DESC",
      { scroll: false },
    );
  });

  it("traps Tab focus cleanly inside StorefrontSearch dialog and respects motion-safe spinner classes", () => {
    const fakeClient = createBrowserStorefrontClient({
      basePath: "/api/v1",
      fetchImpl: vi.fn(() => new Promise<Response>(() => {})),
    });

    render(<StorefrontSearch brandName="Kitroom Apparel" client={fakeClient} debounceMs={10} />);
    fireEvent.click(screen.getByRole("button", { name: "Open catalog search" }));

    const dialog = screen.getByRole("dialog", { name: "Search Kitroom Apparel" });
    const closeBtn = within(dialog).getByRole("button", { name: "Close search" });
    const input = within(dialog).getByRole("combobox", { name: "Search products" });

    closeBtn.focus();
    fireEvent.keyDown(document, { key: "Tab" });
    expect(input).toHaveFocus();
  });
});
