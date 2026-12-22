import * as React from "react";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type {
  OrderInvoiceResponse,
  ShopperOrderDetailResponse,
  ShopperOrderPageResponse,
  ShopperOrderPaymentSummaryResponse,
  ShopperShipmentResponse,
} from "@commerceos/api-client";
import type { BrowserOrdersClient } from "../lib/orders/orders-client";
import { sanitizeExternalHttpsUrl } from "../lib/orders/orders-format";
import { GuestOrderTrackView } from "../components/orders/GuestOrderTrackView";
import { OrderDetailView } from "../components/orders/OrderDetailView";
import { OrderHistoryView } from "../components/orders/OrderHistoryView";

const ORDER_ID = "88888888-8888-4888-8888-888888888888";
const ITEM_1 = "11111111-1111-4111-8111-111111111111";
const ITEM_2 = "22222222-2222-4222-8222-222222222222";

const SAMPLE_DETAIL: ShopperOrderDetailResponse = {
  orderId: ORDER_ID,
  orderNumber: "KR-2026-00042",
  status: "PROCESSING",
  paymentMethod: "COD",
  ownershipType: "ACCOUNT",
  exceptionFlag: false,
  currency: "INR",
  subtotalPaise: 250000,
  discountPaise: 25000,
  shippingPaise: 10000,
  shippingDiscountPaise: 0,
  codFeePaise: 4900,
  taxablePaise: 225000,
  cgstPaise: 13500,
  sgstPaise: 13500,
  utgstPaise: 0,
  igstPaise: 0,
  taxPaise: 27000,
  grandTotalPaise: 266900,
  couponCode: "PLAY10",
  deliveryAddress: {
    recipientName: "Meera Nair",
    phone: "9876543210",
    line1: "42 MG Road",
    city: "Bengaluru",
    stateCode: "KA",
    postalCode: "560001",
    country: "IN",
  },
  items: [
    {
      itemId: ITEM_1,
      productId: "33333333-3333-4333-8333-333333333333",
      variantId: "44444444-4444-4444-8444-444444444444",
      sku: "KR-JRS-M",
      title: "Matchday Jersey",
      optionSignature: "SIZE:M",
      hasAddons: true,
      orderedQty: 2,
      shippedQty: 1,
      deliveredQty: 1,
      cancelledQty: 0,
      returnedQty: 0,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 100000,
      addonUnitTotalPaise: 25000,
      configuredUnitPricePaise: 125000,
      discountPaise: 25000,
      taxablePaise: 225000,
      taxPaise: 27000,
      lineTotalPaise: 250000,
      addons: [
        {
          addonId: "55555555-5555-4555-8555-555555555555",
          addonCode: "NAME_PRINT",
          type: "TEXT",
          label: "Back Name",
          inputValue: "NAIR 10",
          quantity: 1,
          pricePaise: 25000,
          taxPaise: 3000,
        },
      ],
    },
    {
      itemId: ITEM_2,
      productId: "66666666-6666-4666-8666-666666666666",
      variantId: "77777777-7777-4777-8777-777777777777",
      sku: "KR-SHORT-M",
      title: "Training Shorts",
      optionSignature: "SIZE:M",
      hasAddons: false,
      orderedQty: 1,
      shippedQty: 1,
      deliveredQty: 0,
      cancelledQty: 0,
      returnedQty: 0,
      replacementQty: 0,
      refundedQty: 0,
      unitPricePaise: 100000,
      addonUnitTotalPaise: 0,
      configuredUnitPricePaise: 100000,
      discountPaise: 0,
      taxablePaise: 100000,
      taxPaise: 12000,
      lineTotalPaise: 100000,
      addons: [],
    },
  ],
  statusHistory: [],
  createdAt: "2026-12-20T09:00:00Z",
  updatedAt: "2026-12-21T10:00:00Z",
};

