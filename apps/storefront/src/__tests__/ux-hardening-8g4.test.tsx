import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { CartResponse, PublicProductDetail } from "@commerceos/api-client";
import { StorefrontApiError } from "../lib/api/errors";
import { CartIssueBanner } from "../components/cart/CartIssueBanner";
import { CartProvider, useCart } from "../components/cart/CartProvider";
import { CheckoutOrderSummary } from "../components/checkout/CheckoutOrderSummary";
import {
  formatShopperVariantLabel,
  isRawInternalOptionSignature,
  resolveMediaFromPublicProductDetail,
  resolveVariantDisplayLabelFromDetail,
} from "../lib/cart/cart-media";
import type { CartSnapshot } from "../lib/cart/cart-contract";

const RAW_UUID_SIG =
  "attr=52437701-1604-37c3-9343-ff757da9e605;val=a02586ab-061f-3820-94e9-5c1eb98861c7;attr=ef814424-f3c3-380b-968c-68d155b083e0;val=24f42595-3ebc-3c31-ae45-20fb94cd9f33";

function makeCartResponse(version: number): CartResponse {
  return {
    cartId: "cart-8g4",
    guestCart: true,
    status: "ACTIVE",
    version,
    items: [
      {
        itemId: "item-1",
        productId: "p-1",
        productSlug: "meridian-track-shell-jacket",
        productTitle: "Meridian Track Shell Jacket",
        variantId: "var-m-slate",
        sku: "KR-MTSJ-M",
        optionSignature: RAW_UUID_SIG,
        quantity: 1,
        configurationHash: "cfg-1",
        selections: [],
        baseUnitPrice: { currency: "INR", amountMinor: 329900 },
        addonUnitDelta: { currency: "INR", amountMinor: 0 },
        configuredUnitPrice: { currency: "INR", amountMinor: 329900 },
        lineSubtotal: { currency: "INR", amountMinor: 329900 },
        lineDiscount: { currency: "INR", amountMinor: 0 },
        estimatedLineTax: { currency: "INR", amountMinor: 0 },
        estimatedLineTotal: { currency: "INR", amountMinor: 329900 },
        available: true,
        availableQuantity: 5,
        version: 1,
      },
    ],
    totalUnits: 1,
    merchandiseSubtotal: { currency: "INR", amountMinor: 329900 },
    discountTotal: { currency: "INR", amountMinor: 0 },
    estimatedTaxTotal: { currency: "INR", amountMinor: 0 },
    estimatedGrandTotal: { currency: "INR", amountMinor: 329900 },
    gstRegistrationType: "REGULAR",
    pricingMode: "TAX_INCLUSIVE",
    pricingAuthoritativeEstimate: true,
    warnings: [],
  };
}

function NoticeProbe() {
  const { cartStatus, lastError, cart, applyCoupon, clearError, refreshCart } = useCart();
  return (
    <div>
      <span data-testid="cart-version">{cart?.version ?? 0}</span>
      <button type="button" onClick={() => void applyCoupon("BADCODE")}>
        Apply bad coupon
      </button>
      <button type="button" onClick={() => void refreshCart()}>
        Manual refresh
      </button>
      <CartIssueBanner
        cartStatus={cartStatus}
        lastError={lastError}
        warnings={cart?.warnings ?? []}
        hasUnavailableItems={false}
        onDismissError={clearError}
      />
    </div>
  );
}

