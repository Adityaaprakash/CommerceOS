import * as React from "react";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { CartResponse, SessionResponse } from "@commerceos/api-client";
import { StorefrontApiError } from "../lib/api/errors";
import type { BrowserCartClient } from "../lib/cart/cart-client";
import {
  classifyCartMergeOutcome,
  classifyMergedCartWarnings,
  clearPendingCartMergeNotice,
  readPendingCartMergeNotice,
  recordPendingCartMergeNotice,
} from "../lib/cart/cart-merge";
import {
  ShopperSessionProvider,
  useShopperSession,
} from "../components/auth/ShopperSessionProvider";
import { CartMergeBanner } from "../components/cart/CartMergeBanner";
import { CartProvider, useCart } from "../components/cart/CartProvider";

const SAMPLE_CART_DTO: CartResponse = {
  cartId: "11111111-1111-4111-8111-111111111111",
  guestCart: false,
  status: "ACTIVE",
  version: 2,
  items: [
    {
      itemId: "22222222-2222-4222-8222-222222222222",
      productId: "33333333-3333-4333-8333-333333333333",
      productTitle: "Endurance Merino Crew Pair",
      productSlug: "endurance-merino-crew-pair",
      variantId: "44444444-4444-4444-8444-444444444444",
      sku: "KR-EMCP-ONE",
      optionSignature: "SIZE:REGULAR",
      quantity: 2,
      configurationHash: "cfg_hash_1",
      selections: [],
      baseUnitPrice: { amountMinor: 69900, currency: "INR" },
      addonUnitDelta: { amountMinor: 0, currency: "INR" },
      configuredUnitPrice: { amountMinor: 69900, currency: "INR" },
      lineSubtotal: { amountMinor: 139800, currency: "INR" },
      lineDiscount: { amountMinor: 0, currency: "INR" },
      estimatedLineTax: { amountMinor: 0, currency: "INR" },
      estimatedLineTotal: { amountMinor: 139800, currency: "INR" },
      available: true,
      availableQuantity: 10,
      version: 1,
    },
  ],
  totalUnits: 2,
  merchandiseSubtotal: { amountMinor: 139800, currency: "INR" },
  discountTotal: { amountMinor: 0, currency: "INR" },
  estimatedTaxTotal: { amountMinor: 0, currency: "INR" },
  estimatedGrandTotal: { amountMinor: 139800, currency: "INR" },
  gstRegistrationType: "UNREGISTERED",
  pricingMode: "STOREFRONT_PREVIEW",
  pricingAuthoritativeEstimate: false,
  warnings: [],
};

function makeCartClient(overrides: Partial<BrowserCartClient> = {}): BrowserCartClient {
  return {
    basePath: "/api",
    getCart: vi.fn(async () => SAMPLE_CART_DTO),
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-merge-1",
      headerName: "X-CSRF-Token",
      audience: "SHOPPER" as const,
    })),
    addItem: vi.fn(),
    updateItemQuantity: vi.fn(),
    removeItem: vi.fn(),
    applyCoupon: vi.fn(),
    removeCoupon: vi.fn(),
    clearCart: vi.fn(),
    mergeGuestCart: vi.fn(async () => SAMPLE_CART_DTO),
    ...overrides,
  };
}

function Harness({ loginResponse }: { readonly loginResponse: SessionResponse }) {
  const { setSession } = useShopperSession();
  const {
    mergeState,
    totalUnits,
    handlePostLoginCartMerge,
    retryGuestCartMerge,
    dismissMergeState,
  } = useCart();

  return (
    <div>
      <span data-testid="units">{String(totalUnits)}</span>
      <button
        type="button"
        onClick={() => {
          setSession({
            status: "AUTHENTICATED",
            shopper: {
              displayName: "Meera Nair",
              emailMasked: "m***@example.com",
              emailVerified: true,
            },
          });
          void handlePostLoginCartMerge(loginResponse);
        }}
      >
        Trigger login
      </button>
      <button
        type="button"
        onClick={() => {
          setSession({ status: "ANONYMOUS" });
        }}
      >
        Trigger logout
      </button>
      <CartMergeBanner
        mergeState={mergeState}
        onRetry={() => {
          void retryGuestCartMerge();
        }}
        onDismiss={dismissMergeState}
      />
    </div>
  );
}

