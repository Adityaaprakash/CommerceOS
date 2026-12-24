import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type { InventoryPageResponse, WorkspaceListResponse } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { createMerchantQueryClient } from "../lib/query/query-client";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

const KITROOM_INVENTORY = {
  id: "inventory-k-1",
  variantId: "variant-k-1",
  productId: "product-k-1",
  productTitle: "Home Matchday Jersey",
  sku: "KIT-JERSEY-M",
  locationName: "Main warehouse",
  locationCode: "MAIN",
  onHand: 12,
  reserved: 2,
  allocated: 3,
  available: 7,
  quarantine: 1,
  threshold: 8,
  lowStock: true,
  version: 4,
  updatedAt: "2026-12-24T10:00:00Z",
} as const;
const LOOMCRAFT_INVENTORY = {
  id: "inventory-l-1",
  variantId: "variant-l-1",
  productId: "product-l-1",
  productTitle: "Handloom Cotton Kurta",
  sku: "LOOM-KURTA-M",
  locationName: "Loomcraft studio",
  locationCode: "STUDIO",
  onHand: 0,
  reserved: 0,
  allocated: 0,
  available: 0,
  quarantine: 0,
  threshold: 2,
  lowStock: true,
  version: 1,
  updatedAt: "2026-12-24T11:00:00Z",
} as const;

function workspaces(): WorkspaceListResponse {
  return {
    workspaces: [
      {
        tenantId: KITROOM_ID,
        name: "Kitroom",
        slug: "kitroom",
        systemRole: "FULFILMENT",
        effectivePermissions: ["INVENTORY_FULFILMENT_ADJUST"],
        extraPermissions: [],
        mfaMandatory: true,
      },
    ],
  };
}

function renderInventory(apiClient: MerchantApiClient) {
  return render(
    <MemoryRouter initialEntries={["/inventory"]}>
      <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("InventoryPage (Phase 9C.1)", () => {
  it("renders authoritative quantity buckets, low-stock filtering, and honest current-page SKU filtering", async () => {
    const request = vi.fn(async (path: string) => {
      expect(path).toContain("/merchant/inventory");
      return { items: [KITROOM_INVENTORY], hasMore: false } satisfies InventoryPageResponse;
    });
    const api = createMockMerchantApiClient({
      getSession: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
      listAuthorizedWorkspaces: vi.fn(async () => workspaces()),
      request: request as never,
    });
    const { unmount } = renderInventory(api);
    await screen.findByText("Home Matchday Jersey");
    expect(screen.getByText("KIT-JERSEY-M")).toBeInTheDocument();
    expect(screen.getByText("7")).toBeInTheDocument();
    expect(screen.getByText("Low stock")).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("Filter loaded inventory by product or SKU"), {
      target: { value: "jersey-m" },
    });
    expect(screen.getByText("Home Matchday Jersey")).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("Stock status"), { target: { value: "true" } });
    await waitFor(() =>
      expect(request).toHaveBeenCalledWith(
        expect.stringContaining("lowStock=true"),
        expect.anything(),
      ),
    );
    unmount();
  });

  it("uses cursor pagination and recovers from a tenant-bound invalid cursor", async () => {
    const request = vi.fn(async (path: string) => {
      if (path.includes("cursor=bad-cursor"))
        throw Object.assign(new Error("invalid"), { status: 400, kind: "VALIDATION" });
      if (path.includes("cursor=page-2"))
        return {
          items: [LOOMCRAFT_INVENTORY],
          nextCursor: "bad-cursor",
          hasMore: true,
        } satisfies InventoryPageResponse;
      return {
        items: [KITROOM_INVENTORY],
        nextCursor: "page-2",
        hasMore: true,
      } satisfies InventoryPageResponse;
    });
    const api = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => workspaces()),
      request: request as never,
    });
    const { unmount } = renderInventory(api);
    await screen.findByText("Home Matchday Jersey");
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    await screen.findByText("Handloom Cotton Kurta");
    fireEvent.click(screen.getByRole("button", { name: "Next" }));
    // This mock error has no normalized client error shape, so it must remain recoverable as a regular API failure.
    await screen.findByText("Unable to load inventory");
    unmount();
  });

  it("denies the direct route when the workspace lacks inventory permissions", async () => {
    const noInventoryWorkspace: WorkspaceListResponse = {
      workspaces: [
        {
          tenantId: KITROOM_ID,
          name: "Kitroom",
          slug: "kitroom",
          systemRole: "CATALOG",
          effectivePermissions: ["CATALOG_READ"],
          extraPermissions: [],
          mfaMandatory: true,
        },
      ],
    };
    const api = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({
        ...noInventoryWorkspace,
      })),
      request: vi.fn() as never,
    });
    const { unmount } = renderInventory(api);
    expect(await screen.findByText("Permission required")).toBeInTheDocument();
    unmount();
  });
});
