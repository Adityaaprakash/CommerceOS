import { render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { CollectionDetailView } from "../components/catalog/CollectionDetailView";
import { CollectionsIndexView } from "../components/catalog/CollectionsIndexView";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { adaptCollectionCard, adaptProductCard } from "../lib/storefront/presentation";
import {
  EMPTY_COLLECTION_DETAIL_FIXTURE,
  KITROOM_COLLECTION_DETAIL_FIXTURE,
  KITROOM_COLLECTIONS_PAGE_FIXTURE,
  KITROOM_CONFIG_FIXTURE,
  KITROOM_MEDIA_ID_1,
  LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE,
  LOOMCRAFT_CONFIG_FIXTURE,
  LOOMCRAFT_PRODUCT_FIXTURE,
} from "./fixtures/storefront-fixtures";

vi.mock("next/navigation", () => ({
  notFound: () => {
    throw new Error("NEXT_NOT_FOUND");
  },
  useSearchParams: () => new URLSearchParams(),
  useRouter: () => ({
    push: () => {},
    replace: () => {},
    refresh: () => {},
    prefetch: () => {},
    back: () => {},
    forward: () => {},
  }),
}));

describe("Storefront 8B.3 collections index and detail views", () => {
  it("renders CollectionsIndexView with breadcrumbs, published collections, and continuation CTA", () => {
    const collections = KITROOM_COLLECTIONS_PAGE_FIXTURE.items!.map(adaptCollectionCard).filter(
      (x): x is NonNullable<typeof x> => x !== null,
    );

    render(
      <PublishedStorefrontShell
        config={KITROOM_CONFIG_FIXTURE}
        resolvedHost="kitroom.commerceos.local"
        session={{
          status: "AUTHENTICATED",
          shopper: {
            displayName: "Asha QA",
            emailMasked: "a***@kitroom.example",
            emailVerified: true,
          },
        }}
      >
        <CollectionsIndexView
          brandName="Kitroom Apparel"
          tagline="Performance training apparel."
          collections={collections}
          hasMore
          nextCursor="cur_next_123"
        />
      </PublishedStorefrontShell>,
    );

    expect(screen.getByRole("navigation", { name: "Breadcrumb" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Home" })).toHaveAttribute("href", "/");
    expect(screen.getByRole("heading", { level: 1, name: "Collections" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /Matchday Essentials/i })).toHaveAttribute(
      "href",
      "/collections/matchday-essentials",
    );
    expect(screen.getByRole("link", { name: "More collections" })).toHaveAttribute(
      "href",
      "/collections?cursor=cur_next_123",
    );
    expect(screen.getByText("Asha QA")).toBeInTheDocument();
  });

  it("renders empty collections index cleanly when merchant has zero published collections", () => {
    render(<CollectionsIndexView brandName="Empty Store" collections={[]} />);
    expect(screen.getByText("No collections published yet")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Return to home" })).toHaveAttribute("href", "/");
  });

  it("renders CollectionDetailView with Home / Collections / Collection breadcrumb and products", () => {
    const collection = adaptCollectionCard(KITROOM_COLLECTION_DETAIL_FIXTURE)!;
    const products = KITROOM_COLLECTION_DETAIL_FIXTURE.products!.map(adaptProductCard).filter(
      (x): x is NonNullable<typeof x> => x !== null,
    );

    render(
      <CollectionDetailView
        collection={collection}
        products={products}
        hasMore
        nextCursor="prod_cursor_2"
      />,
    );

    const breadcrumb = screen.getByRole("navigation", { name: "Breadcrumb" });
    expect(breadcrumb).toHaveTextContent("Home/Collections/Matchday Essentials");
    expect(screen.getByRole("link", { name: "Collections" })).toHaveAttribute(
      "href",
      "/collections",
    );
    expect(
      screen.getByRole("heading", { level: 1, name: "Matchday Essentials" }),
    ).toBeInTheDocument();
    expect(screen.getByAltText("Pro Training Knit Top front view")).toHaveAttribute(
      "src",
      `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
    );
    expect(screen.getByText("₹1,999.00")).toBeInTheDocument();
    expect(screen.getByText("From ₹2,999.00")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Load more items" })).toHaveAttribute(
      "href",
      "/collections/matchday-essentials?cursor=prod_cursor_2",
    );
  });

  it("renders empty published collection detail cleanly without fabricating items", () => {
    const collection = adaptCollectionCard(EMPTY_COLLECTION_DETAIL_FIXTURE)!;
    render(<CollectionDetailView collection={collection} products={[]} />);

    expect(
      screen.getByRole("heading", { level: 1, name: "Training Camp Archive" }),
    ).toBeInTheDocument();
    expect(screen.getByText("No published products in this collection yet")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Browse all collections" })).toHaveAttribute(
      "href",
      "/collections",
    );
  });

  it("renders Loomcraft collection detail completely free of Kitroom assumptions", () => {
    const loomCol = adaptCollectionCard(LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE.items![0])!;
    const loomProd = adaptProductCard(LOOMCRAFT_PRODUCT_FIXTURE)!;

    render(
      <PublishedStorefrontShell
        config={LOOMCRAFT_CONFIG_FIXTURE}
        resolvedHost="loomcraft.commerceos.local"
      >
        <CollectionDetailView collection={loomCol} products={[loomProd]} />
      </PublishedStorefrontShell>,
    );

    expect(screen.getByRole("heading", { level: 1, name: "Heritage Weave" })).toBeInTheDocument();
    expect(screen.getByText("Heavyweight Market Tote")).toBeInTheDocument();
    expect(screen.getByText("₹1,450.00")).toBeInTheDocument();
    expect(screen.queryByText(/kitroom/i)).not.toBeInTheDocument();
  });
});
