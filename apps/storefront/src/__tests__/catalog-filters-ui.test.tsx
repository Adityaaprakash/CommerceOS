import { fireEvent, render, screen, within } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { StorefrontConfigResponse } from "@commerceos/api-client";
import { CollectionDetailView } from "../components/catalog/CollectionDetailView";
import { ProductsCatalogView } from "../components/catalog/ProductsCatalogView";
import { buildCatalogFacetModel } from "../lib/storefront/catalog-filters";
import { EMPTY_CATALOG_STATE } from "../lib/storefront/catalog-state";
import { adaptCollectionCard, adaptProductCard } from "../lib/storefront/presentation";
import {
  KITROOM_COLLECTION_DETAIL_FIXTURE,
  KITROOM_COLLECTIONS_PAGE_FIXTURE,
  KITROOM_PRODUCTS_PAGE_FIXTURE,
  LOOMCRAFT_PRODUCTS_PAGE_FIXTURE,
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
}));

const KITROOM_CONFIG_WITH_ATTRS: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom Apparel",
    legalName: "Kitroom Apparel Pvt. Ltd.",
    supportEmail: "hello@kitroom.example",
  },
  theme: {
    id: "1",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 1,
    settings: {
      brandName: "Kitroom Apparel",
      accentColor: "#171717",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [{ label: "Catalog", href: "/products" }],
      footer: { tagline: "Matchday gear and apparel", showPolicyLinks: true },
    },
  },
  publishedPageSlugs: ["about"],
  categories: [
    { id: "cat-1", slug: "training-apparel", title: "Apparel", depth: 0, sortOrder: 0 },
    { id: "cat-2", slug: "outerwear", title: "Outerwear", depth: 0, sortOrder: 1 },
  ],
  filterableAttributes: [
    {
      code: "fit",
      label: "Fit",
      type: "SELECT",
      variantAxis: false,
      values: [
        { code: "athletic", label: "Athletic" },
        { code: "regular", label: "Regular" },
      ],
    },
    {
      code: "material",
      label: "Material",
      type: "SELECT",
      variantAxis: false,
      values: [
        { code: "technical_knit", label: "Technical Knit" },
        { code: "ripstop_woven", label: "Ripstop Woven" },
      ],
    },
  ],
};

const LOOMCRAFT_CONFIG_WITH_ATTRS: StorefrontConfigResponse = {
  merchant: {
    slug: "loomcraft",
    displayName: "Loomcraft Goods",
    legalName: "Loomcraft Textiles Pvt. Ltd.",
    supportEmail: "care@loomcraft.example",
  },
  theme: {
    id: "2",
    presetCode: "ATELIER_WARM",
    revision: 1,
    settings: {
      brandName: "Loomcraft Goods",
      accentColor: "#0F4C5C",
      onAccentColor: "#FFFFFF",
      fontPreset: "SERIF",
      layoutPreset: "EDITORIAL",
      navigation: [{ label: "Catalog", href: "/products" }],
      footer: { tagline: "Heavyweight canvas & woven goods", showPolicyLinks: true },
    },
  },
  publishedPageSlugs: ["about"],
  categories: [
    { id: "cat-l1", slug: "carry-goods", title: "Carry Goods", depth: 0, sortOrder: 0 },
    { id: "cat-l2", slug: "home-textiles", title: "Home Textiles", depth: 0, sortOrder: 1 },
  ],
  filterableAttributes: [
    {
      code: "craft",
      label: "Craft",
      type: "SELECT",
      variantAxis: false,
      values: [
        { code: "hand_loomed", label: "Hand Loomed" },
        { code: "stonewashed", label: "Stonewashed" },
      ],
    },
    {
      code: "finish",
      label: "Finish",
      type: "SELECT",
      variantAxis: false,
      values: [
        { code: "raw_canvas", label: "Raw Canvas" },
        { code: "slub_weave", label: "Slub Weave" },
      ],
    },
  ],
};

const KITROOM_COLLECTIONS = (KITROOM_COLLECTIONS_PAGE_FIXTURE.items ?? [])
  .map((item) => adaptCollectionCard(item))
  .filter((c): c is NonNullable<typeof c> => c !== null);

const KITROOM_PRODUCTS = (KITROOM_PRODUCTS_PAGE_FIXTURE.items ?? [])
  .map(adaptProductCard)
  .filter((p): p is NonNullable<typeof p> => p !== null);

const LOOMCRAFT_PRODUCTS = (LOOMCRAFT_PRODUCTS_PAGE_FIXTURE.items ?? [])
  .map(adaptProductCard)
  .filter((p): p is NonNullable<typeof p> => p !== null);

