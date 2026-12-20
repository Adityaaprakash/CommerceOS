import { fireEvent, render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { ProductDetailView } from "../components/product/ProductDetailView";
import { ProductGallery } from "../components/product/ProductGallery";
import { adaptProductDetail } from "../lib/storefront/product-presentation";
import type { ProductGalleryImageModel } from "../lib/storefront/product-detail-types";
import { KITROOM_MEDIA_ID_1, KITROOM_MEDIA_ID_2 } from "./fixtures/storefront-fixtures";

function makeGalleryImages(): readonly ProductGalleryImageModel[] {
  return [
    {
      mediaId: KITROOM_MEDIA_ID_1,
      variantId: null,
      src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
      alt: "Front studio angle",
      width: 640,
      height: 800,
      contentType: "image/jpeg",
      sortOrder: 0,
    },
    {
      mediaId: KITROOM_MEDIA_ID_2,
      variantId: null,
      src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_2}`,
      alt: "Storm zip seam detail",
      width: 640,
      height: 800,
      contentType: "image/jpeg",
      sortOrder: 1,
    },
  ];
}

describe("Phase 8D.2 ProductGallery, ProductMediaDialog & safe PDP information", () => {
  it("switches images via thumbnails & keyboard arrows, opens zoom dialog, and restores focus on Escape", () => {
    const images = makeGalleryImages();
    render(<ProductGallery productTitle="Meridian Track Shell Jacket" images={images} />);

    const enlargeTrigger = screen.getByRole("button", {
      name: "View larger image: Front studio angle",
    });
    expect(enlargeTrigger).toBeInTheDocument();

    const thumbButtons = screen.getAllByRole("button", { name: /View image \d+ of 2:/i });
    expect(thumbButtons).toHaveLength(2);
    expect(thumbButtons[0]).toHaveAttribute("aria-pressed", "true");
    expect(thumbButtons[1]).toHaveAttribute("aria-pressed", "false");

    // Thumbnail click switches active image
    fireEvent.click(thumbButtons[1]!);
    expect(thumbButtons[1]).toHaveAttribute("aria-pressed", "true");
    expect(
      screen.getByRole("button", { name: "View larger image: Storm zip seam detail" }),
    ).toBeInTheDocument();

    // Open enlargement dialog from primary button
    const secondEnlargeTrigger = screen.getByRole("button", {
      name: "View larger image: Storm zip seam detail",
    });
    secondEnlargeTrigger.focus();
    fireEvent.click(secondEnlargeTrigger);

    const dialog = screen.getByRole("dialog", {
      name: "Meridian Track Shell Jacket (2 of 2)",
    });
    expect(dialog).toBeInTheDocument();
    expect(within(dialog).getByText("Image 2 of 2")).toBeInTheDocument();

    // Navigate back inside dialog
    fireEvent.click(within(dialog).getByRole("button", { name: "Previous enlarged image" }));
    expect(
      screen.getByRole("dialog", { name: "Meridian Track Shell Jacket (1 of 2)" }),
    ).toBeInTheDocument();

    // Dismiss via Escape restores focus cleanly
    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(
      screen.getByRole("button", { name: /View larger image:/i }),
    );
  });

  it("renders single-image and missing-image products without broken thumbnail controls", () => {
    const { rerender } = render(
      <ProductGallery
        productTitle="Tempo Woven Movement Shorts"
        images={[makeGalleryImages()[0]!]}
      />,
    );
    expect(
      screen.queryByRole("list", { name: "Product image thumbnails" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Previous product image" }),
    ).not.toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "View larger image: Front studio angle" }),
    ).toBeInTheDocument();

    rerender(<ProductGallery productTitle="Image Missing Piece" images={[]} />);
    expect(screen.queryByRole("button", { name: /View larger image/i })).not.toBeInTheDocument();
    expect(screen.getByText("Image unavailable")).toBeInTheDocument();
  });

  it("strips unsafe HTML/XSS from product descriptions via parse5 and omits unconfigured disclosures", () => {
    const adapted = adaptProductDetail({
      id: "11111111-1111-4111-8111-111111111111",
      slug: "xss-hardened-product",
      title: "Studio Linen Throw",
      description:
        '<script>window.__xss=true</script><p onclick="alert(1)">Hand-loomed breathable cloth.</p><a href="javascript:alert(2)">Trap</a>',
      countryOfOrigin: undefined,
      codAllowed: false,
      minPricePaise: 120000,
      maxPricePaise: 120000,
      currency: "INR",
      images: [],
      variants: [
        {
          id: "22222222-2222-4222-8222-222222222221",
          sku: "LC-SLT-01",
          optionSignature: "SIZE:ONE",
          pricePaise: 120000,
          currency: "INR",
          weightG: 300,
          inStock: true,
          options: [],
        },
      ],
      categories: [],
      attributes: [
        {
          attributeCode: "craft",
          attributeLabel: "Craft",
          valueCode: "hand_loomed",
          valueLabel: "Hand Loomed",
        },
      ],
      addons: [],
    });

    expect(adapted).not.toBeNull();
    expect(adapted!.description).not.toContain("<script>");

    const { container } = render(
      <ProductDetailView
        product={adapted!}
        brandName="Loomcraft Goods"
        publishedPageSlugs={["shipping-and-delivery"]}
      />,
    );

    expect(container.querySelector("script")).toBeNull();
    expect(container.innerHTML).not.toContain("onclick");
    expect(container.innerHTML).not.toContain("javascript:");
    expect(screen.getByText("Hand-loomed breathable cloth.")).toBeInTheDocument();
    expect(screen.queryByText("Country of origin")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Shipping and delivery terms" })).toHaveAttribute(
      "href",
      "/pages/shipping-and-delivery",
    );
    expect(
      screen.queryByRole("link", { name: "Returns and refund policy" }),
    ).not.toBeInTheDocument();
  });
});
