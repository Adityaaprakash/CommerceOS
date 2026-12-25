import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantOrderDetailResponse,
  MerchantWorkspaceSummary,
  OrderInvoiceListResponse,
  OrderInvoiceResponse,
  OrderShipmentsResponse,
  ShipmentResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  computeCommittedQtyByOrderItem,
  computeEligibleToShipQty,
  getSafeInvoiceDownloadHref,
  validateOptionalHttpsUrl,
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

const FINANCE_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW", "FINANCE_EXPORT"],
  extraPermissions: [],
  mfaMandatory: false,
};

const BASE_ORDER: MerchantOrderDetailResponse = {
  orderId: "ord-1",
  orderNumber: "ORD-2026-00050",
  status: "CONFIRMED",
  paymentMethod: "COD",
  ownershipType: "GUEST",
  currency: "INR",
  subtotalPaise: 459600,
  discountPaise: 0,
  shippingPaise: 6000,
  codFeePaise: 4900,
  taxablePaise: 470500,
  taxPaise: 0,
  grandTotalPaise: 470500,
  exceptionFlag: false,
  createdAt: "2026-12-25T05:00:00Z",
  items: [
    {
      itemId: "item-1",
      title: "Aero Training Knit Top",
      sku: "KR-ATKT-M",
      orderedQty: 2,
      allocatedQty: 2,
      cancelledQty: 0,
      shippedQty: 0,
      deliveredQty: 0,
      unitPricePaise: 199900,
      configuredUnitPricePaise: 229800,
      lineTotalPaise: 459600,
      addons: [{ addonId: "a-1", type: "NUMBER", label: "Squad Number", inputValue: "07" }],
    },
  ],
  statusHistory: [
    { id: "h-1", newStatus: "CONFIRMED", actorType: "SHOPPER", occurredAt: "2026-12-25T05:00:00Z" },
  ],
};

