import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantCodCollectionView,
  MerchantOrderDetailResponse,
  MerchantWorkspaceSummary,
  OrderPaymentSummaryResponse,
  OrderShipmentsResponse,
  ShipmentTrackingHistoryResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  computeRemainingUnshippedQty,
  getSafeTrackingHref,
  sanitizeOrderReturnSearch,
} from "../features/orders/order-format";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

const FULFILMENT_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FULFILMENT",
  effectivePermissions: ["ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

const ORDER_DETAIL_COD: MerchantOrderDetailResponse = {
  orderId: "ord-1",
  orderNumber: "ORD-2026-00042",
  status: "PROCESSING",
  paymentMethod: "COD",
  ownershipType: "GUEST",
  currency: "INR",
  subtotalPaise: 299900,
  discountPaise: 20000,
  shippingPaise: 9900,
  shippingDiscountPaise: 0,
  codFeePaise: 4900,
  taxablePaise: 254152,
  cgstPaise: 15249,
  sgstPaise: 15249,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 30498,
  grandTotalPaise: 294700,
  exceptionFlag: false,
  historicalCustomerExcluded: false,
  createdAt: "2026-12-25T05:00:00Z",
  contact: {
    recipientName: "Asha Rao",
    email: "asha@example.com",
    phone: "9876543210",
  },
  shippingAddress: {
    recipientName: "Asha Rao",
    line1: "42 MG Road",
    city: "Bengaluru",
    stateCode: "KA",
    postalCode: "560001",
    country: "IN",
    phone: "9876543210",
  },
  policy: {
    supplyType: "INTRA_STATE",
    gstRegistrationType: "REGULAR",
    originStateCode: "KA",
    taxInclusivePricing: true,
    couponCode: "SAVE200",
  },
  items: [
    {
      itemId: "item-1",
      title: "Aero Training Knit Top",
      sku: "KR-ATKT-M",
      optionSignature: "Size: M",
      orderedQty: 3,
      allocatedQty: 3,
      cancelledQty: 0,
      shippedQty: 1,
      deliveredQty: 0,
      unitPricePaise: 89900,
      addonUnitTotalPaise: 10067,
      configuredUnitPricePaise: 99967,
      discountPaise: 20000,
      lineTotalPaise: 279900,
      gstRateBps: 1200,
      hsnCode: "6109",
      taxClass: "STANDARD",
      cgstPaise: 15249,
      sgstPaise: 15249,
      addons: [
        {
          addonId: "add-num",
          addonCode: "print_number",
          type: "NUMBER",
          label: "Print number",
          inputValue: "07",
          pricePaise: 5000,
        },
        {
          addonId: "add-comp",
          addonCode: "sleeve_patch",
          type: "OPTION_COMPONENT",
          label: "Sleeve patch",
          componentUnitsPerItem: 2,
          quantity: 6,
          pricePaise: 5067,
        },
      ],
    },
  ],
  statusHistory: [
    {
      id: "h-1",
      newStatus: "CONFIRMED",
      actorType: "SYSTEM",
      occurredAt: "2026-12-25T05:00:05Z",
      reason: "COD order placed",
    },
    {
      id: "h-2",
      priorStatus: "CONFIRMED",
      newStatus: "PROCESSING",
      actorType: "MERCHANT_USER",
      occurredAt: "2026-12-25T06:00:00Z",
      reason: "First partial shipment packed",
    },
  ],
};

const PAYMENT_SUMMARY_COD: OrderPaymentSummaryResponse = {
  orderId: "ord-1",
  orderStatus: "PROCESSING",
  financialExceptionPresent: false,
  transactions: [],
  refunds: [],
};

const COD_DUE: MerchantCodCollectionView = {
  codCollectionId: "cod-1",
  orderId: "ord-1",
  status: "DUE",
  expectedAmountPaise: 294700,
  collectedAmountPaise: 0,
  currency: "INR",
};

const SHIPMENTS_PARTIAL: OrderShipmentsResponse = {
  orderId: "ord-1",
  items: [
    {
      id: "ship-1",
      orderId: "ord-1",
      state: "SHIPPED",
      carrier: "Delhivery",
      trackingNumber: "AWB-12345",
      trackingUrl: "https://track.example.com/AWB-12345",
      invoiceNumber: "KR/26-27/000001",
      items: [{ id: "si-1", orderItemId: "item-1", quantity: 1 }],
      packedAt: "2026-12-25T06:00:00Z",
      shippedAt: "2026-12-25T06:30:00Z",
    },
  ],
};

const TRACKING_HISTORY: ShipmentTrackingHistoryResponse = {
  shipmentId: "ship-1",
  events: [
    {
      id: "ev-1",
      mappedState: "SHIPPED",
      source: "MERCHANT_MANUAL",
      occurredAt: "2026-12-25T06:30:00Z",
      activitySummary: "Dispatched from Bengaluru hub",
    },
  ],
};

function renderOrderDetail(
  apiClient: ReturnType<typeof createMockMerchantApiClient>,
  path = "/orders/ord-1",
) {
  return render(
    <MemoryRouter
      initialEntries={[
        {
          pathname: path,
          state: { orderReturnSearch: "?status=PROCESSING&email=drop@example.com" },
        },
      ]}
    >
      <AppProviders
        config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
        apiClient={apiClient}
        queryClient={createMerchantQueryClient()}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Phase 9D.2 — order detail snapshots, financial breakdown, independent lifecycles & RBAC", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("sanitizes return links, tracking URLs, and remaining unshipped quantity calculations", () => {
    expect(sanitizeOrderReturnSearch("?status=CONFIRMED&limit=10&email=pii@example.com")).toBe(
      "?status=CONFIRMED&limit=10",
    );
    expect(sanitizeOrderReturnSearch("javascript:alert(1)")).toBe("");
    expect(getSafeTrackingHref("https://track.example.com/123")).toBe(
      "https://track.example.com/123",
    );
    expect(getSafeTrackingHref("javascript:alert(1)")).toBeNull();
    expect(getSafeTrackingHref("http://insecure.example.com/123")).toBeNull();
    expect(
      computeRemainingUnshippedQty({
        orderedQty: 3,
        allocatedQty: 3,
        cancelledQty: 0,
        shippedQty: 1,
      }),
    ).toBe(2);
    expect(
      computeRemainingUnshippedQty({
        orderedQty: 2,
        allocatedQty: 0,
        cancelledQty: 0,
        shippedQty: 0,
      }),
    ).toBe(0);
  });

  it("renders immutable snapshots, leading-zero addons, component counts, financial GST breakdown, independent lifecycles & lazy tracking", async () => {
    const calls: string[] = [];
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: vi.fn(async (path: string) => {
        calls.push(path);
        if (path === "/merchant/orders/ord-1") return ORDER_DETAIL_COD;
        if (path === "/merchant/payments/orders/ord-1") return PAYMENT_SUMMARY_COD;
        if (path === "/merchant/orders/ord-1/cod-collection") return COD_DUE;
        if (path === "/merchant/orders/ord-1/shipments") return SHIPMENTS_PARTIAL;
        if (path === "/merchant/shipments/ship-1/tracking") return TRACKING_HISTORY;
        return {};
      }) as never,
    });

    renderOrderDetail(apiClient);

    expect(
      await screen.findByRole("heading", { level: 1, name: "ORD-2026-00042" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    // Preserves sanitized back link without PII param
    expect(screen.getByRole("link", { name: /back to orders/i })).toHaveAttribute(
      "href",
      "/orders?status=PROCESSING",
    );
    // Preserves leading zero "07" and OPTION_COMPONENT units/item
    expect(screen.getByText("07")).toBeInTheDocument();
    expect(screen.getByText(/Component units\/item: 2/)).toBeInTheDocument();
    // Authoritative GST breakdown
    expect(screen.getByText("CGST")).toBeInTheDocument();
    expect(screen.getByText("SGST")).toBeInTheDocument();
    expect(screen.getByText("COD fee")).toBeInTheDocument();
    expect(screen.getByText("₹49.00")).toBeInTheDocument();
    // Independent COD & shipment badges (wait for dependent queries)
    expect(await screen.findByText("COD due")).toBeInTheDocument();
    expect(screen.getAllByText("₹2,947.00").length).toBeGreaterThanOrEqual(2);
    expect(await screen.findByText("Invoice KR/26-27/000001")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /open carrier tracking/i })).toHaveAttribute(
      "href",
      "https://track.example.com/AWB-12345",
    );
    // Lazy tracking NOT called until expanded
    expect(calls.includes("/merchant/shipments/ship-1/tracking")).toBe(false);
    fireEvent.click(screen.getByRole("button", { name: /view tracking events/i }));
    expect(await screen.findByText("Dispatched from Bengaluru hub")).toBeInTheDocument();
    expect(calls.includes("/merchant/shipments/ship-1/tracking")).toBe(true);
  }, 15000);

  it("omits financial API calls for FULFILMENT role and renders clean anonymized & 404 states", async () => {
    const fulCalls: string[] = [];
    const fulClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_KITROOM] })),
      request: vi.fn(async (path: string) => {
        fulCalls.push(path);
        if (path === "/merchant/orders/ord-1") {
          return {
            ...ORDER_DETAIL_COD,
            historicalCustomerExcluded: true,
            anonymizedAt: "2026-12-25T07:00:00Z",
          };
        }
        if (path === "/merchant/orders/ord-1/shipments") return { orderId: "ord-1", items: [] };
        return {};
      }) as never,
    });
    const fulView = renderOrderDetail(fulClient);
    expect(
      await screen.findByText("Financial details restricted", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByText("Payment details restricted")).toBeInTheDocument();
    expect(screen.getByText("COD ledger restricted")).toBeInTheDocument();
    expect(screen.getByText(/Customer personal details have been anonymized/)).toBeInTheDocument();
    expect(fulCalls.some((p) => p.includes("/payments/") || p.includes("/cod-collection"))).toBe(
      false,
    );
    fulView.unmount();

    const notFoundClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: vi.fn(async () => {
        throw new MerchantApiError({
          kind: "NOT_FOUND",
          status: 404,
          code: "ORDER_NOT_FOUND",
          title: "Not Found",
          detail: "Order not found.",
          retryable: false,
        });
      }) as never,
    });
    renderOrderDetail(notFoundClient, "/orders/ord-other-tenant");
    expect(
      await screen.findByText("Order not found in this workspace", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
  }, 15000);
});
