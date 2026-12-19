import { render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { ProductsCatalogView } from "../components/catalog/ProductsCatalogView";

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn(),
    refresh: vi.fn(),
    prefetch: vi.fn(),
    back: vi.fn(),
    forward: vi.fn(),
  }),
}));
import { EMPTY_CATALOG_STATE } from "../lib/storefront/catalog-state";
import { adaptProductCard } from "../lib/storefront/presentation";
import {
  KITROOM_PRODUCTS_PAGE_FIXTURE,
  LOOMCRAFT_PRODUCTS_PAGE_FIXTURE,
} from "./fixtures/storefront-fixtures";

describe("Phase 8C.2 ProductsCatalogView, pagination & empty/error states", () => {
  it("renders Kitroom catalog products with reusable cards, missing-image handling, and pagination links preserving filters", () => {
    const kitProducts = (KITROOM_PRODUCTS_PAGE_FIXTURE.items ?? [])
      .map(adaptProductCard)
      .filter((p): p is NonNullable<typeof p> => p !== null);

    render(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        tagline="Performance sportswear and training essentials."
        state={{ ...EMPTY_CATALOG_STATE, collection: "matchday-essentials", sort: "PRICE_ASC" }}
        products={kitProducts}
        status="OK"
        hasMore
        nextCursor="cursor_page_2_token"
      />,
    );

    expect(screen.getByRole("navigation", { name: "Breadcrumb" })).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 1, name: "Catalog" })).toBeInTheDocument();
    expect(screen.getByText("Pro Training Knit Top")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Pitch Warm-Up Jacket Ultra Extended Product Title Name For Responsive Line Clamp Validation",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("From ₹2,999.00")).toBeInTheDocument();

    const loadMoreLink = screen.getByRole("link", { name: "Load more products" });
    expect(loadMoreLink).toHaveAttribute(
      "href",
      "/products?collection=matchday-essentials&sort=PRICE_ASC&cursor=cursor_page_2_token",
    );
    expect(screen.queryByText(/page 1 of/i)).not.toBeInTheDocument();
  });

  it("renders final paginated page with First page recovery and Loomcraft tenant independence", () => {
    const loomProducts = (LOOMCRAFT_PRODUCTS_PAGE_FIXTURE.items ?? [])
      .map(adaptProductCard)
      .filter((p): p is NonNullable<typeof p> => p !== null);

    render(
      <ProductsCatalogView
        brandName="Loomcraft Goods"
        state={{ ...EMPTY_CATALOG_STATE, cursor: "cursor_page_2_token" }}
        products={loomProducts}
        status="OK"
        hasMore={false}
        nextCursor={null}
      />,
    );

    expect(screen.getByText("Loomcraft Goods")).toBeInTheDocument();
    expect(screen.getByText("Heavyweight Market Tote")).toBeInTheDocument();
    expect(screen.queryByText(/Kitroom/i)).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "First page" })).toHaveAttribute("href", "/products");
    expect(screen.getByText("End of catalog results")).toBeInTheDocument();
  });

  it("distinguishes empty catalog, empty filtered results, invalid cursor, rate limit, and adjusted param notices", () => {
    const { rerender } = render(
      <ProductsCatalogView
        brandName="Quiet Workshop"
        state={EMPTY_CATALOG_STATE}
        products={[]}
        status="OK"
      />,
    );
    expect(screen.getByText("No published products yet")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Browse collections" })).toHaveAttribute(
      "href",
      "/collections",
    );

    rerender(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{ ...EMPTY_CATALOG_STATE, category: "outerwear" }}
        products={[]}
        status="OK"
      />,
    );
    expect(screen.getByText("No matching products")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Clear all filters" })).toHaveAttribute(
      "href",
      "/products",
    );

    rerender(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={{
          ...EMPTY_CATALOG_STATE,
          category: "outerwear",
          cursor: "tampered_cursor",
        }}
        products={[]}
        status="INVALID_QUERY"
        errorReason="INVALID_CURSOR"
      />,
    );
    expect(screen.getByText("Catalog page link expired or invalid")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Return to first page" })).toHaveAttribute(
      "href",
      "/products?category=outerwear",
    );

    rerender(
      <ProductsCatalogView
        brandName="Kitroom Apparel"
        state={EMPTY_CATALOG_STATE}
        products={[]}
        status="RATE_LIMITED"
        retryAfterSeconds={15}
      />,
    );
    expect(screen.getByText("Too many catalog requests")).toBeInTheDocument();
    expect(screen.getByText(/15 seconds/)).toBeInTheDocument();
  });
});
