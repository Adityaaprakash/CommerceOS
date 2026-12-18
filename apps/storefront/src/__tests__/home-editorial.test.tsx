import { render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { PublishedStorefrontShell } from "../components/PublishedStorefrontShell";
import { CollectionCard } from "../components/catalog/CollectionCard";
import { ProductCard } from "../components/catalog/ProductCard";
import { StorefrontHome } from "../components/home/StorefrontHome";
import {
  adaptCollectionCard,
  adaptPageSections,
  adaptProductCard,
  resolveFallbackHeroFromConfig,
} from "../lib/storefront/presentation";
import {
  EMPTY_MERCHANT_CONFIG_FIXTURE,
  KITROOM_COLLECTIONS_PAGE_FIXTURE,
  KITROOM_CONFIG_FIXTURE,
  KITROOM_HOME_PAGE_FIXTURE,
  KITROOM_MEDIA_ID_1,
  KITROOM_PRODUCTS_PAGE_FIXTURE,
  LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE,
  LOOMCRAFT_CONFIG_FIXTURE,
  LOOMCRAFT_HOME_PAGE_FIXTURE,
  LOOMCRAFT_PRODUCTS_PAGE_FIXTURE,
  PRODUCT_MISSING_IMAGE_AND_RANGE_FIXTURE,
  PRODUCT_WITH_COMPARE_AT_FIXTURE,
} from "./fixtures/storefront-fixtures";

describe("Storefront 8B.2 reusable ProductCard and CollectionCard primitives", () => {
  it("renders valid image, INR exact & compare-at price, and category label on ProductCard", () => {
    const model = adaptProductCard(PRODUCT_WITH_COMPARE_AT_FIXTURE)!;
    render(<ProductCard product={model} priorityImage />);

    const link = screen.getByRole("link", { name: /Pro Training Knit Top/i });
    expect(link).toHaveAttribute("href", "/products/pro-training-top");
    expect(screen.getByAltText("Pro Training Knit Top front view")).toHaveAttribute(
      "src",
      `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
    );
    expect(screen.getByText("₹1,999.00")).toBeInTheDocument();
    expect(screen.getByText("₹2,499.00")).toBeInTheDocument();
    expect(screen.getByText("Training Wear")).toBeInTheDocument();
  });

  it("renders missing-image fallback and From-range pricing cleanly for long product names", () => {
    const model = adaptProductCard(PRODUCT_MISSING_IMAGE_AND_RANGE_FIXTURE)!;
    render(<ProductCard product={model} />);

    expect(screen.getByText("Image unavailable")).toBeInTheDocument();
    expect(screen.getByText("From ₹2,999.00")).toBeInTheDocument();
    expect(
      screen.getByRole("heading", {
        level: 3,
        name: PRODUCT_MISSING_IMAGE_AND_RANGE_FIXTURE.title,
      }),
    ).toBeInTheDocument();
  });

  it("renders CollectionCard cleanly with validated slug link", () => {
    const model = adaptCollectionCard(KITROOM_COLLECTIONS_PAGE_FIXTURE.items![0])!;
    render(<CollectionCard collection={model} />);
    const link = screen.getByRole("link", { name: /Matchday Essentials/i });
    expect(link).toHaveAttribute("href", "/collections/matchday-essentials");
    expect(screen.getByText("Technical shirts and sideline outerwear.")).toBeInTheDocument();
  });
});

describe("Storefront 8B.2 editorial homepage and multi-tenant branding", () => {
  it("renders Kitroom and Loomcraft independently with zero cross-tenant bleed and preserves CSP nonce", () => {
    const kitModel = {
      pageTitle: "Kitroom Apparel",
      seoTitle: null,
      seoDescription: null,
      sections: adaptPageSections(KITROOM_HOME_PAGE_FIXTURE),
      featuredCollections: KITROOM_COLLECTIONS_PAGE_FIXTURE.items!.map(adaptCollectionCard).filter(
        (x): x is NonNullable<typeof x> => x !== null,
      ),
      featuredProducts: KITROOM_PRODUCTS_PAGE_FIXTURE.items!.map(adaptProductCard).filter(
        (x): x is NonNullable<typeof x> => x !== null,
      ),
    };

    const { container, unmount } = render(
      <PublishedStorefrontShell
        config={KITROOM_CONFIG_FIXTURE}
        resolvedHost="kitroom.commerceos.local"
        cspNonce="nonce-kitroom-8b2=="
      >
        <StorefrontHome config={KITROOM_CONFIG_FIXTURE} model={kitModel} />
      </PublishedStorefrontShell>,
    );

    const styleTag = container.querySelector("style[nonce='nonce-kitroom-8b2==']");
    expect(styleTag?.textContent).toContain("--cos-accent:#171717;");
    expect(
      screen.getByRole("heading", { level: 1, name: "Engineered for Matchday" }),
    ).toBeInTheDocument();
    expect(screen.getByText("New seasonal arrivals now live")).toBeInTheDocument();
    expect(screen.getByText("Transparent INR Pricing")).toBeInTheDocument();
    expect(screen.getAllByRole("contentinfo")).toHaveLength(1);
    expect(screen.queryByText("Loomcraft")).not.toBeInTheDocument();
    unmount();

    const loomModel = {
      pageTitle: "Loomcraft Goods",
      seoTitle: null,
      seoDescription: null,
      sections: adaptPageSections(LOOMCRAFT_HOME_PAGE_FIXTURE),
      featuredCollections: LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE.items!.map(
        adaptCollectionCard,
      ).filter((x): x is NonNullable<typeof x> => x !== null),
      featuredProducts: LOOMCRAFT_PRODUCTS_PAGE_FIXTURE.items!.map(adaptProductCard).filter(
        (x): x is NonNullable<typeof x> => x !== null,
      ),
    };

    const loomRender = render(
      <PublishedStorefrontShell
        config={LOOMCRAFT_CONFIG_FIXTURE}
        resolvedHost="loomcraft.commerceos.local"
        cspNonce="nonce-loomcraft-8b2=="
      >
        <StorefrontHome config={LOOMCRAFT_CONFIG_FIXTURE} model={loomModel} />
      </PublishedStorefrontShell>,
    );

    const loomStyle = loomRender.container.querySelector("style[nonce='nonce-loomcraft-8b2==']");
    expect(loomStyle?.textContent).toContain("--cos-accent:#0F4C5C;");
    expect(
      screen.getByRole("heading", { level: 1, name: "Tactile Objects for Everyday Use" }),
    ).toBeInTheDocument();
    expect(screen.getByText("Heavyweight Market Tote")).toBeInTheDocument();
    expect(screen.getByText("₹1,450.00")).toBeInTheDocument();
    expect(screen.queryByText(/kitroom/i)).not.toBeInTheDocument();
  });

  it("renders minimal fallback hero and explicit empty states when merchant has no published content", () => {
    const emptyModel = {
      pageTitle: "Quiet Workshop",
      seoTitle: null,
      seoDescription: null,
      sections: [
        resolveFallbackHeroFromConfig(EMPTY_MERCHANT_CONFIG_FIXTURE),
        {
          id: "sec-col",
          position: 1,
          schemaVersion: 1,
          type: "FEATURED_COLLECTIONS" as const,
          heading: "Collections",
          maxItems: 4,
        },
        {
          id: "sec-prod",
          position: 2,
          schemaVersion: 1,
          type: "NEW_ARRIVALS" as const,
          heading: "Products",
          maxItems: 4,
        },
      ],
      featuredCollections: [],
      featuredProducts: [],
    };

    render(
      <PublishedStorefrontShell
        config={EMPTY_MERCHANT_CONFIG_FIXTURE}
        resolvedHost="empty.commerceos.local"
      >
        <StorefrontHome config={EMPTY_MERCHANT_CONFIG_FIXTURE} model={emptyModel} />
      </PublishedStorefrontShell>,
    );

    const main = screen.getByRole("main");
    expect(
      within(main).getByRole("heading", { level: 1, name: "Quiet Workshop" }),
    ).toBeInTheDocument();
    expect(within(main).getByText("No collections published yet")).toBeInTheDocument();
    expect(within(main).getByText("No published products yet")).toBeInTheDocument();
  });
});
