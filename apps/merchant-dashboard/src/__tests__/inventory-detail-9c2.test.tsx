import { describe, expect, it, vi } from "vitest";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  InventoryItemResponse,
  StockMovementPageResponse,
  WorkspaceListResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const workspace: WorkspaceListResponse = {
  workspaces: [
    {
      tenantId: "11111111-1111-4111-8111-111111111111",
      name: "Kitroom",
      slug: "kitroom",
      systemRole: "FULFILMENT",
      effectivePermissions: ["INVENTORY_FULFILMENT_ADJUST", "CATALOG_READ"],
      mfaMandatory: false,
    },
  ],
};
const item: InventoryItemResponse = {
  id: "item-1",
  sku: "KIT-M",
  productId: "prod-1",
  productTitle: "Jersey",
  locationName: "Main",
  onHand: 10,
  reserved: 2,
  allocated: 3,
  quarantine: 4,
  available: 5,
  threshold: 0,
  version: 7,
};
function setup(request: ReturnType<typeof vi.fn>, path = "/inventory/item-1", ws = workspace) {
  const api = createMockMerchantApiClient({
    listAuthorizedWorkspaces: vi.fn(async () => ws),
    request: request as never,
  });
  return render(
    <MemoryRouter initialEntries={[path]}>
      <AppProviders apiClient={api} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Inventory detail and immutable history", () => {
  it("loads a direct detail route and displays authoritative bucket changes and results", async () => {
    const request = vi.fn(async (path: string) =>
      path.includes("/movements")
        ? ({
            items: [
              {
                id: "move-1",
                type: "ALLOCATE",
                deltaOnHand: 0,
                deltaReserved: -2,
                deltaAllocated: 2,
                deltaQuarantine: 0,
                resultingOnHand: 10,
                resultingReserved: 0,
                resultingAllocated: 2,
                resultingQuarantine: 4,
                reason: "Order allocated",
                referenceType: "ORDER",
                occurredAt: "2026-12-24T10:00:00Z",
              },
            ],
            hasMore: false,
          } satisfies StockMovementPageResponse)
        : item,
    );
    const view = setup(request);
    await screen.findByRole("heading", { level: 1, name: "Jersey" }, { timeout: 5000 });
    expect(screen.getByText(/SKU KIT-M/)).toBeInTheDocument();
    expect(screen.getByText("Sellable physical stock before commitments")).toBeInTheDocument();
    const row = (await screen.findByText("Order allocated")).closest("tr")!;
    expect(within(row).getByText("-2")).toBeInTheDocument();
    expect(within(row).getByText("+2")).toBeInTheDocument();
    expect(within(row).getByText(/On hand: 10/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "View product" })).toHaveAttribute(
      "href",
      "/products/prod-1",
    );
    expect(within(row).queryByRole("button")).not.toBeInTheDocument();
    view.unmount();
  });

  it("supports history cursor pagination and unknown movement types", async () => {
    const request = vi.fn(async (path: string) => {
      if (!path.includes("/movements")) return item;
      if (path.includes("cursor=next"))
        return {
          items: [{ id: "move-2", type: "FUTURE_TYPE", reason: "Future event" }],
          hasMore: false,
        };
      return {
        items: [{ id: "move-1", type: "RESERVE", deltaReserved: 1, reason: "Reserved for order" }],
        hasMore: true,
        nextCursor: "next",
      };
    });
    const view = setup(request);
    await screen.findByText("Reserved for order");
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    await screen.findByText("Unknown movement (FUTURE_TYPE)");
    fireEvent.click(screen.getByRole("button", { name: "Previous" }));
    await screen.findByText("Reserved for order");
    view.unmount();
  });

  it("distinguishes dispatch, return, and quarantine bucket changes", async () => {
    const request = vi.fn(async (path: string) =>
      path.includes("/movements")
        ? {
            items: [
              { id: "dispatch", type: "DISPATCH", deltaOnHand: -2, deltaAllocated: -2 },
              { id: "return", type: "RETURN_RESTOCK", deltaOnHand: 1 },
              { id: "quarantine", type: "RETURN_QUARANTINE", deltaQuarantine: 1 },
            ],
            hasMore: false,
          }
        : item,
    );
    const view = setup(request);
    const dispatch = (await screen.findByText("Dispatched")).closest("tr")!;
    expect(within(dispatch).getAllByText("-2")).toHaveLength(2);
    const restock = screen.getByText("Return restocked").closest("tr")!;
    expect(within(restock).getByText("+1")).toBeInTheDocument();
    const quarantine = screen.getByText("Return quarantined").closest("tr")!;
    expect(within(quarantine).getByText("Quarantine:")).toBeInTheDocument();
    expect(within(quarantine).queryByText("On hand:")).not.toBeInTheDocument();
    view.unmount();
  });

  it("recovers from an invalid movement cursor and renders empty history", async () => {
    const request = vi.fn(async (path: string) => {
      if (!path.includes("/movements")) return { ...item, available: 0 };
      if (path.includes("cursor=bad"))
        throw new MerchantApiError({
          kind: "VALIDATION",
          status: 400,
          code: "INVALID_CURSOR",
          title: "Invalid cursor",
          detail: "Invalid cursor",
        });
      return { items: [{ id: "move-1", type: "INITIALIZE" }], hasMore: true, nextCursor: "bad" };
    });
    const view = setup(request);
    await screen.findByText("Initial stock");
    expect(screen.getByText("Unavailable")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    fireEvent.click(await screen.findByRole("button", { name: "Reset to first page" }));
    await screen.findByText("Initial stock");
    view.unmount();

    const empty = setup(
      vi.fn(async (path: string) =>
        path.includes("/movements") ? { items: [], hasMore: false } : item,
      ),
    );
    expect(await screen.findByText("No movement history")).toBeInTheDocument();
    empty.unmount();
  });

  it("does not request history when detail access is rejected", async () => {
    const request = vi.fn(async (_path: string) => {
      throw new MerchantApiError({
        kind: "NOT_FOUND",
        status: 404,
        code: "NOT_FOUND",
        title: "Not found",
        detail: "Inventory item was not found.",
      });
    });
    const view = setup(request);
    await screen.findByText("Unable to load inventory record");
    expect(request.mock.calls.every(([path]) => !String(path).includes("/movements"))).toBe(true);
    view.unmount();
  });

  it("allows recovery from a history service error without losing the balance", async () => {
    let historyCalls = 0;
    const request = vi.fn(async (path: string) => {
      if (!path.includes("/movements")) return item;
      if (++historyCalls === 1)
        throw new MerchantApiError({
          kind: "SERVER_ERROR",
          status: 500,
          code: "INTERNAL_ERROR",
          title: "Unavailable",
          detail: "History temporarily unavailable.",
        });
      return { items: [], hasMore: false };
    });
    const view = setup(request);
    expect(await screen.findByText("History temporarily unavailable.")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Jersey", level: 1 })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    await screen.findByText("No movement history");
    view.unmount();
  });

  it("blocks a direct detail route without effective inventory permission", async () => {
    const request = vi.fn(async (_path: string) => item);
    const denied: WorkspaceListResponse = {
      workspaces: [
        {
          tenantId: "11111111-1111-4111-8111-111111111111",
          name: "Kitroom",
          systemRole: "CATALOG",
          effectivePermissions: ["CATALOG_READ"],
        },
      ],
    };
    const view = setup(request, "/inventory/item-1", denied);
    expect(await screen.findByText("Permission required")).toBeInTheDocument();
    expect(request).not.toHaveBeenCalled();
    view.unmount();
  });

  it("leaves an old detail route and ignores a delayed history response on workspace switch", async () => {
    const loomId = "22222222-2222-4222-8222-222222222222";
    const multiWorkspace: WorkspaceListResponse = {
      workspaces: [
        ...workspace.workspaces!,
        {
          tenantId: loomId,
          name: "Loomcraft Goods",
          slug: "loomcraft",
          systemRole: "FULFILMENT",
          effectivePermissions: ["INVENTORY_FULFILMENT_ADJUST"],
        },
      ],
    };
    let resolveHistory!: (value: StockMovementPageResponse) => void;
    const delayedHistory = new Promise<StockMovementPageResponse>((resolve) => {
      resolveHistory = resolve;
    });
    const request = vi.fn(async (path: string) => {
      if (path === "/merchant/inventory/item-1") return item;
      if (path.includes("/item-1/movements")) return delayedHistory;
      if (path.startsWith("/merchant/inventory"))
        return {
          items: [{ ...item, id: "item-2", productTitle: "Loomcraft linen", sku: "KIT-M" }],
          hasMore: false,
        };
      throw new Error(`Unexpected request: ${path}`);
    });
    const view = setup(request, "/inventory/item-1", multiWorkspace);
    await screen.findByRole("heading", { name: /select a workspace/i });
    fireEvent.click(screen.getByRole("button", { name: /kitroom/i }));
    await screen.findByRole("heading", { name: "Jersey", level: 1 });
    fireEvent.click(screen.getByRole("button", { name: /switch workspace \(current: kitroom\)/i }));
    fireEvent.click(screen.getByRole("menuitemradio", { name: /loomcraft goods/i }));
    await screen.findByText("Loomcraft linen");
    await act(async () => {
      resolveHistory({
        items: [{ id: "old", type: "RESERVE", reason: "Kitroom private history" }],
        hasMore: false,
      });
      await delayedHistory;
    });
    await waitFor(() =>
      expect(screen.queryByText("Kitroom private history")).not.toBeInTheDocument(),
    );
    expect(screen.queryByRole("heading", { name: "Jersey", level: 1 })).not.toBeInTheDocument();
    view.unmount();
  });
});