const SPLIT_SHIPMENTS: readonly ShopperShipmentResponse[] = [
  {
    id: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    orderId: ORDER_ID,
    state: "DELIVERED",
    carrier: "BlueDart",
    trackingNumber: "BD1001",
    trackingUrl: "https://tracking.bluedart.example/BD1001",
    deliveredAt: "2026-12-21T08:00:00Z",
    invoiceId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
    invoiceNumber: "INV-2026-0001",
    items: [{ orderItemId: ITEM_1, quantity: 1 }],
    trackingEvents: [
      {
        mappedState: "DELIVERED",
        activitySummary: "Delivered to recipient",
        occurredAt: "2026-12-21T08:00:00Z",
      },
    ],
  },
  {
    id: "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
    orderId: ORDER_ID,
    state: "DELIVERY_EXCEPTION",
    provider: "SHIPROCKET",
    carrier: "Delhivery",
    trackingNumber: "DL2002",
    trackingUrl: "javascript:alert(1)",
    items: [{ orderItemId: ITEM_2, quantity: 1 }],
    trackingEvents: [
      {
        mappedState: "DELIVERY_EXCEPTION",
        activitySummary: "Customer unavailable",
        occurredAt: "2026-12-21T11:00:00Z",
      },
    ],
  },
];

const PAYMENT_SUMMARY: ShopperOrderPaymentSummaryResponse = {
  orderId: ORDER_ID,
  paymentStatus: "COD_DUE",
  capturedAmountPaise: 0,
  refundedAmountPaise: 0,
  pendingRefundAmountPaise: 0,
  codCollectionStatus: "DUE",
  codExpectedAmountPaise: 266900,
  currency: "INR",
  refunds: [],
};

const INVOICES: readonly OrderInvoiceResponse[] = [
  {
    id: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
    orderId: ORDER_ID,
    invoiceNumber: "INV-2026-0001",
    grandTotalPaise: 140000,
    pdfStatus: "READY",
    downloadUrl: "https://storage.commerceos.local/invoices/INV-2026-0001.pdf?sig=ok",
  },
];

function makeClient(overrides: Partial<BrowserOrdersClient> = {}): BrowserOrdersClient {
  return {
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-ord-1",
      headerName: "X-CSRF-Token",
      audience: "SHOPPER" as const,
    })),
    listOrders: vi.fn(
      async (): Promise<ShopperOrderPageResponse> => ({
        items: [
          {
            orderId: "99999999-9999-4999-8999-999999999999",
            orderNumber: "KR-2026-00041",
            status: "COMPLETED",
            paymentMethod: "PREPAID",
            ownershipType: "ACCOUNT",
            currency: "INR",
            subtotalPaise: 100000,
            discountPaise: 0,
            shippingPaise: 0,
            shippingDiscountPaise: 0,
            codFeePaise: 0,
            taxablePaise: 100000,
            taxPaise: 12000,
            grandTotalPaise: 112000,
            exceptionFlag: false,
            totalUnits: 1,
            itemPreviews: [],
            createdAt: "2026-12-19T08:00:00Z",
            updatedAt: "2026-12-19T12:00:00Z",
          },
        ],
        hasMore: false,
      }),
    ),
    getOrderDetail: vi.fn(async () => SAMPLE_DETAIL),
    listOrderShipments: vi.fn(async () => SPLIT_SHIPMENTS),
    getOrderPayments: vi.fn(async () => PAYMENT_SUMMARY),
    listOrderInvoices: vi.fn(async () => ({ items: [...INVOICES] })),
    getOrderInvoice: vi.fn(async () => INVOICES[0]!),
    listOrderCreditNotes: vi.fn(async () => ({ creditNotes: [] })),
    requestTrackingChallenge: vi.fn(async () => ({
      accepted: true,
      message:
        "If a matching guest order exists, a 6-digit verification code has been sent to that email address.",
      resendCooldownSeconds: 60,
    })),
    verifyTrackingChallenge: vi.fn(
      async (): Promise<ShopperOrderDetailResponse> => ({
        ...SAMPLE_DETAIL,
        ownershipType: "GUEST",
      }),
    ),
    getTrackedGuestOrder: vi.fn(async () => SAMPLE_DETAIL),
    listTrackedGuestShipments: vi.fn(async () => SPLIT_SHIPMENTS),
    getTrackedGuestPayments: vi.fn(async () => PAYMENT_SUMMARY),
    ...overrides,
  };
}

