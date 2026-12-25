import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type {
  InventoryItemResponse,
  InventoryPageResponse,
  StockMovementPageResponse,
  WorkspaceListResponse,
  WorkspacePermission,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  inventoryAvailabilityDetail,
  inventoryStatus,
} from "../features/inventory/inventory-format";
import { parseThresholdInput } from "../features/inventory/validation/inventory-adjustment-validation";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

function makeWorkspaces(
  permissions: readonly ("INVENTORY_MANAGE" | "INVENTORY_FULFILMENT_ADJUST" | "CATALOG_READ")[],
  multi = false,
): WorkspaceListResponse {
  return {
    workspaces: [
      {
        tenantId: KITROOM_ID,
        name: "Kitroom",
        slug: "kitroom",
        systemRole: permissions.includes("INVENTORY_MANAGE") ? "MANAGER" : "FULFILMENT",
        effectivePermissions: [...permissions],
        mfaMandatory: false,
      },
      ...(multi
        ? [
            {
              tenantId: LOOMCRAFT_ID,
              name: "Loomcraft Goods",
              slug: "loomcraft",
              systemRole: "MANAGER" as const,
              effectivePermissions: ["INVENTORY_MANAGE"] satisfies WorkspacePermission[],
              mfaMandatory: false,
            },
          ]
        : []),
    ],
  };
}

const LOW_AT_BOUNDARY_ITEM: InventoryItemResponse = {
  id: "inv-1",
  variantId: "var-1",
  productId: "prod-1",
  productTitle: "Aero Knit Top",
  sku: "KR-ATKT-M",
  locationName: "Main Warehouse",
  locationCode: "MAIN",
  onHand: 10,
  reserved: 3,
  allocated: 2,
  quarantine: 2,
  available: 5,
  threshold: 5,
  lowStock: true,
  lowStockAlertActive: true,
  version: 4,
  updatedAt: "2026-12-25T09:00:00Z",
};

const ZERO_STOCK_ITEM: InventoryItemResponse = {
  ...LOW_AT_BOUNDARY_ITEM,
  id: "inv-zero",
  sku: "KR-MTSJ-L",
  productTitle: "Meridian Track Jacket",
  onHand: 0,
  reserved: 0,
  allocated: 0,
  quarantine: 3,
  available: 0,
  threshold: 0,
  lowStock: true,
  lowStockAlertActive: true,
  version: 2,
};

