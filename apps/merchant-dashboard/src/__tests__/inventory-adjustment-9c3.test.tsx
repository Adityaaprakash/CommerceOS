import { describe, expect, it, vi } from "vitest";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type { WorkspaceListResponse } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  parseAdjustmentDelta,
  validateAdjustmentNote,
} from "../features/inventory/validation/inventory-adjustment-validation";
import { useMerchantWorkspace } from "../features/workspace/WorkspaceContext";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { merchantQueryKeys } from "../lib/query/query-keys";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const tenantId = "11111111-1111-4111-8111-111111111111";
const item = {
  id: "item-1",
  productTitle: "Jersey",
  sku: "KIT-M",
  onHand: 10,
  reserved: 2,
  allocated: 3,
  quarantine: 1,
  available: 5,
  threshold: 2,
};
function workspace(
  permissions: NonNullable<
    NonNullable<WorkspaceListResponse["workspaces"]>[number]["effectivePermissions"]
  >,
): WorkspaceListResponse {
  return {
    workspaces: [
      { tenantId, name: "Kitroom", systemRole: "MANAGER", effectivePermissions: permissions },
    ],
  };
}
function setup(
  request: ReturnType<typeof vi.fn>,
  permissions: NonNullable<
    NonNullable<WorkspaceListResponse["workspaces"]>[number]["effectivePermissions"]
  > = ["INVENTORY_MANAGE", "INVENTORY_FULFILMENT_ADJUST"],
  queryClient = createMerchantQueryClient(),
) {
  const client = createMockMerchantApiClient({
    request: request as never,
    listAuthorizedWorkspaces: vi.fn(async () => workspace(permissions)),
  });
  return render(
    <MemoryRouter initialEntries={["/inventory/item-1"]}>
      <AppProviders apiClient={client} queryClient={queryClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}
const read = (path: string) => (path.includes("/movements") ? { items: [], hasMore: false } : item);
async function openDialog() {
  fireEvent.click(await screen.findByRole("button", { name: "Adjust stock" }));
  const dialog = await screen.findByRole("dialog", { name: "Adjust stock" });
  await within(dialog).findByLabelText(/Adjustment reason/);
  await waitFor(() =>
    expect(within(dialog).getByRole("button", { name: "Save adjustment" })).toBeEnabled(),
  );
  return dialog;
}
function fill(dialog: HTMLElement, code: string, delta: string, note = "Cycle count") {
  fireEvent.change(within(dialog).getByLabelText(/Adjustment reason/), { target: { value: code } });
  fireEvent.change(within(dialog).getByLabelText(/Quantity change/), { target: { value: delta } });
  fireEvent.change(within(dialog).getByLabelText(/Reason details/), { target: { value: note } });
}

describe("inventory adjustment validation", () => {
  it("accepts exact signed integer deltas and rejects no-ops, decimals, overflow, and invalid signs", () => {
    expect(parseAdjustmentDelta("-3", "COUNT_CORRECTION")).toEqual({ ok: true, value: -3 });
    for (const value of [
      "",
      "0",
      "1.5",
      "1e3",
      "+2",
      "2147483648",
      "-2147483649",
      "99999999999999999",
    ])
      expect(parseAdjustmentDelta(value, "COUNT_CORRECTION").ok).toBe(false);
    expect(parseAdjustmentDelta("-1", "RESTOCK").ok).toBe(false);
    expect(parseAdjustmentDelta("1", "DAMAGE_WRITE_OFF").ok).toBe(false);
    expect(validateAdjustmentNote(" ")).toBeTruthy();
    expect(validateAdjustmentNote("x".repeat(301))).toBeTruthy();
    expect(validateAdjustmentNote("test\u202eevil")).toBeTruthy();
  });
  it("fences a late successful response after a workspace switch", async () => {
    const loomId = "22222222-2222-4222-8222-222222222222";
    const multi: WorkspaceListResponse = {
      workspaces: [
        ...workspace(["INVENTORY_MANAGE"]).workspaces!,
        {
          tenantId: loomId,
          name: "Loomcraft",
          systemRole: "MANAGER",
          effectivePermissions: ["INVENTORY_MANAGE"],
        },
      ],
    };
    let resolvePost!: (value: unknown) => void;
    const pending = new Promise((resolve) => {
      resolvePost = resolve;
    });
    let current!: ReturnType<typeof useMerchantWorkspace>;
    const request = vi.fn(async (path: string, options: { method: string }) =>
      options.method === "POST"
        ? pending
        : path === "/merchant/inventory/item-1"
          ? item
          : path.includes("/movements")
            ? { items: [], hasMore: false }
            : {
                items: [
                  current.activeTenantId === loomId
                    ? { ...item, id: "loom-item", productTitle: "Loomcraft linen" }
                    : item,
                ],
                hasMore: false,
              },
    );
    const client = createMockMerchantApiClient({
      request: request as never,
      listAuthorizedWorkspaces: vi.fn(async () => multi),
    });
    function Probe() {
      current = useMerchantWorkspace();
      return null;
    }
    const view = render(
      <MemoryRouter initialEntries={["/inventory/item-1"]}>
        <AppProviders apiClient={client} queryClient={createMerchantQueryClient()}>
          <Probe />
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );
    await screen.findByRole("heading", { name: /select a workspace/i });
    fireEvent.click(screen.getByRole("button", { name: /kitroom/i }));
    fireEvent.click(await screen.findByRole("link", { name: "Jersey" }, { timeout: 5000 }));
    const dialog = await openDialog();
    fill(dialog, "RESTOCK", "1");
    fireEvent.click(within(dialog).getByRole("button", { name: "Save adjustment" }));
    await waitFor(() =>
      expect(request.mock.calls.some(([path]) => path === "/merchant/inventory/adjustments")).toBe(
        true,
      ),
    );
    await act(async () => {
      await current.selectWorkspace(loomId);
    });
    await screen.findByText("Loomcraft linen");
    await act(async () => {
      resolvePost({ inventoryId: "item-1", movementId: "movement-1", resultingOnHand: 11 });
      await pending;
    });
    expect(screen.queryByText("Stock adjusted")).not.toBeInTheDocument();
    expect(screen.queryByRole("dialog", { name: "Adjust stock" })).not.toBeInTheDocument();
    view.unmount();
  }, 10000);
});

describe("stock adjustment dialog", () => {
  it("opens from an inventory listing row", async () => {
    const request = vi.fn(async (path: string) =>
      path.startsWith("/merchant/inventory?") ? { items: [item], hasMore: false } : read(path),
    );
    const client = createMockMerchantApiClient({
      request: request as never,
      listAuthorizedWorkspaces: vi.fn(async () => workspace(["INVENTORY_MANAGE"])),
    });
    const view = render(
      <MemoryRouter initialEntries={["/inventory"]}>
        <AppProviders apiClient={client} queryClient={createMerchantQueryClient()}>
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );
    fireEvent.click(await screen.findByRole("button", { name: "Adjust stock for KIT-M" }));
    expect(await screen.findByRole("dialog", { name: "Adjust stock" })).toBeInTheDocument();
    view.unmount();
  });
  it("validates required fields and submits one signed adjustment with an operation key", async () => {
    let resolvePost!: (value: unknown) => void;
    const pending = new Promise((resolve) => {
      resolvePost = resolve;
    });
    const request = vi.fn(async (path: string, options: { method: string }) =>
      options.method === "POST" ? pending : read(path),
    );
    const queryClient = createMerchantQueryClient();
    const otherKey = merchantQueryKeys.tenant("other-tenant").inventoryList();
    const view = setup(request, undefined, queryClient);
    const dialog = await openDialog();
    queryClient.setQueryData(otherKey, { items: ["unchanged"] });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save adjustment" }));
    expect(within(dialog).getByText("Choose an allowed adjustment reason.")).toBeInTheDocument();
    fill(dialog, "COUNT_CORRECTION", "-3");
    expect(within(dialog).getByText(/10 → 7/)).toBeInTheDocument();
    const save = within(dialog).getByRole("button", { name: "Save adjustment" });
    fireEvent.click(save);
    fireEvent.click(save);
    await waitFor(() =>
      expect(
        request.mock.calls.filter(([path]) => path === "/merchant/inventory/adjustments"),
      ).toHaveLength(1),
    );
    const call = request.mock.calls.find(([path]) => path === "/merchant/inventory/adjustments")!;
    expect(call[1]).toMatchObject({
      method: "POST",
      includeTenantHeader: true,
      body: {
        inventoryId: "item-1",
        reasonCode: "COUNT_CORRECTION",
        quantityDelta: -3,
        reason: "Cycle count",
        bucket: "ON_HAND",
        operationKey: expect.any(String),
      },
    });
    resolvePost({ inventoryId: "item-1", movementId: "movement-1", resultingOnHand: 7 });
    expect(await screen.findByText("Stock adjusted")).toBeInTheDocument();
    expect(queryClient.getQueryData(otherKey)).toEqual({ items: ["unchanged"] });
    expect(queryClient.getQueryState(otherKey)?.isInvalidated).toBe(false);
    view.unmount();
  });

  it("preserves a rejected committed-stock adjustment and offers refresh", async () => {
    const request = vi.fn(async (path: string, options: { method: string }) => {
      if (options.method === "POST")
        throw new MerchantApiError({
          kind: "CONFLICT",
          status: 409,
          code: "STOCK_UNAVAILABLE",
          title: "Stock unavailable",
          detail: "Committed inventory cannot exceed on-hand stock.",
        });
      return read(path);
    });
    const view = setup(request);
    const dialog = await openDialog();
    fill(dialog, "COUNT_CORRECTION", "-6");
    fireEvent.click(within(dialog).getByRole("button", { name: "Save adjustment" }));
    expect(
      await within(dialog).findByText(/Committed inventory cannot exceed/),
    ).toBeInTheDocument();
    expect(within(dialog).getByLabelText(/Quantity change/)).toHaveValue("-6");
    expect(within(dialog).getByText(/Reserved:/)).toHaveTextContent("Reserved: 2");
    fireEvent.click(within(dialog).getByRole("button", { name: "Refresh stock" }));
    expect(
      request.mock.calls.filter(
        ([path, opts]) => path === "/merchant/inventory/adjustments" && opts.method === "POST",
      ),
    ).toHaveLength(1);
    view.unmount();
  });

  it("blocks resubmission after a lost response and refreshes the relevant reads", async () => {
    const request = vi.fn(async (path: string, options: { method: string }) => {
      if (options.method === "POST")
        throw new MerchantApiError({
          kind: "NETWORK",
          status: 0,
          code: "NETWORK_ERROR",
          title: "Network error",
          detail: "Connection lost",
        });
      return read(path);
    });
    const view = setup(request);
    const dialog = await openDialog();
    fill(dialog, "RESTOCK", "2");
    fireEvent.click(within(dialog).getByRole("button", { name: "Save adjustment" }));
    expect(await within(dialog).findByText("Adjustment outcome is uncertain")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Save adjustment" })).toBeDisabled();
    expect(
      request.mock.calls.filter(([path]) => path === "/merchant/inventory/adjustments"),
    ).toHaveLength(1);
    view.unmount();
  });

  it("restricts fulfilment to damage write-off and blocks catalog direct access", async () => {
    const request = vi.fn(async (path: string) => read(path));
    const view = setup(request, ["INVENTORY_FULFILMENT_ADJUST"]);
    const dialog = await openDialog();
    expect(within(dialog).getByRole("option", { name: "Damage write-off" })).toBeInTheDocument();
    expect(within(dialog).queryByRole("option", { name: "Restock" })).not.toBeInTheDocument();
    expect(
      within(dialog).queryByRole("option", { name: "Count correction" }),
    ).not.toBeInTheDocument();
    view.unmount();
    const deniedRequest = vi.fn(async (path: string) => read(path));
    const denied = setup(deniedRequest, ["CATALOG_READ"]);
    expect(await screen.findByText("Permission required")).toBeInTheDocument();
    expect(deniedRequest).not.toHaveBeenCalled();
    denied.unmount();
  });
});
