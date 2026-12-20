import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ProductDeliveryCheck } from "../components/product/ProductDeliveryCheck";
import { ProductDetailView } from "../components/product/ProductDetailView";
import { StickyMobilePurchaseBar } from "../components/product/StickyMobilePurchaseBar";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";
import {
  evaluatePurchaseReadiness,
  MAX_ITEM_QUANTITY,
  MIN_ITEM_QUANTITY,
  validateItemQuantity,
} from "../lib/storefront/purchase-readiness";
import { KITROOM_MEDIA_ID_1 } from "./fixtures/storefront-fixtures";

const ADDON_NAME = "11111111-1111-4111-8111-000000000001";
const ADDON_PATCH = "11111111-1111-4111-8111-000000000003";
const VARIANT_ID = "22222222-2222-4222-8222-000000000001";

function buildTestProduct(overrides?: Partial<ProductDetailModel>): ProductDetailModel {
  return {
    id: "33333333-3333-4333-8333-000000000001",
    slug: "aero-training-knit-top",
    href: "/products/aero-training-knit-top",
    title: "Aero Training Knit Top",
    description: "Training top",
    descriptionDocument: { blocks: [], truncated: false },
    countryOfOriginCode: "IN",
    countryOfOriginLabel: "India",
    codAllowed: true,
    publishedAt: "2026-12-18T10:00:00Z",
    priceSummary: {
      currency: "INR",
      minAmountMinor: 199900,
      maxAmountMinor: 199900,
      isRange: false,
      compareAtMinor: 249900,
      formattedPrice: "₹1,999.00",
      formattedCompareAt: "₹2,499.00",
    },
    images: [
      {
        mediaId: KITROOM_MEDIA_ID_1,
        variantId: null,
        src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
        alt: "Knit Top",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 0,
      },
    ],
    variants: [
      {
        id: VARIANT_ID,
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        price: {
          currency: "INR",
          amountMinor: 199900,
          compareAtMinor: 249900,
          formattedPrice: "₹1,999.00",
          formattedCompareAt: "₹2,499.00",
        },
        weightG: 240,
        options: [],
        inStock: true,
        media: [],
      },
    ],
    variantAxes: [],
    categories: [],
    attributes: [],
    sizeGuide: null,
    addons: [
      {
        addonId: ADDON_NAME,
        code: "print_name",
        type: "TEXT",
        label: "Player Name Print",
        pricePaise: 15000,
        currency: "INR",
        constraints: {
          required: false,
          minGraphemes: 1,
          maxGraphemes: 14,
          characterClass: "PRINT_LATIN_UPPER_DIGITS",
          uppercaseFold: true,
        },
      },
      {
        addonId: ADDON_PATCH,
        code: "sleeve_patch",
        type: "OPTION_COMPONENT",
        label: "Sleeve Patch",
        pricePaise: 9900,
        currency: "INR",
        constraints: { required: false },
      },
    ],
    anyVariantInStock: true,
    ...overrides,
  };
}

describe("purchase-readiness and quantity validation", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it("validates quantity strictly within 1..50 without silent fabrication", () => {
    expect(validateItemQuantity(MIN_ITEM_QUANTITY)).toEqual({
      valid: true,
      value: 1,
      error: null,
    });
    expect(validateItemQuantity(MAX_ITEM_QUANTITY)).toEqual({
      valid: true,
      value: 50,
      error: null,
    });
    expect(validateItemQuantity(" 2 ")).toEqual({ valid: true, value: 2, error: null });
    expect(validateItemQuantity("0").valid).toBe(false);
    expect(validateItemQuantity("51").valid).toBe(false);
    expect(validateItemQuantity("-3").valid).toBe(false);
    expect(validateItemQuantity("1.5").valid).toBe(false);
    expect(validateItemQuantity("abc").valid).toBe(false);
  });

  it("evaluates all PurchaseReadinessState transitions and emits price-free Phase8ECartHandoff", () => {
    const base = {
      productId: "prod-1",
      variantStatus: "AVAILABLE_VARIANT" as const,
      resolvedVariantId: "var-1",
      variantInStock: true,
      quantityValid: true,
      quantity: 2,
      hasMissingRequiredCustomization: false,
      customizationValid: true,
      serverPreviewPending: false,
      serverPreviewError: false,
      selections: [{ addonId: ADDON_NAME, inputValue: "KOHLI" }],
      serverConfigurationHash: "sha256:abc",
      missingAxisLabels: [] as string[],
    };

    expect(
      evaluatePurchaseReadiness({
        ...base,
        variantStatus: "INCOMPLETE_SELECTION",
        resolvedVariantId: null,
        missingAxisLabels: ["Size"],
      }).state,
    ).toBe("INCOMPLETE_VARIANT");

    expect(
      evaluatePurchaseReadiness({
        ...base,
        variantStatus: "INVALID_COMBINATION",
        resolvedVariantId: null,
      }).state,
    ).toBe("INVALID_VARIANT");

    expect(
      evaluatePurchaseReadiness({
        ...base,
        variantStatus: "UNAVAILABLE_VARIANT",
        variantInStock: false,
      }).state,
    ).toBe("UNAVAILABLE_VARIANT");

    expect(evaluatePurchaseReadiness({ ...base, quantityValid: false }).state).toBe(
      "INVALID_QUANTITY",
    );

    expect(
      evaluatePurchaseReadiness({ ...base, hasMissingRequiredCustomization: true }).state,
    ).toBe("INCOMPLETE_CUSTOMIZATION");

    expect(evaluatePurchaseReadiness({ ...base, customizationValid: false }).state).toBe(
      "INVALID_CUSTOMIZATION",
    );

    expect(evaluatePurchaseReadiness({ ...base, serverPreviewPending: true }).state).toBe(
      "VALIDATION_PENDING",
    );

    const ready = evaluatePurchaseReadiness(base);
    expect(ready.state).toBe("READY_FOR_CART_INTEGRATION");
    expect(ready.ready).toBe(true);
    expect(ready.handoff).toEqual({
      productId: "prod-1",
      variantId: "var-1",
      quantity: 2,
      selections: [{ addonId: ADDON_NAME, inputValue: "KOHLI" }],
      readiness: "READY_FOR_CART_INTEGRATION",
      serverConfigurationHash: "sha256:abc",
    });
    expect("pricePaise" in (ready.handoff ?? {})).toBe(false);
    expect("tenantId" in (ready.handoff ?? {})).toBe(false);
  });
});

