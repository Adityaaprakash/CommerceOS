import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantOrderDetailResponse,
  MerchantWorkspaceSummary,
  ShipmentResponse,
  ShippingConnectionListResponse,
  ShiprocketServiceabilityResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "ORDER_VIEW",
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
    "INTEGRATIONS_MANAGE",
  ],
  extraPermissions: [],
  mfaMandatory: false,
};

const MANAGER_NO_INTEGRATIONS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

const ORDER_CONFIRMED: MerchantOrderDetailResponse = {
  orderId: "ord-sr-1",
  orderNumber: "ORD-2026-00077",
  status: "PROCESSING",
  paymentMethod: "COD",
  ownershipType: "GUEST",
  currency: "INR",
  subtotalPaise: 229800,
  shippingPaise: 6000,
  codFeePaise: 4900,
  taxablePaise: 240700,
  taxPaise: 0,
  grandTotalPaise: 240700,
  items: [
    {
      itemId: "item-1",
      title: "Aero Training Knit Top",
      sku: "KR-ATKT-M",
      orderedQty: 1,
      allocatedQty: 1,
      shippedQty: 0,
      lineTotalPaise: 229800,
    },
  ],
  statusHistory: [
    { id: "h-1", newStatus: "CONFIRMED", actorType: "SHOPPER", occurredAt: "2026-12-25T05:00:00Z" },
  ],
};