function renderPage(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  return render(
    <MemoryRouter initialEntries={["/orders/ord-1"]}>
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

describe("Phase 9D.3 — manual fulfilment, partial shipments, idempotency, uncertainty & invoice downloads", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it("computes committed & eligible quantities conservatively and validates HTTPS tracking/download URLs", () => {
    const existing: ShipmentResponse[] = [
      { id: "s-1", state: "PACKED", items: [{ orderItemId: "item-1", quantity: 1 }] },
    ];
    const committed = computeCommittedQtyByOrderItem(existing);
    expect(committed.get("item-1")).toBe(1);
    expect(
      computeEligibleToShipQty(
        { itemId: "item-1", orderedQty: 2, allocatedQty: 2, cancelledQty: 0, shippedQty: 0 },
        committed,
      ),
    ).toBe(1);
    expect(validateOptionalHttpsUrl("")).toBeNull();
    expect(validateOptionalHttpsUrl("http://insecure.example.com")).not.toBeNull();
    expect(validateOptionalHttpsUrl("https://track.example.com/awb")).toBeNull();
    expect(getSafeInvoiceDownloadHref("http://127.0.0.1:19000/signed.pdf", false)).toBeNull();
    expect(getSafeInvoiceDownloadHref("http://127.0.0.1:19000/signed.pdf", true)).toBe(
      "http://127.0.0.1:19000/signed.pdf",
    );
    expect(getSafeInvoiceDownloadHref("javascript:alert(1)", true)).toBeNull();
  });

  it("executes partial create -> pack -> dispatch -> fresh signed invoice download with Idempotency-Key", async () => {
    const openSpy = vi.spyOn(window, "open").mockImplementation(() => null);
    let shipments: ShipmentResponse[] = [];
    let invoices: OrderInvoiceResponse[] = [];
    let orderState: MerchantOrderDetailResponse = { ...BASE_ORDER };
    const seenKeys: string[] = [];

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: vi.fn(
        async (
          path: string,
          init?: { method?: string; idempotencyKey?: string; body?: unknown },
        ) => {
          const method = init?.method ?? "GET";
          if (path === "/merchant/orders/ord-1") return orderState;
          if (path === "/merchant/payments/orders/ord-1") {
            return { orderId: "ord-1", transactions: [], refunds: [] };
          }
          if (path === "/merchant/orders/ord-1/cod-collection") {
            return {
              codCollectionId: "cod-1",
              status: "DUE",
              expectedAmountPaise: 470500,
              collectedAmountPaise: 0,
            };
          }
          if (path === "/merchant/orders/ord-1/shipments" && method === "GET") {
            return { orderId: "ord-1", items: shipments } satisfies OrderShipmentsResponse;
          }
          if (path === "/merchant/orders/ord-1/invoices") {
            return { orderId: "ord-1", items: invoices } satisfies OrderInvoiceListResponse;
          }
          if (path === "/merchant/orders/ord-1/shipments" && method === "POST") {
            const key = init?.idempotencyKey ?? "";
            expect(key.length).toBeGreaterThan(8);
            seenKeys.push(key);
            const s: ShipmentResponse = {
              id: "ship-1",
              orderId: "ord-1",
              state: "DRAFT",
              carrier: "Delhivery",
              trackingNumber: "AWB-1",
              items: [{ id: "si-1", orderItemId: "item-1", quantity: 1 }],
            };
            shipments = [s];
            return s;
          }
          if (path === "/merchant/shipments/ship-1/pack" && method === "POST") {
            seenKeys.push(init?.idempotencyKey ?? "");
            shipments = [{ ...shipments[0], state: "PACKED" }];
            orderState = { ...orderState, status: "PROCESSING" };
            return shipments[0];
          }
          if (path === "/merchant/shipments/ship-1/dispatch" && method === "POST") {
            seenKeys.push(init?.idempotencyKey ?? "");
            shipments = [
              {
                ...shipments[0],
                state: "SHIPPED",
                invoiceId: "inv-1",
                invoiceNumber: "KR/26-27/000001",
              },
            ];
            invoices = [
              {
                id: "inv-1",
                invoiceNumber: "KR/26-27/000001",
                documentKind: "BILL_OF_SUPPLY",
                pdfStatus: "READY",
                taxablePaise: 235250,
                taxPaise: 0,
                grandTotalPaise: 235250,
                currency: "INR",
                issuedAt: "2026-12-25T06:00:00Z",
              },
            ];
            return shipments[0];
          }
          if (path === "/merchant/invoices/inv-1") {
            return {
              ...invoices[0],
              downloadUrl: "https://storage.example.com/signed-invoice-1.pdf?sig=abc",
            };
          }
          return {};
        },
      ) as never,
    });

    renderPage(apiClient);
    expect(
      await screen.findByRole("button", { name: /create shipment/i }, { timeout: 5000 }),
    ).toBeInTheDocument();

    // Create partial shipment (qty 1 of 2)
    fireEvent.click(screen.getByRole("button", { name: /create shipment/i }));
    fireEvent.change(screen.getByLabelText(/quantity to ship for KR-ATKT-M/i), {
      target: { value: "1" },
    });
    fireEvent.click(
      within(screen.getByRole("dialog")).getByRole("button", { name: "Create shipment" }),
    );
    expect(await screen.findByRole("button", { name: /pack shipment/i })).toBeInTheDocument();

    // Pack shipment (no stock deduction or invoice yet)
    fireEvent.click(screen.getByRole("button", { name: /pack shipment/i }));
    expect(await screen.findByText(/No stock deduction or invoice yet/i)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Confirm packed" }));
    expect(await screen.findByRole("button", { name: /dispatch shipment/i })).toBeInTheDocument();

    // Dispatch shipment -> invoice ready
    fireEvent.click(screen.getByRole("button", { name: /dispatch shipment/i }));
    fireEvent.click(screen.getByRole("button", { name: "Confirm dispatch" }));
    expect(await screen.findByText("KR/26-27/000001")).toBeInTheDocument();

    // Download PDF requests fresh signed URL and opens without persisting to storage
    fireEvent.click(screen.getByRole("button", { name: /download pdf/i }));
    await waitFor(() => {
      expect(openSpy).toHaveBeenCalledWith(
        "https://storage.example.com/signed-invoice-1.pdf?sig=abc",
        "_blank",
        "noopener,noreferrer",
      );
    });
    expect(window.localStorage.length + window.sessionStorage.length).toBe(0);
    expect(seenKeys.length).toBe(3);
  }, 15000);

  it("hides mutate controls for FINANCE and blocks blind resubmit after uncertain dispatch timeout", async () => {
    const finClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FINANCE_KITROOM] })),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/orders/ord-1") return BASE_ORDER;
        if (path === "/merchant/payments/orders/ord-1") {
          return { orderId: "ord-1", transactions: [], refunds: [] };
        }
        if (path === "/merchant/orders/ord-1/cod-collection") {
          return {
            codCollectionId: "cod-1",
            status: "DUE",
            expectedAmountPaise: 470500,
            collectedAmountPaise: 0,
          };
        }
        if (path === "/merchant/orders/ord-1/shipments") {
          return {
            orderId: "ord-1",
            items: [
              {
                id: "ship-1",
                orderId: "ord-1",
                state: "PACKED",
                items: [{ orderItemId: "item-1", quantity: 1 }],
              },
            ],
          };
        }
        if (path === "/merchant/orders/ord-1/invoices") return { orderId: "ord-1", items: [] };
        return {};
      }) as never,
    });
    const finView = renderPage(finClient);
    expect(await screen.findByText("Dispatch invoices", {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /create shipment/i })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /dispatch shipment/i })).not.toBeInTheDocument();
    finView.unmount();

    const mgrClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: vi.fn(async (path: string, init?: { method?: string }) => {
        if (path === "/merchant/orders/ord-1") return BASE_ORDER;
        if (path === "/merchant/payments/orders/ord-1") {
          return { orderId: "ord-1", transactions: [], refunds: [] };
        }
        if (path === "/merchant/orders/ord-1/cod-collection") {
          return {
            codCollectionId: "cod-1",
            status: "DUE",
            expectedAmountPaise: 470500,
            collectedAmountPaise: 0,
          };
        }
        if (path === "/merchant/orders/ord-1/shipments") {
          return {
            orderId: "ord-1",
            items: [
              {
                id: "ship-1",
                orderId: "ord-1",
                state: "PACKED",
                items: [{ orderItemId: "item-1", quantity: 1 }],
              },
            ],
          };
        }
        if (path === "/merchant/orders/ord-1/invoices") return { orderId: "ord-1", items: [] };
        if (path === "/merchant/shipments/ship-1/dispatch" && init?.method === "POST") {
          throw new MerchantApiError({
            kind: "NETWORK",
            status: 0,
            code: "NETWORK_ERROR",
            title: "Timeout",
            detail: "Connection dropped.",
            retryable: true,
          });
        }
        return {};
      }) as never,
    });
    renderPage(mgrClient);
    fireEvent.click(
      await screen.findByRole("button", { name: /dispatch shipment/i }, { timeout: 5000 }),
    );
    fireEvent.click(screen.getByRole("button", { name: "Confirm dispatch" }));
    expect(await screen.findByText(/Dispatch outcome is uncertain/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Confirm dispatch" })).toBeDisabled();
  }, 15000);
});