describe("ProductDeliveryCheck", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("validates PIN input locally, normalizes pasted spaces, and handles COD / prepaid / unserviceable / 429 / outage", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = new URL(String(input), "http://kitroom.commerceos.local:3000");
      const pin = url.searchParams.get("postalCode");
      if (pin === "560001") {
        return new Response(
          JSON.stringify({ postalCode: "560001", serviceable: true, codAvailable: true }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (pin === "400001") {
        return new Response(
          JSON.stringify({ postalCode: "400001", serviceable: true, codAvailable: false }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (pin === "700001") {
        return new Response(
          JSON.stringify({ postalCode: "700001", serviceable: false, codAvailable: false }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (pin === "800001") {
        return new Response(JSON.stringify({ status: 429, code: "RATE_LIMITED" }), {
          status: 429,
          headers: { "content-type": "application/json" },
        });
      }
      return new Response(JSON.stringify({ status: 502, code: "UPSTREAM_ERROR" }), {
        status: 502,
        headers: { "content-type": "application/json" },
      });
    });
    vi.stubGlobal("fetch", fetchMock);

    render(<ProductDeliveryCheck contextKey="aero:v1" />);
    const input = screen.getByLabelText("Delivery PIN code") as HTMLInputElement;
    const submit = screen.getByRole("button", { name: "Check delivery" });

    for (const invalid of ["012345", "123", "abc"]) {
      fireEvent.change(input, { target: { value: invalid } });
      fireEvent.click(submit);
      await waitFor(() => {
        expect(document.querySelector('[data-slot="product-delivery-check"]')).toHaveAttribute(
          "data-delivery-status",
          "INVALID_PIN",
        );
      });
    }
    expect(fetchMock).not.toHaveBeenCalled();

    // Pasted PIN with space
    fireEvent.change(input, { target: { value: "560 001" } });
    expect(input.value).toBe("560001");
    fireEvent.click(submit);
    await waitFor(() => {
      expect(screen.getByText(/Delivery available for 560001/i)).toBeInTheDocument();
      expect(screen.getByText(/Cash on Delivery/i)).toBeInTheDocument();
    });

    // Prepaid only
    fireEvent.change(input, { target: { value: "400001" } });
    fireEvent.click(submit);
    await waitFor(() => {
      expect(screen.getByText(/prepaid delivery only/i)).toBeInTheDocument();
    });

    // Non-serviceable
    fireEvent.change(input, { target: { value: "700001" } });
    fireEvent.click(submit);
    await waitFor(() => {
      expect(screen.getByText(/Currently unavailable for 700001/i)).toBeInTheDocument();
    });

    // Rate limited
    fireEvent.change(input, { target: { value: "800001" } });
    fireEvent.click(submit);
    await waitFor(() => {
      expect(document.querySelector('[data-slot="product-delivery-check"]')).toHaveAttribute(
        "data-delivery-status",
        "RATE_LIMITED",
      );
    });

    // Outage is never misrepresented as non-serviceable
    fireEvent.change(input, { target: { value: "900001" } });
    fireEvent.click(submit);
    await waitFor(() => {
      const container = document.querySelector('[data-slot="product-delivery-check"]');
      expect(container).toHaveAttribute("data-delivery-status", "UNAVAILABLE");
      expect(screen.queryByText(/Currently unavailable for 900001/i)).not.toBeInTheDocument();
    });
  });

  it("ignores stale responses when a newer PIN request finishes first", async () => {
    const resolvers: Array<(res: Response) => void> = [];
    const fetchMock = vi.fn(
      () =>
        new Promise<Response>((resolve) => {
          resolvers.push(resolve);
        }),
    );
    vi.stubGlobal("fetch", fetchMock);

    render(<ProductDeliveryCheck contextKey="aero:v1" />);
    const input = screen.getByLabelText("Delivery PIN code");
    const submit = screen.getByRole("button", { name: "Check delivery" });

    fireEvent.change(input, { target: { value: "560001" } });
    fireEvent.click(submit);
    fireEvent.change(input, { target: { value: "700001" } });
    fireEvent.click(submit);

    await act(async () => {
      resolvers[1]!(
        new Response(
          JSON.stringify({ postalCode: "700001", serviceable: false, codAvailable: false }),
          { status: 200, headers: { "content-type": "application/json" } },
        ),
      );
    });
    await waitFor(() => {
      expect(screen.getByText(/Currently unavailable for 700001/i)).toBeInTheDocument();
    });

    // Resolve older request later; UI must retain newer 700001 verdict.
    await act(async () => {
      resolvers[0]!(
        new Response(
          JSON.stringify({ postalCode: "560001", serviceable: true, codAvailable: true }),
          { status: 200, headers: { "content-type": "application/json" } },
        ),
      );
    });
    expect(screen.getByText(/Currently unavailable for 700001/i)).toBeInTheDocument();
    expect(screen.queryByText(/Delivery available for 560001/i)).not.toBeInTheDocument();
  });
});

describe("quantity-aware summary and sticky mobile bar", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  it("multiplies unit + addons by quantity and disables CTA on invalid quantity", async () => {
    const fetchMock = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      const parsed = JSON.parse(String(init?.body ?? "{}")) as { quantity?: number };
      const qty = parsed.quantity ?? 1;
      const unitDelta = 24900; // ₹150 + ₹99
      const unitTotal = 199900 + unitDelta;
      return new Response(
        JSON.stringify({
          productId: "33333333-3333-4333-8333-000000000001",
          variantId: VARIANT_ID,
          quantity: qty,
          baseUnitPricePaise: 199900,
          addonUnitDeltaPaise: unitDelta,
          configuredUnitPricePaise: unitTotal,
          lineSubtotalPaise: unitTotal * qty,
          currency: "INR",
          inStock: true,
          configurationHash: `sha256:qty-${qty}`,
          normalizedSelections: [],
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    });
    vi.stubGlobal("fetch", fetchMock);

    render(<ProductDetailView product={buildTestProduct()} brandName="Kitroom" />);

    fireEvent.change(screen.getByLabelText(/Player Name Print/i), { target: { value: "KOHLI" } });
    fireEvent.click(screen.getByLabelText(/Sleeve Patch/i));
    fireEvent.click(screen.getByRole("button", { name: "Increase quantity" }));

    await waitFor(
      () => {
        const shell = document.querySelector('[data-slot="product-configuration-shell"]');
        expect(shell).toHaveAttribute("data-quantity", "2");
        expect(shell).toHaveAttribute("data-preview-status", "VERIFIED");
        expect(shell).toHaveAttribute("data-readiness-state", "READY_FOR_CART_INTEGRATION");
        const summary = document.querySelector(
          '[data-slot="customization-summary"]',
        ) as HTMLElement;
        expect(within(summary).getByText(/₹4,496\.00/)).toBeInTheDocument();
      },
      { timeout: 2500 },
    );

    const qtyInput = screen.getByLabelText("Quantity");
    fireEvent.change(qtyInput, { target: { value: "51" } });
    await waitFor(() => {
      const shell = document.querySelector('[data-slot="product-configuration-shell"]');
      expect(shell).toHaveAttribute("data-readiness-state", "INVALID_QUANTITY");
      const ctas = screen.getAllByRole("button", { name: "Invalid quantity" });
      expect(ctas).toHaveLength(2);
      for (const cta of ctas) {
        expect(cta).toBeDisabled();
      }
    });

    // Zero cart mutations occurred.
    const urls = fetchMock.mock.calls.map(([u]) => String(u));
    expect(urls.every((u) => u.includes("/configuration/preview"))).toBe(true);
  });

  it("unstucks StickyMobilePurchaseBar when an editable input receives focus and restores on blur", async () => {
    vi.useFakeTimers();
    render(
      <div>
        <input aria-label="Sample text" type="text" />
        <StickyMobilePurchaseBar
          configurationSummary="KR-ATKT-M"
          priceMinor={199900}
          currency="INR"
          readiness={{
            state: "READY_FOR_CART_INTEGRATION",
            ready: true,
            label: "Cart checkout coming soon",
            detail: "Ready",
            handoff: null,
          }}
        />
      </div>,
    );

    const bar = document.querySelector('[data-slot="sticky-mobile-purchase-bar"]');
    expect(bar).toHaveAttribute("data-unstuck-for-input", "false");

    const input = screen.getByLabelText("Sample text");
    act(() => {
      input.focus();
    });
    expect(bar).toHaveAttribute("data-unstuck-for-input", "true");

    act(() => {
      input.blur();
      vi.runAllTimers();
    });
    expect(bar).toHaveAttribute("data-unstuck-for-input", "false");
  });
});