describe("Phase 8F.4 order history, split shipments, invoices & guest tracking", () => {
  it("sanitizes external tracking URLs to https without userinfo", () => {
    expect(sanitizeExternalHttpsUrl("https://track.example/123")).toBe("https://track.example/123");
    expect(sanitizeExternalHttpsUrl("http://track.example/123")).toBeNull();
    expect(sanitizeExternalHttpsUrl("javascript:alert(1)")).toBeNull();
    expect(sanitizeExternalHttpsUrl("https://user:pass@track.example/123")).toBeNull();
  });

  it("renders empty order history and keyset Load more pagination", async () => {
    const { unmount } = render(<OrderHistoryView initialPage={{ items: [], hasMore: false }} />);
    expect(screen.getByText(/No orders yet/i)).toBeVisible();
    unmount();

    const client = makeClient();
    render(
      <OrderHistoryView
        initialPage={{
          items: [
            {
              orderId: ORDER_ID,
              orderNumber: "KR-2026-00042",
              status: "PROCESSING",
              paymentMethod: "COD",
              ownershipType: "ACCOUNT",
              currency: "INR",
              subtotalPaise: 250000,
              discountPaise: 0,
              shippingPaise: 0,
              shippingDiscountPaise: 0,
              codFeePaise: 0,
              taxablePaise: 250000,
              taxPaise: 27000,
              grandTotalPaise: 277000,
              exceptionFlag: false,
              totalUnits: 2,
              itemPreviews: [
                {
                  productId: ITEM_1,
                  variantId: ITEM_2,
                  sku: "KR-JRS-M",
                  title: "Matchday Jersey",
                  optionSignature: "SIZE:M",
                  quantity: 2,
                  lineTotalPaise: 250000,
                },
              ],
              createdAt: "2026-12-20T09:00:00Z",
              updatedAt: "2026-12-20T09:00:00Z",
            },
          ],
          nextCursor: "cursor-1",
          hasMore: true,
        }}
        clientFactory={() => client}
      />,
    );

    expect(screen.getByText("KR-2026-00042")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: /Load more orders/i }));
    await waitFor(() => expect(screen.getByText("KR-2026-00041")).toBeVisible());
    expect(client.listOrders).toHaveBeenCalledWith("cursor-1", 10);
  });

  it("keeps order, shipment, and COD payment states distinct and drops unsafe tracking links", () => {
    render(
      <OrderDetailView
        order={SAMPLE_DETAIL}
        shipments={SPLIT_SHIPMENTS}
        paymentSummary={PAYMENT_SUMMARY}
        initialInvoices={INVOICES}
        showFinancialDocuments
      />,
    );

    expect(screen.getByText(/Order: In fulfilment/i)).toBeVisible();
    expect(screen.getByText(/Payment: Cash due on delivery/i)).toBeVisible();
    expect(screen.getByText("2 split shipments")).toBeVisible();
    expect(screen.getByText(/NAIR 10/)).toBeVisible();

    const safeTrackLinks = screen.getAllByRole("link", { name: /Track with courier/i });
    expect(safeTrackLinks).toHaveLength(1);
    expect(safeTrackLinks[0]).toHaveAttribute("href", "https://tracking.bluedart.example/BD1001");
    expect(safeTrackLinks[0]).toHaveAttribute("rel", "noopener noreferrer");

    const invLink = screen.getByRole("link", { name: /Download invoice PDF/i });
    expect(invLink).toHaveAttribute(
      "href",
      "https://storage.commerceos.local/invoices/INV-2026-0001.pdf?sig=ok",
    );
  });

  it("executes non-enumerating guest OTP tracking flow and hides guest financial document downloads", async () => {
    const client = makeClient();
    render(<GuestOrderTrackView brandName="Kitroom Athletic" clientFactory={() => client} />);

    fireEvent.change(screen.getByLabelText(/Order number/i), {
      target: { value: "KR-2026-00042" },
    });
    fireEvent.change(screen.getByLabelText(/Checkout email/i), {
      target: { value: "guest@example.com" },
    });
    fireEvent.click(screen.getByRole("button", { name: /Send verification code/i }));

    expect(await screen.findByText(/Check your email/i)).toBeVisible();
    expect(client.requestTrackingChallenge).toHaveBeenCalledWith(
      { orderNumber: "KR-2026-00042", email: "guest@example.com" },
      "csrf-ord-1",
    );

    fireEvent.change(screen.getByLabelText(/6-digit verification code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(screen.getByRole("button", { name: /Verify & view order/i }));

    expect(await screen.findByText(/Guest order verified/i)).toBeVisible();
    expect(screen.getByText("KR-2026-00042")).toBeVisible();
    expect(screen.getByText("2 split shipments")).toBeVisible();
    expect(screen.queryByText(/Invoices & credit notes/i)).toBeNull();
  });
});