function renderOrder(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  return render(
    <MemoryRouter initialEntries={["/orders/ord-sr-1"]}>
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

describe("Phase 9D.4 — Shiprocket orchestration, ambiguity, manual fallback, exceptions & RTO", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("masks connection info for OWNER, skips connection query for MANAGER, checks serviceability, handles ambiguity & reconciles", async () => {
    const calls: string[] = [];
    let attempt = 0;
    const baseShipment: ShipmentResponse = {
      id: "ship-sr-1",
      orderId: "ord-sr-1",
      state: "DRAFT",
      items: [{ id: "si-1", orderItemId: "item-1", quantity: 1 }],
    };
    let currentShipment: ShipmentResponse = baseShipment;

    const ownerClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: vi.fn(async (path: string, opts?: { method?: string }) => {
        calls.push(`${opts?.method ?? "GET"} ${path}`);
        if (path === "/merchant/orders/ord-sr-1") return ORDER_CONFIRMED;
        if (path === "/merchant/payments/orders/ord-sr-1") {
          return { orderId: "ord-sr-1", transactions: [], refunds: [] };
        }
        if (path === "/merchant/orders/ord-sr-1/cod-collection") {
          return {
            codCollectionId: "cod-1",
            status: "DUE",
            expectedAmountPaise: 240700,
            collectedAmountPaise: 0,
          };
        }
        if (path === "/merchant/orders/ord-sr-1/shipments") {
          return { orderId: "ord-sr-1", items: [currentShipment] };
        }
        if (path === "/merchant/orders/ord-sr-1/invoices") {
          return { orderId: "ord-sr-1", items: [] };
        }
        if (path === "/merchant/integrations/shipping") {
          return {
            connections: [
              {
                id: "conn-1",
                provider: "SHIPROCKET",
                mode: "LIVE",
                status: "ACTIVE",
                validationStatus: "VERIFIED",
                pickupLocationName: "Bengaluru Main",
                encryptionKeyId: "secret-kek-must-not-render",
                credentialVersion: 9,
              },
            ],
          } satisfies ShippingConnectionListResponse;
        }
        if (path.includes("/shiprocket/serviceability")) {
          return {
            shipmentId: "ship-sr-1",
            pickupPostcode: "560001",
            deliveryPostcode: "560038",
            weightKg: 0.5,
            cod: true,
            couriers: [
              {
                courierCompanyId: 42,
                courierName: "Delhivery Surface",
                estimatedDeliveryDays: "3",
                freightChargeInr: 72,
                codChargesInr: 25,
              },
            ],
          } satisfies ShiprocketServiceabilityResponse;
        }
        if (path === "/merchant/shipments/ship-sr-1/shiprocket/create") {
          attempt += 1;
          if (attempt === 1) {
            throw new MerchantApiError({
              kind: "SERVICE_UNAVAILABLE",
              status: 503,
              code: "SHIPPING_OUTCOME_UNRESOLVED",
              title: "Ambiguous",
              detail: "Timeout waiting for Shiprocket response.",
              retryable: true,
            });
          }
          currentShipment = {
            ...currentShipment,
            provider: "SHIPROCKET",
            providerOrderId: "SR-ORD-99",
            providerShipmentId: "SR-SHIP-99",
          };
          return currentShipment;
        }
        return {};
      }) as never,
    });

    const view = renderOrder(ownerClient);
    expect(
      await screen.findByText("Pickup: Bengaluru Main", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    // Never expose internal encryption metadata
    expect(screen.queryByText(/secret-kek-must-not-render/)).toBeNull();

    // Open Shiprocket dialog -> check courier serviceability -> timeout ambiguity -> reconcile
    fireEvent.click(await screen.findByRole("button", { name: /shiprocket actions/i }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.click(within(dialog).getByRole("button", { name: /check courier serviceability/i }));
    expect(await within(dialog).findByText("Delhivery Surface")).toBeInTheDocument();

    fireEvent.click(within(dialog).getByRole("button", { name: "Create in Shiprocket" }));
    expect(await within(dialog).findByText(/Provider outcome ambiguous/i)).toBeInTheDocument();
    expect(
      within(dialog).getByRole("button", { name: "Reconcile provider status" }),
    ).toBeInTheDocument();

    fireEvent.click(within(dialog).getByRole("button", { name: "Reconcile provider status" }));
    expect(await screen.findByText("SR-SHIP-99", { exact: true })).toBeInTheDocument();
    view.unmount();

    // MANAGER without INTEGRATIONS_MANAGE must NOT call /merchant/integrations/shipping
    const mgrCalls: string[] = [];
    const mgrClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_NO_INTEGRATIONS] })),
      request: vi.fn(async (path: string) => {
        mgrCalls.push(path);
        if (path === "/merchant/orders/ord-sr-1") return ORDER_CONFIRMED;
        if (path === "/merchant/orders/ord-sr-1/shipments")
          return { orderId: "ord-sr-1", items: [] };
        if (path === "/merchant/payments/orders/ord-sr-1") {
          return { orderId: "ord-sr-1", transactions: [], refunds: [] };
        }
        if (path === "/merchant/orders/ord-sr-1/cod-collection") {
          return {
            codCollectionId: "cod-1",
            status: "DUE",
            expectedAmountPaise: 240700,
            collectedAmountPaise: 0,
          };
        }
        if (path === "/merchant/orders/ord-sr-1/invoices")
          return { orderId: "ord-sr-1", items: [] };
        return {};
      }) as never,
    });
    renderOrder(mgrClient);
    expect(
      await screen.findByRole("heading", { level: 1, name: "ORD-2026-00077" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(mgrCalls.some((p) => p.includes("/integrations/shipping"))).toBe(false);
  }, 15000);

  it("blocks manual fallback on ambiguous operation and runs exception -> RTO -> physical receipt handoff cleanly", async () => {
    let shipment: ShipmentResponse = {
      id: "ship-rto-1",
      orderId: "ord-sr-1",
      state: "DRAFT",
      items: [{ id: "si-1", orderItemId: "item-1", quantity: 1 }],
    };

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: vi.fn(
        async (path: string, opts?: { method?: string; body?: { targetState?: string } }) => {
          if (path === "/merchant/orders/ord-sr-1") return ORDER_CONFIRMED;
          if (path === "/merchant/orders/ord-sr-1/shipments") {
            return { orderId: "ord-sr-1", items: [shipment] };
          }
          if (path === "/merchant/payments/orders/ord-sr-1") {
            return { orderId: "ord-sr-1", transactions: [], refunds: [] };
          }
          if (path === "/merchant/orders/ord-sr-1/cod-collection") {
            return {
              codCollectionId: "cod-1",
              status: "DUE",
              expectedAmountPaise: 240700,
              collectedAmountPaise: 0,
            };
          }
          if (path === "/merchant/orders/ord-sr-1/invoices")
            return { orderId: "ord-sr-1", items: [] };
          if (path === "/merchant/integrations/shipping") return { connections: [] };
          if (path === "/merchant/shipments/ship-rto-1/manual-fallback") {
            throw new MerchantApiError({
              kind: "CONFLICT",
              status: 409,
              code: "SHIPPING_OUTCOME_UNRESOLVED",
              title: "Unresolved",
              detail:
                "Cannot enable manual fallback while an external Shiprocket operation is unresolved.",
              retryable: false,
            });
          }
          if (path === "/merchant/shipments/ship-rto-1/exception" && opts?.method === "POST") {
            shipment = { ...shipment, state: "DELIVERY_EXCEPTION" };
            return shipment;
          }
          if (path === "/merchant/shipments/ship-rto-1/rto" && opts?.method === "POST") {
            shipment = {
              ...shipment,
              state: opts.body?.targetState === "RETURNED_TO_ORIGIN" ? "RETURNED_TO_ORIGIN" : "RTO",
            };
            return shipment;
          }
          return {};
        },
      ) as never,
    });

    const v1 = renderOrder(apiClient);
    fireEvent.click(
      await screen.findByRole("button", { name: /manual fallback/i }, { timeout: 5000 }),
    );
    const fbDialog = await screen.findByRole("dialog");
    fireEvent.change(within(fbDialog).getByLabelText(/fallback reason/i), {
      target: { value: "Courier outage" },
    });
    fireEvent.click(within(fbDialog).getByRole("button", { name: "Enable manual fallback" }));
    expect(
      await within(fbDialog).findByText(
        /Manual fallback blocked by unresolved provider operation/i,
      ),
    ).toBeInTheDocument();
    v1.unmount();

    // Exception -> RTO -> RETURNED_TO_ORIGIN Phase 7C inspection handoff
    shipment = { ...shipment, state: "SHIPPED", carrier: "Delhivery", trackingNumber: "AWB-RTO" };
    renderOrder(apiClient);
    fireEvent.click(
      await screen.findByRole("button", { name: /record exception/i }, { timeout: 5000 }),
    );
    fireEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", { name: "Save exception" }),
    );
    expect(await screen.findByRole("button", { name: /initiate rto/i })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /initiate rto/i }));
    fireEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", { name: "Mark RTO" }),
    );
    expect(await screen.findByRole("button", { name: /confirm rto receipt/i })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /confirm rto receipt/i }));
    fireEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Confirm physical receipt",
      }),
    );
    await waitFor(() => {
      expect(
        screen.getByText(/Physical RTO received — handed off for Phase 7C return inspection/i),
      ).toBeInTheDocument();
    });
    expect(screen.getByText("COD due")).toBeInTheDocument();
  }, 15000);
});