describe("Phase 8F.2 guest cart merge orchestration, warnings & concurrency", () => {
  beforeEach(() => {
    clearPendingCartMergeNotice();
  });

  it("scopes ephemeral SPA merge notices strictly to the matching authenticated shopper", async () => {
    recordPendingCartMergeNotice("AUTH:Meera Nair:m***@example.com", {
      status: "MERGED_WITH_WARNINGS",
      warnings: [
        {
          itemId: null,
          productId: null,
          variantId: null,
          reasonCode: "COUPON_REMOVED",
          requestedQuantity: 0,
          retainedQuantity: 0,
          message: "Account coupon kept.",
        },
      ],
      message: "Bags combined.",
    });

    expect(readPendingCartMergeNotice("ANONYMOUS").status).toBe("NOT_REQUIRED");
    expect(readPendingCartMergeNotice("AUTH:Other Shopper:o***@example.com").status).toBe(
      "NOT_REQUIRED",
    );
    expect(readPendingCartMergeNotice("AUTH:Meera Nair:m***@example.com").status).toBe(
      "MERGED_WITH_WARNINGS",
    );

    render(
      <ShopperSessionProvider
        initialSession={{
          status: "AUTHENTICATED",
          shopper: {
            displayName: "Meera Nair",
            emailMasked: "m***@example.com",
            emailVerified: true,
          },
        }}
      >
        <CartProvider clientFactory={() => makeCartClient()}>
          <Harness
            loginResponse={{
              authenticated: true,
              audience: "SHOPPER",
              displayName: "Meera Nair",
              emailMasked: "m***@example.com",
              emailVerified: true,
              mfaEnabled: false,
            }}
          />
        </CartProvider>
      </ShopperSessionProvider>,
    );

    expect(await screen.findByText(/shopping bags combined with updates/i)).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: /dismiss/i }));
    expect(readPendingCartMergeNotice("AUTH:Meera Nair:m***@example.com").status).toBe(
      "NOT_REQUIRED",
    );
  });

  it("classifies backend CartMergeSummary outcomes without inventing merge math", () => {
    expect(classifyCartMergeOutcome(null).status).toBe("NOT_REQUIRED");
    expect(
      classifyCartMergeOutcome({
        attempted: false,
        merged: false,
        warnings: [],
        guestTokenCleared: false,
      }).status,
    ).toBe("NOT_REQUIRED");

    expect(
      classifyCartMergeOutcome({
        attempted: true,
        merged: true,
        warnings: [],
        guestTokenCleared: true,
      }).status,
    ).toBe("MERGED");

    const withWarn = classifyCartMergeOutcome({
      attempted: true,
      merged: true,
      warnings: [
        {
          reasonCode: "COUPON_REMOVED",
          message: "Coupon 'KIT10' is no longer eligible and was removed.",
        },
      ],
      guestTokenCleared: true,
    });
    expect(withWarn.status).toBe("MERGED_WITH_WARNINGS");
    expect(withWarn.warnings[0]?.message).toContain("KIT10");

    const retry = classifyCartMergeOutcome({
      attempted: true,
      merged: false,
      warnings: [{ reasonCode: "MERGE_RETRY_REQUIRED", message: "Try again" }],
      guestTokenCleared: false,
    });
    expect(retry.status).toBe("RETRY_REQUIRED");
    expect(classifyMergedCartWarnings([], true).status).toBe("MERGED");
  });

  it("skips POST /cart/merge when no retry is required and surfaces merge warnings cleanly", async () => {
    const client = makeCartClient();
    const loginRes: SessionResponse = {
      authenticated: true,
      audience: "SHOPPER",
      displayName: "Meera Nair",
      emailMasked: "m***@example.com",
      emailVerified: true,
      mfaEnabled: false,
      cartMerge: {
        attempted: true,
        merged: true,
        warnings: [
          {
            reasonCode: "QUANTITY_ADJUSTED",
            requestedQuantity: 5,
            retainedQuantity: 3,
            message: "Quantity adjusted from 5 to 3 based on current stock.",
          },
        ],
        guestTokenCleared: true,
      },
    };

    render(
      <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
        <CartProvider clientFactory={() => client}>
          <Harness loginResponse={loginRes} />
        </CartProvider>
      </ShopperSessionProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: /trigger login/i }));
    expect(await screen.findByText(/shopping bags combined with updates/i)).toBeVisible();
    expect(screen.getByText(/adjusted from 5 to 3/i)).toBeVisible();
    expect(client.mergeGuestCart).not.toHaveBeenCalled();
    expect(screen.getByTestId("units")).toHaveTextContent("2");

    // Logging out clears merge banner cleanly
    fireEvent.click(screen.getByRole("button", { name: /trigger logout/i }));
    await waitFor(() =>
      expect(screen.queryByText(/shopping bags combined with updates/i)).not.toBeInTheDocument(),
    );
  });

  it("fences MERGE_RETRY_REQUIRED and reconciles GET /cart on ambiguous network interruption", async () => {
    const getCartMock = vi.fn(async () => SAMPLE_CART_DTO);
    const mergeMock = vi.fn(async () => {
      throw new StorefrontApiError({
        status: 0,
        category: "NETWORK",
        code: "NETWORK_ERROR",
        title: "Network",
        detail: "Connection dropped",
        violations: [],
        retryable: true,
      });
    });
    const client = makeCartClient({ getCart: getCartMock, mergeGuestCart: mergeMock });
    const retryRes: SessionResponse = {
      authenticated: true,
      audience: "SHOPPER",
      displayName: "Meera Nair",
      emailMasked: "m***@example.com",
      emailVerified: true,
      mfaEnabled: false,
      cartMerge: {
        attempted: true,
        merged: false,
        warnings: [{ reasonCode: "MERGE_RETRY_REQUIRED", message: "Guest cart preserved" }],
        guestTokenCleared: false,
      },
    };

    render(
      <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
        <CartProvider clientFactory={() => client}>
          <Harness loginResponse={retryRes} />
        </CartProvider>
      </ShopperSessionProvider>,
    );

    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /trigger login/i }));
    });
    expect(await screen.findByText(/could not confirm bag combination/i)).toBeVisible();
    expect(mergeMock).toHaveBeenCalledTimes(1);
    expect(getCartMock).toHaveBeenCalled();
    expect(screen.getByRole("button", { name: /check bag status/i })).toBeVisible();
  });
});