function renderRoute(
  request: ReturnType<typeof vi.fn>,
  path = "/inventory/inv-1",
  permissions: readonly ("INVENTORY_MANAGE" | "INVENTORY_FULFILMENT_ADJUST" | "CATALOG_READ")[] = [
    "INVENTORY_MANAGE",
    "INVENTORY_FULFILMENT_ADJUST",
    "CATALOG_READ",
  ],
) {
  const api = createMockMerchantApiClient({
    listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces(permissions)),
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

describe("Phase 9C.4 — threshold validation and status boundary helpers", () => {
  it("validates non-negative 32-bit integer thresholds and distinguishes boundary vs zero stock", () => {
    expect(parseThresholdInput("0")).toEqual({ ok: true, value: 0 });
    expect(parseThresholdInput("2147483647")).toEqual({ ok: true, value: 2147483647 });
    for (const bad of ["", " ", "-1", "2.5", "+2", "1e2", "2147483648"]) {
      expect(parseThresholdInput(bad).ok).toBe(false);
    }

    expect(inventoryStatus(LOW_AT_BOUNDARY_ITEM)).toEqual({
      label: "Low stock",
      tone: "warning",
    });
    expect(inventoryAvailabilityDetail(LOW_AT_BOUNDARY_ITEM)).toContain("5 <= 5");

    expect(inventoryStatus(ZERO_STOCK_ITEM)).toEqual({
      label: "Unavailable",
      tone: "danger",
    });
    expect(inventoryAvailabilityDetail(ZERO_STOCK_ITEM)).toContain("Out of stock");
    expect(inventoryAvailabilityDetail(ZERO_STOCK_ITEM)).toContain("included in low-stock filter");
  });
});

describe("Phase 9C.4 — threshold management, commitment/quarantine visibility, and low-stock filtering", () => {
  it("updates low-stock threshold with If-Match, validates input, and recovers from 412 conflicts", async () => {
    let currentVersion = 4;
    let currentThreshold = 5;
    let patchCalls = 0;

    const request = vi.fn(
      async (
        path: string,
        opts: { method: string; ifMatchVersion?: number | string; body?: unknown },
      ) => {
        if (path === "/merchant/inventory/inv-1" && opts.method === "GET") {
          return {
            ...LOW_AT_BOUNDARY_ITEM,
            version: currentVersion,
            threshold: currentThreshold,
            lowStock: (LOW_AT_BOUNDARY_ITEM.available ?? 0) <= currentThreshold,
          };
        }
        if (path.includes("/movements")) {
          return {
            items: [
              {
                id: "mov-reserve",
                type: "RESERVE",
                deltaReserved: 3,
                referenceType: "ORDER",
                reason: "Checkout reservation hold",
                occurredAt: "2026-12-25T08:30:00Z",
              },
              {
                id: "mov-quar",
                type: "QUARANTINE_MOVE",
                deltaOnHand: -1,
                deltaQuarantine: 1,
                referenceType: "INVENTORY_ADJUSTMENT",
                reason: "Seam inspection quarantine",
                occurredAt: "2026-12-25T08:00:00Z",
              },
            ],
            hasMore: false,
          } satisfies StockMovementPageResponse;
        }
        if (path === "/merchant/inventory/inv-1/threshold" && opts.method === "PATCH") {
          patchCalls += 1;
          if (patchCalls === 1) {
            currentVersion = 5;
            throw new MerchantApiError({
              kind: "PRECONDITION_FAILED",
              status: 412,
              code: "PRECONDITION_FAILED",
              title: "ETag mismatch",
              detail: "Inventory item ETag mismatch; reload and retry.",
            });
          }
          expect(opts.ifMatchVersion).toBe(5);
          currentThreshold = (opts.body as { threshold: number }).threshold;
          currentVersion = 6;
          return {
            ...LOW_AT_BOUNDARY_ITEM,
            threshold: currentThreshold,
            version: currentVersion,
            lowStock: (LOW_AT_BOUNDARY_ITEM.available ?? 0) <= currentThreshold,
            lowStockAlertActive: false,
          };
        }
        throw new Error(`Unexpected ${opts.method} ${path}`);
      },
    );

    const view = renderRoute(request);
    await screen.findByRole("heading", { level: 1, name: "Aero Knit Top" }, { timeout: 5000 });

    // Commitment math & quarantine isolation (never double-subtracted, zero unsupported actions)
    expect(
      screen.getByText(/On hand \(10\) − Reserved \(3\) − Allocated \(2\) =/i),
    ).toBeInTheDocument();
    expect(screen.getByText(/never counted inside On hand/i)).toBeInTheDocument();
    expect(
      (
        await screen.findAllByText(
          /Quarantine transfer \(INVENTORY_ADJUSTMENT\)|Reserved \(ORDER\)/,
        )
      ).length,
    ).toBeGreaterThanOrEqual(2);
    expect(screen.queryByRole("button", { name: /release reservation/i })).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /return/i })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Edit threshold" }));
    const dialog = await screen.findByRole("dialog", { name: "Edit low-stock threshold" });
    const input = within(dialog).getByLabelText(/Low-stock threshold/);

    // Invalid threshold rejected client-side without PATCH
    fireEvent.change(input, { target: { value: "-2" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save threshold" }));
    expect(await within(dialog).findByText(/non-negative whole number/i)).toBeInTheDocument();
    expect(patchCalls).toBe(0);

    // Valid threshold hits 412 conflict -> preserves input -> reload latest -> saves with v5
    fireEvent.change(input, { target: { value: "2" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save threshold" }));
    await within(dialog).findByText("Inventory record changed elsewhere");
    expect(input).toHaveValue("2");

    fireEvent.click(within(dialog).getByRole("button", { name: "Reload latest" }));
    await waitFor(() => expect(within(dialog).getByText(/\(v5\)/)).toBeInTheDocument());
    fireEvent.click(within(dialog).getByRole("button", { name: "Save threshold" }));
    await screen.findByText("Threshold updated");
    expect(screen.getByText(/updated to 2 \(v6\)/i)).toBeInTheDocument();
    view.unmount();
  });

  it("hides threshold mutation from FULFILMENT and preserves low-stock list context across restock and pagination", async () => {
    const fulfilView = renderRoute(
      vi.fn(async (path: string) =>
        path.includes("/movements") ? { items: [], hasMore: false } : LOW_AT_BOUNDARY_ITEM,
      ),
      "/inventory/inv-1",
      ["INVENTORY_FULFILMENT_ADJUST"],
    );
    await screen.findByRole("heading", { level: 1, name: "Aero Knit Top" });
    expect(screen.queryByRole("button", { name: "Edit threshold" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Adjust stock" })).toBeInTheDocument();
    fulfilView.unmount();

    // Preserves ?lowStock=true context from list -> detail -> All inventory and handles empty page 2 recovery
    let restocked = false;
    const listRequest = vi.fn(async (path: string) => {
      if (path.startsWith("/merchant/inventory?")) {
        if (path.includes("cursor=page-2")) {
          return {
            items: restocked ? [] : [ZERO_STOCK_ITEM],
            hasMore: false,
          } satisfies InventoryPageResponse;
        }
        return {
          items: restocked ? [] : [LOW_AT_BOUNDARY_ITEM],
          nextCursor: restocked ? undefined : "page-2",
          hasMore: !restocked,
        } satisfies InventoryPageResponse;
      }
      if (path === "/merchant/inventory/inv-1") return LOW_AT_BOUNDARY_ITEM;
      if (path === "/merchant/inventory/inv-zero") return ZERO_STOCK_ITEM;
      if (path.includes("/movements")) return { items: [], hasMore: false };
      if (path === "/merchant/inventory/adjustments") {
        restocked = true;
        return {
          adjustmentId: "adj-1",
          movementId: "mov-1",
          inventoryId: "inv-zero",
          resultingOnHand: 5,
          lowStock: false,
          version: 3,
        };
      }
      throw new Error(`Unexpected ${path}`);
    });

    const listView = renderRoute(listRequest, "/inventory?lowStock=true");
    await screen.findByText("Aero Knit Top", {}, { timeout: 5000 });
    expect(screen.getByLabelText("Stock status")).toHaveValue("true");

    // Page 2 under ?lowStock=true -> item leaves after restock -> empty page 2 recovery
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    await screen.findByText("Meridian Track Jacket");
    expect(screen.getByText("Unavailable")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Adjust stock for KR-MTSJ-L" }));
    const adjDialog = await screen.findByRole("dialog", { name: "Adjust stock" });
    await waitFor(() =>
      expect(within(adjDialog).getByRole("button", { name: "Save adjustment" })).toBeEnabled(),
    );
    fireEvent.change(within(adjDialog).getByLabelText(/Adjustment reason/), {
      target: { value: "RESTOCK" },
    });
    fireEvent.change(within(adjDialog).getByLabelText(/Quantity change/), {
      target: { value: "5" },
    });
    fireEvent.change(within(adjDialog).getByLabelText(/Reason details/), {
      target: { value: "Replenished pallet" },
    });
    fireEvent.click(within(adjDialog).getByRole("button", { name: "Save adjustment" }));
    await screen.findByText("No remaining items on this page");
    fireEvent.click(screen.getByRole("button", { name: "Reset to first page" }));
    await screen.findByText("No low-stock items");
    listView.unmount();

    // Preserving ?lowStock=true back from detail
    const navView = renderRoute(
      vi.fn(async (path: string) =>
        path.startsWith("/merchant/inventory?")
          ? { items: [LOW_AT_BOUNDARY_ITEM], hasMore: false }
          : path.includes("/movements")
            ? { items: [], hasMore: false }
            : LOW_AT_BOUNDARY_ITEM,
      ),
      "/inventory?lowStock=true",
    );
    fireEvent.click(await screen.findByRole("link", { name: "Aero Knit Top" }));
    await screen.findByRole("heading", { level: 1, name: "Aero Knit Top" });
    fireEvent.click(screen.getByRole("link", { name: "All inventory" }));
    await screen.findByText("Showing current-page items matching Available <= Threshold", {
      exact: false,
    });
    expect(screen.getByLabelText("Stock status")).toHaveValue("true");
    navView.unmount();
  });
});