describe("Phase 8G.4 UX hardening: variant labels & CartProvider notice collision", () => {
  it("G84: resolves human-readable variant labels and suppresses raw internal UUID option signatures", () => {
    expect(isRawInternalOptionSignature(RAW_UUID_SIG)).toBe(true);
    expect(isRawInternalOptionSignature("Size: M")).toBe(false);
    expect(formatShopperVariantLabel(RAW_UUID_SIG)).toBeNull();
    expect(formatShopperVariantLabel("default")).toBeNull();
    expect(formatShopperVariantLabel("Size: M")).toBe("Size: M");
    expect(formatShopperVariantLabel(RAW_UUID_SIG, "Color: Slate · Size: M")).toBe(
      "Color: Slate · Size: M",
    );

    const detail: PublicProductDetail = {
      id: "p-1",
      slug: "meridian-track-shell-jacket",
      title: "Meridian Track Shell Jacket",
      images: [
        {
          mediaId: "11111111-1111-4111-8111-111111111111",
          url: "/api/v1/storefront/media/11111111-1111-4111-8111-111111111111",
          altText: "Jacket",
        },
      ],
      variants: [
        {
          id: "var-m-slate",
          sku: "KR-MTSJ-M",
          optionSignature: RAW_UUID_SIG,
          pricePaise: 329900,
          currency: "INR",
          inStock: true,
          options: [
            { attributeLabel: "Color", valueLabel: "Slate" },
            { attributeLabel: "Size", valueLabel: "M" },
          ],
        },
      ],
    };
    expect(resolveVariantDisplayLabelFromDetail(detail, "var-m-slate")).toBe(
      "Color: Slate · Size: M",
    );
    const media = resolveMediaFromPublicProductDetail(detail, "var-m-slate");
    expect(media?.variantLabel).toBe("Color: Slate · Size: M");

    const cart: CartSnapshot = {
      cartId: "cart-1",
      guestCart: true,
      version: 1,
      status: "ACTIVE",
      expiresAt: null,
      appliedCouponCode: null,
      coupon: null,
      totalUnits: 1,
      gstRegistrationType: "REGULAR",
      pricingMode: "TAX_INCLUSIVE",
      pricingAuthoritativeEstimate: true,
      warnings: [],
      items: [
        {
          itemId: "item-1",
          productId: "p-1",
          productSlug: "meridian-track-shell-jacket",
          productTitle: "Meridian Track Shell Jacket",
          variantId: "var-m-slate",
          sku: "KR-MTSJ-M",
          optionSignature: RAW_UUID_SIG,
          quantity: 1,
          configurationHash: "cfg-1",
          selections: [],
          baseUnitPrice: { currency: "INR", amountMinor: 329900 },
          addonUnitDelta: { currency: "INR", amountMinor: 0 },
          configuredUnitPrice: { currency: "INR", amountMinor: 329900 },
          lineSubtotal: { currency: "INR", amountMinor: 329900 },
          lineDiscount: { currency: "INR", amountMinor: 0 },
          estimatedLineTax: { currency: "INR", amountMinor: 0 },
          estimatedLineTotal: { currency: "INR", amountMinor: 329900 },
          available: true,
          availableQuantity: 5,
          version: 1,
        },
      ],
      merchandiseSubtotal: { currency: "INR", amountMinor: 329900 },
      discountTotal: { currency: "INR", amountMinor: 0 },
      estimatedTaxTotal: { currency: "INR", amountMinor: 0 },
      estimatedGrandTotal: { currency: "INR", amountMinor: 329900 },
    };

    const { rerender } = render(
      <CheckoutOrderSummary
        cart={cart}
        mediaByItemId={{ "item-1": media! }}
        quote={null}
        isQuoteCurrent={false}
      />,
    );
    expect(screen.getByText(/Color: Slate · Size: M · Qty 1/)).toBeVisible();
    expect(document.body.textContent).not.toContain("attr=");

    // Even without resolved media metadata, raw UUID optionSignature is suppressed
    rerender(
      <CheckoutOrderSummary cart={cart} mediaByItemId={{}} quote={null} isQuoteCurrent={false} />,
    );
    expect(document.body.textContent).not.toContain("attr=");
    expect(document.body.textContent).not.toContain("52437701");
    expect(screen.getByText("Qty 1")).toBeVisible();
  });

  it("G85: preserves active mutation error banner during background peer-tab cart refresh and clears on explicit action", async () => {
    let version = 1;
    const mockClient = {
      basePath: "/api",
      getCsrfToken: vi.fn(async () => ({ csrfToken: "csrf-1" })),
      getCart: vi.fn(async () => makeCartResponse(version)),
      addItem: vi.fn(),
      updateItemQuantity: vi.fn(),
      removeItem: vi.fn(),
      applyCoupon: vi.fn(async () => {
        throw new StorefrontApiError({
          status: 422,
          title: "Coupon invalid",
          detail: "Coupon BADCODE is not valid for this bag.",
          code: "COUPON_INVALID",
          violations: [],
          retryable: false,
        });
      }),
      removeCoupon: vi.fn(),
      clearCart: vi.fn(),
      mergeGuestCart: vi.fn(),
    };

    render(
      <CartProvider
        clientFactory={() => mockClient}
        initialCart={{
          status: "READY",
          cart: {
            cartId: "cart-8g4",
            guestCart: true,
            status: "ACTIVE",
            version: 1,
            expiresAt: null,
            appliedCouponCode: null,
            coupon: null,
            items: [],
            totalUnits: 1,
            merchandiseSubtotal: { currency: "INR", amountMinor: 329900 },
            discountTotal: { currency: "INR", amountMinor: 0 },
            estimatedTaxTotal: { currency: "INR", amountMinor: 0 },
            estimatedGrandTotal: { currency: "INR", amountMinor: 329900 },
            gstRegistrationType: "REGULAR",
            pricingMode: "TAX_INCLUSIVE",
            pricingAuthoritativeEstimate: true,
            warnings: [],
          },
          needsCookieClear: false,
        }}
      >
        <NoticeProbe />
      </CartProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "Apply bad coupon" }));
    expect(await screen.findByText(/Coupon BADCODE is not valid for this bag/i)).toBeVisible();

    // Background peer-tab invalidation (different senderId) refreshes cart version without silently wiping error notice
    version = 2;
    await act(async () => {
      const peerChannel = new BroadcastChannel("commerceos_cart_sync");
      peerChannel.postMessage({
        type: "CART_INVALIDATED",
        host: window.location.host,
        senderId: "peer-tab-2",
      });
      peerChannel.close();
      await Promise.resolve();
    });
    await waitFor(() => expect(screen.getByTestId("cart-version")).toHaveTextContent("2"));
    expect(screen.getByText(/Coupon BADCODE is not valid for this bag/i)).toBeVisible();

    // Explicit manual refresh clears the stale error notice cleanly
    fireEvent.click(screen.getByRole("button", { name: "Manual refresh" }));
    await waitFor(() =>
      expect(
        screen.queryByText(/Coupon BADCODE is not valid for this bag/i),
      ).not.toBeInTheDocument(),
    );
  });
});