describe("Phase 8C.3 faceted filters, sorting, active chips, and mobile drawer", () => {
  beforeEach(() => {
    routerPushMock.mockClear();
  });

  it("renders real tenant collections, categories, price inputs, and dynamic attributes while omitting fabricated availability", () => {
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_WITH_ATTRS, KITROOM_COLLECTIONS);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={EMPTY_CATALOG_STATE}
        facets={facets}
        products={KITROOM_PRODUCTS}
        status="OK"
      />,
    );

    const sidebar = screen.getByRole("complementary", { name: "Catalog filters" });
    expect(within(sidebar).getByText("Collections")).toBeInTheDocument();
    expect(within(sidebar).getByLabelText("Matchday Essentials")).toBeInTheDocument();
    expect(within(sidebar).getByText("Categories")).toBeInTheDocument();
    expect(within(sidebar).getByLabelText("Apparel")).toBeInTheDocument();
    expect(within(sidebar).getByText("Fit")).toBeInTheDocument();
    expect(within(sidebar).getByLabelText("Athletic")).toBeInTheDocument();
    expect(within(sidebar).getByText("Material")).toBeInTheDocument();
    expect(within(sidebar).getByLabelText("Ripstop Woven")).toBeInTheDocument();
    expect(within(sidebar).queryByText(/in stock/i)).not.toBeInTheDocument();
  });

  it("renders Loomcraft-specific attributes independently without Kitroom labels", () => {
    const facets = buildCatalogFacetModel(LOOMCRAFT_CONFIG_WITH_ATTRS, []);

    render(
      <ProductsCatalogView
        brandName="Loomcraft Goods"
        state={EMPTY_CATALOG_STATE}
        facets={facets}
        products={LOOMCRAFT_PRODUCTS}
        status="OK"
      />,
    );

    const sidebar = screen.getByRole("complementary", { name: "Catalog filters" });
    expect(within(sidebar).getByText("Craft")).toBeInTheDocument();
    expect(within(sidebar).getByLabelText("Hand Loomed")).toBeInTheDocument();
    expect(within(sidebar).getByText("Finish")).toBeInTheDocument();
    expect(within(sidebar).getByLabelText("Raw Canvas")).toBeInTheDocument();
    expect(within(sidebar).queryByText("Fit")).not.toBeInTheDocument();
    expect(within(sidebar).queryByText("Collections")).not.toBeInTheDocument();
  });

  it("hides RELEVANCE sort without search query and resets stale cursor on sort or attribute toggle", () => {
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_WITH_ATTRS, KITROOM_COLLECTIONS);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          category: "training-apparel",
          cursor: "stale_cursor_token",
        }}
        facets={facets}
        products={KITROOM_PRODUCTS}
        status="OK"
      />,
    );

    const sortSelect = screen.getByLabelText("Sort products") as HTMLSelectElement;
    expect(
      within(sortSelect).queryByRole("option", { name: "Most relevant" }),
    ).not.toBeInTheDocument();

    fireEvent.change(sortSelect, { target: { value: "PRICE_ASC" } });
    expect(routerPushMock).toHaveBeenLastCalledWith(
      "/products?category=training-apparel&sort=PRICE_ASC",
      { scroll: false },
    );

    const sidebar = screen.getByRole("complementary", { name: "Catalog filters" });
    fireEvent.click(within(sidebar).getByLabelText("Athletic"));
    expect(routerPushMock).toHaveBeenLastCalledWith(
      "/products?category=training-apparel&attr=fit%3Aathletic",
      { scroll: false },
    );
  });

  it("shows RELEVANCE sort when search query is present and validates price range boundaries", () => {
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_WITH_ATTRS, KITROOM_COLLECTIONS);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          q: "knit",
          cursor: "stale_cursor",
        }}
        facets={facets}
        products={KITROOM_PRODUCTS}
        status="OK"
      />,
    );

    const sortSelect = screen.getByLabelText("Sort products");
    expect(within(sortSelect).getByRole("option", { name: "Most relevant" })).toBeInTheDocument();

    const sidebar = screen.getByRole("complementary", { name: "Catalog filters" });
    const minInput = within(sidebar).getByLabelText("Minimum price in INR");
    const maxInput = within(sidebar).getByLabelText("Maximum price in INR");

    fireEvent.change(minInput, { target: { value: "3000" } });
    fireEvent.change(maxInput, { target: { value: "1000" } });
    fireEvent.click(within(sidebar).getByRole("button", { name: "Apply price" }));

    expect(
      within(sidebar).getByText("Minimum price cannot exceed maximum price."),
    ).toBeInTheDocument();
    expect(routerPushMock).not.toHaveBeenCalled();

    fireEvent.change(minInput, { target: { value: "0" } });
    fireEvent.change(maxInput, { target: { value: "2500.50" } });
    fireEvent.click(within(sidebar).getByRole("button", { name: "Apply price" }));

    expect(routerPushMock).toHaveBeenCalledWith(
      "/products?q=knit&minPrice=0&maxPrice=250050&sort=NEWEST",
      {
        scroll: false,
      },
    );
  });

  it("renders removable active filter chips and clears all filters without losing sort/query", () => {
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_WITH_ATTRS, KITROOM_COLLECTIONS);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          category: "training-apparel",
          attrs: [{ code: "fit", values: ["athletic"] }],
          minPricePaise: 100000,
          maxPricePaise: 300000,
          sort: "PRICE_DESC",
        }}
        facets={facets}
        products={KITROOM_PRODUCTS}
        status="OK"
      />,
    );

    const chipsRegion = screen.getByRole("region", { name: "Active catalog filters" });
    fireEvent.click(
      within(chipsRegion).getByRole("button", { name: "Remove filter: Fit: Athletic" }),
    );
    expect(routerPushMock).toHaveBeenLastCalledWith(
      "/products?category=training-apparel&minPrice=100000&maxPrice=300000&sort=PRICE_DESC",
      { scroll: false },
    );

    fireEvent.click(within(chipsRegion).getByRole("button", { name: "Clear all" }));
    expect(routerPushMock).toHaveBeenLastCalledWith("/products?sort=PRICE_DESC", {
      scroll: false,
    });
  });

  it("stages draft filters inside MobileFilterDrawer, discards on Cancel, and commits atomically on Apply", () => {
    const facets = buildCatalogFacetModel(KITROOM_CONFIG_WITH_ATTRS, KITROOM_COLLECTIONS);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          category: "training-apparel",
          cursor: "page_2_cursor",
        }}
        facets={facets}
        products={KITROOM_PRODUCTS}
        status="OK"
      />,
    );

    // Trigger shows count badge for 1 active category filter
    const trigger = screen.getByRole("button", { name: /Filters/i });
    fireEvent.click(trigger);

    const dialog = screen.getByRole("dialog", { name: "Filters" });
    expect(within(dialog).getByLabelText("Apparel")).toBeChecked();

    // Edit draft inside drawer -> must NOT call routerPush yet
    fireEvent.click(within(dialog).getByLabelText("Athletic"));
    fireEvent.change(within(dialog).getByLabelText("Minimum price in INR"), {
      target: { value: "500" },
    });
    expect(routerPushMock).not.toHaveBeenCalled();

    // Cancel discards unapplied draft edits
    fireEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(routerPushMock).not.toHaveBeenCalled();

    // Reopen drawer -> draft was reset cleanly to applied URL state
    fireEvent.click(screen.getByRole("button", { name: /Filters/i }));
    const reopenedDialog = screen.getByRole("dialog", { name: "Filters" });
    expect(within(reopenedDialog).getByLabelText("Athletic")).not.toBeChecked();

    // Make invalid price -> stays open with error
    fireEvent.change(within(reopenedDialog).getByLabelText("Minimum price in INR"), {
      target: { value: "-10" },
    });
    fireEvent.click(within(reopenedDialog).getByRole("button", { name: "Apply filters" }));
    expect(screen.getByRole("dialog", { name: "Filters" })).toBeInTheDocument();
    expect(within(reopenedDialog).getByRole("alert")).toBeInTheDocument();
    expect(routerPushMock).not.toHaveBeenCalled();

    // Fix price, select Athletic, and apply -> closes drawer and commits single canonical URL
    fireEvent.change(within(reopenedDialog).getByLabelText("Minimum price in INR"), {
      target: { value: "1000" },
    });
    fireEvent.click(within(reopenedDialog).getByLabelText("Athletic"));
    fireEvent.click(within(reopenedDialog).getByRole("button", { name: "Apply filters" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(routerPushMock).toHaveBeenCalledWith(
      "/products?category=training-apparel&attr=fit%3Aathletic&minPrice=100000",
      { scroll: false },
    );
  });

  it("keeps collection locked on /collections/[slug] and offers clear-filters recovery when zero items match", () => {
    const collection = {
      id: KITROOM_COLLECTION_DETAIL_FIXTURE.id ?? "col-k-1",
      slug: KITROOM_COLLECTION_DETAIL_FIXTURE.slug ?? "matchday-essentials",
      title: KITROOM_COLLECTION_DETAIL_FIXTURE.title ?? "Matchday Essentials",
      description: KITROOM_COLLECTION_DETAIL_FIXTURE.description ?? null,
      href: `/collections/${KITROOM_COLLECTION_DETAIL_FIXTURE.slug ?? "matchday-essentials"}`,
      image: null,
    };
    const lockedFacets = buildCatalogFacetModel(KITROOM_CONFIG_WITH_ATTRS, KITROOM_COLLECTIONS, {
      hideCollectionFilter: true,
    });

    render(
      <CollectionDetailView
        collection={collection}
        products={[]}
        state={{
          ...EMPTY_CATALOG_STATE,
          collection: collection.slug,
          category: "outerwear",
        }}
        facets={lockedFacets}
        status="OK"
      />,
    );

    const sidebar = screen.getByRole("complementary", { name: "Catalog filters" });
    expect(within(sidebar).queryByText("Collections")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Remove Collection/i })).not.toBeInTheDocument();
    expect(screen.getByText("No matching products in this collection")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Clear filters" })).toHaveAttribute(
      "href",
      "/collections/matchday-essentials",
    );

    fireEvent.change(screen.getByLabelText("Sort products"), {
      target: { value: "PRICE_ASC" },
    });
    expect(routerPushMock).toHaveBeenCalledWith(
      "/collections/matchday-essentials?category=outerwear&sort=PRICE_ASC",
      { scroll: false },
    );
  });
});
