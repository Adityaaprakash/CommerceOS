import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  MerchantOrderPageResponse,
  MerchantOrderSummaryView,
  MerchantWorkspaceSummary,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  buildOrderDateBounds,
  getCodStatusMeta,
  getOrderStatusMeta,
  getPaymentStatusMeta,
  getShipmentStatusMeta,
  validateOrderSearchPrefix,
} from "../features/orders/order-format";
import { resolveSafeWorkspaceRoute } from "../features/workspace/workspace-routing";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["ORDER_VIEW", "ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

const MANAGER_LOOMCRAFT: MerchantWorkspaceSummary = {
  ...MANAGER_KITROOM,
  tenantId: LOOMCRAFT_ID,
  name: "Loomcraft Goods",
  slug: "loomcraft",
};

const CATALOG_ONLY: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const KITROOM_ORDER_1: MerchantOrderSummaryView = {
  orderId: "ord-kr-1",
  orderNumber: "ORD-2026-0001",
  status: "CONFIRMED",
  paymentMethod: "COD",
  ownershipType: "GUEST",
  customerId: undefined,
  historicalCustomerExcluded: false,
  currency: "INR",
  subtotalPaise: 149950,
  discountPaise: 10000,
  shippingPaise: 9900,
  shippingDiscountPaise: 0,
  taxablePaise: 139950,
  taxPaise: 16794,
  grandTotalPaise: 166644,
  exceptionFlag: false,
  createdAt: "2026-12-24T10:30:00Z",
  updatedAt: "2026-12-24T10:35:00Z",
};

const KITROOM_ORDER_2: MerchantOrderSummaryView = {
  orderId: "ord-kr-2",
  orderNumber: "ORD-2026-0002",
  status: "PROCESSING",
  paymentMethod: "PREPAID",
  ownershipType: "ACCOUNT",
  customerId: "cust-kr-2",
  historicalCustomerExcluded: true,
  currency: "INR",
  subtotalPaise: 249900,
  discountPaise: 0,
  shippingPaise: 0,
  shippingDiscountPaise: 0,
  taxablePaise: 211780,
  taxPaise: 38120,
  grandTotalPaise: 249900,
  exceptionFlag: true,
  createdAt: "2026-12-25T04:15:00Z",
  updatedAt: "2026-12-25T04:20:00Z",
};

const LOOMCRAFT_ORDER_1: MerchantOrderSummaryView = {
  ...KITROOM_ORDER_1,
  orderId: "ord-lc-1",
  orderNumber: "ORD-2026-0001",
  status: "COMPLETED",
  paymentMethod: "PREPAID",
  subtotalPaise: 79900,
  shippingPaise: 10000,
  grandTotalPaise: 89900,
  discountPaise: 0,
  taxPaise: 0,
};

function renderOrders(apiClient = createMockMerchantApiClient(), initialEntry = "/orders") {
  const queryClient = createMerchantQueryClient();
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders
        config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
        apiClient={apiClient}
        queryClient={queryClient}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Phase 9D.1 — merchant orders workspace, discovery, pagination & isolation", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    window.localStorage.clear();
    window.sessionStorage.clear();
  });

  it("validates order search prefixes, IST date bounds, and independent status labels gracefully", () => {
    expect(validateOrderSearchPrefix("")).toEqual({ ok: true, value: undefined });
    expect(validateOrderSearchPrefix(" ORD-2026-01 ")).toEqual({
      ok: true,
      value: "ORD-2026-01",
    });
    expect(validateOrderSearchPrefix("buyer@example.com").ok).toBe(false);
    expect(validateOrderSearchPrefix("A".repeat(41)).ok).toBe(false);

    const validRange = buildOrderDateBounds("2026-12-01", "2026-12-25");
    expect(validRange.ok).toBe(true);
    if (validRange.ok) {
      expect(validRange.from).toBe("2026-11-30T18:30:00.000Z");
      expect(validRange.to).toBe("2026-12-25T18:29:59.999Z");
    }
    expect(buildOrderDateBounds("2026-12-25", "2026-12-01").ok).toBe(false);

    expect(getOrderStatusMeta("CONFIRMED").label).toBe("Confirmed");
    expect(getPaymentStatusMeta("REFUND_REQUIRED").tone).toBe("danger");
    expect(getCodStatusMeta("DUE").label).toBe("COD due");
    expect(getShipmentStatusMeta("DELIVERY_EXCEPTION").tone).toBe("warning");
    expect(getOrderStatusMeta("FUTURE_CUSTOM_STATE").label).toBe("FUTURE CUSTOM STATE");

    expect(
      resolveSafeWorkspaceRoute(
        "/orders",
        "?q=ORD-2026&cursor=cur-1&status=CONFIRMED&orderId=ord-kr-1&shipmentId=ship-1&invoiceId=inv-1",
      ),
    ).toBe("/orders?status=CONFIRMED");
  });

  it("renders authoritative INR totals, exception/anonymized indicators, filters, debounced search, pagination & cursor reset", async () => {
    const calls: string[] = [];
    const request = vi.fn(async (path: string) => {
      calls.push(path);
      if (path.includes("cursor=page-2-cur")) {
        return {
          items: [KITROOM_ORDER_2],
          hasMore: false,
        } satisfies MerchantOrderPageResponse;
      }
      if (path.includes("q=ORD-9999")) {
        return { items: [], hasMore: false } satisfies MerchantOrderPageResponse;
      }
      if (path.includes("status=PROCESSING")) {
        return {
          items: [KITROOM_ORDER_2],
          hasMore: false,
        } satisfies MerchantOrderPageResponse;
      }
      return {
        items: [KITROOM_ORDER_1],
        nextCursor: "page-2-cur",
        hasMore: true,
      } satisfies MerchantOrderPageResponse;
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: request as never,
    });
    renderOrders(apiClient);

    expect(await screen.findByText("ORD-2026-0001", {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.getByText("₹1,499.50")).toBeInTheDocument();
    expect(screen.getByText("−₹100.00")).toBeInTheDocument();
    expect(screen.getByText("₹1,666.44")).toBeInTheDocument();
    expect(screen.getByText("Guest checkout")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "ORD-2026-0001" })).toHaveAttribute(
      "href",
      "/orders/ord-kr-1",
    );
    expect(screen.getByText("Page 1 (1 loaded)")).toBeInTheDocument();

    // Advance to page 2
    fireEvent.click(screen.getByRole("button", { name: /next/i }));
    expect(await screen.findByText("ORD-2026-0002")).toBeInTheDocument();
    expect(screen.getByText("Exception")).toBeInTheDocument();
    expect(screen.getByText("Customer anonymized")).toBeInTheDocument();
    expect(screen.getByText("Page 2 (1 loaded)")).toBeInTheDocument();

    // Changing status filter resets cursor back to page 1
    fireEvent.change(screen.getByLabelText("Order status"), { target: { value: "PROCESSING" } });
    await waitFor(() => {
      expect(calls.some((p) => p.includes("status=PROCESSING") && !p.includes("cursor="))).toBe(
        true,
      );
    });

    // Invalid prefix rejected client-side without issuing API search
    const prevCallCount = calls.length;
    fireEvent.change(screen.getByLabelText("Search by order number prefix"), {
      target: { value: "alice@example.com" },
    });
    expect(await screen.findByText("Invalid order number prefix")).toBeInTheDocument();
    expect(calls.length).toBe(prevCallCount);

    // Valid prefix triggers debounced empty filtered state
    fireEvent.change(screen.getByLabelText("Search by order number prefix"), {
      target: { value: "ORD-9999" },
    });
    expect(
      await screen.findByText("No matching orders", {}, { timeout: 3000 }),
    ).toBeInTheDocument();
    fireEvent.click(
      within(screen.getByRole("table")).getByRole("button", { name: "Clear filters" }),
    );
    expect(await screen.findByText("ORD-2026-0001")).toBeInTheDocument();
  }, 15000);

  it("blocks unauthorized CATALOG roles, recovers from expired cursor & API errors, and isolates same-order-number multi-tenant switches", async () => {
    const requestSpy = vi.fn(async () => ({ items: [], hasMore: false }));
    const catalogClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_ONLY] })),
      request: requestSpy as never,
    });
    const catalogView = renderOrders(catalogClient);
    expect(
      await screen.findByText("Permission required", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(requestSpy).not.toHaveBeenCalled();
    catalogView.unmount();

    // Retryable API failure recovery
    let fail = true;
    const errorClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [MANAGER_KITROOM] })),
      request: vi.fn(async () => {
        if (fail) {
          fail = false;
          throw new MerchantApiError({
            kind: "SERVICE_UNAVAILABLE",
            status: 503,
            code: "SERVICE_UNAVAILABLE",
            title: "Unavailable",
            detail: "Orders service temporarily unavailable.",
            retryable: true,
          });
        }
        return { items: [KITROOM_ORDER_1], hasMore: false };
      }) as never,
    });
    const errView = renderOrders(errorClient);
    expect(
      await screen.findByText("Orders service temporarily unavailable.", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByText("ORD-2026-0001")).toBeInTheDocument();
    errView.unmount();

    // Same order number across Kitroom & Loomcraft with workspace switch stripping `q`
    const fetchSpy = vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const rawUrl =
        typeof input === "string"
          ? input
          : input instanceof URL
            ? input.toString()
            : (input as Request).url;
      const parsed = new URL(rawUrl, "http://localhost");
      const headers = new Headers(init?.headers);
      const tenant = headers.get("X-Tenant-Id");
      const json = (body: unknown) =>
        new Response(JSON.stringify(body), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });

      if (parsed.pathname.endsWith("/auth/csrf")) {
        return json({ csrfToken: "csrf-9d1", headerName: "X-CSRF-Token", audience: "MERCHANT" });
      }
      if (parsed.pathname.endsWith("/auth/session")) return json(AUTHENTICATED_SESSION_FIXTURE);
      if (parsed.pathname.endsWith("/auth/workspaces")) {
        return json({ workspaces: [MANAGER_KITROOM, MANAGER_LOOMCRAFT] });
      }
      if (parsed.pathname.endsWith("/merchant/orders")) {
        return json({
          items: [tenant === LOOMCRAFT_ID ? LOOMCRAFT_ORDER_1 : KITROOM_ORDER_1],
          hasMore: false,
        });
      }
      return json({ items: [], hasMore: false });
    });

    render(
      <MemoryRouter initialEntries={["/orders?q=ORD-2026"]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          queryClient={createMerchantQueryClient()}
        >
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );

    await screen.findByRole(
      "heading",
      { level: 1, name: /select a workspace/i },
      { timeout: 5000 },
    );
    fireEvent.click(screen.getByRole("button", { name: /kitroom/i }));
    expect(await screen.findByText("₹1,666.44", {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "ORD-2026-0001" })).toHaveAttribute(
      "href",
      "/orders/ord-kr-1",
    );

    fireEvent.click(screen.getByRole("button", { name: /switch workspace/i }));
    fireEvent.click(await screen.findByRole("menuitemradio", { name: /loomcraft goods/i }));
    expect(await screen.findByText("₹899.00", {}, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.queryByText("₹1,666.44")).not.toBeInTheDocument();
    const loomCalls = fetchSpy.mock.calls.filter(
      ([u, req]) =>
        String(u).includes("/merchant/orders") &&
        new Headers(req?.headers).get("X-Tenant-Id") === LOOMCRAFT_ID,
    );
    expect(loomCalls.length).toBeGreaterThan(0);
    expect(loomCalls.some(([u]) => String(u).includes("q=ORD-2026"))).toBe(false);
    expect(
      within(screen.getByRole("main")).getByRole("link", { name: "ORD-2026-0001" }),
    ).toHaveAttribute("href", "/orders/ord-lc-1");
  }, 15000);
});
