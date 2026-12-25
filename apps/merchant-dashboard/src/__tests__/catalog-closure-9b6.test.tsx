import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type { ProductResponse, WorkspaceListResponse } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";

const ACTIVE_PRODUCT: ProductResponse = {
  id: "prod-active",
  title: "Aero Training Knit Top",
  slug: "aero-training-knit-top",
  status: "PUBLISHED",
  taxClass: "STANDARD",
  hsnCode: "61091000",
  countryOfOrigin: "IN",
  codAllowed: true,
  version: 3,
  createdAt: "2026-12-01T09:00:00Z",
  updatedAt: "2026-12-02T10:00:00Z",
};

const ARCHIVED_PRODUCT: ProductResponse = {
  ...ACTIVE_PRODUCT,
  id: "prod-archived",
  title: "Retired Practice Jersey",
  slug: "retired-practice-jersey",
  status: "ARCHIVED",
  version: 5,
};

function makeWorkspaces(): WorkspaceListResponse {
  return {
    workspaces: [
      {
        tenantId: KITROOM_ID,
        name: "Kitroom",
        slug: "kitroom",
        systemRole: "CATALOG",
        effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
        extraPermissions: [],
        mfaMandatory: true,
      },
    ],
  };
}

function renderAtPath(apiClient: MerchantApiClient, initialPath: string) {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Phase 9B.6 — catalog closure, taxonomy dirty-state guard & archive lock", () => {
  it("guards unsaved taxonomy edits on tab switch, resets dirty state when reverted, and clears on save", async () => {
    const savedCategoryIds: string[] = [];
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string; body?: unknown }) => {
        if (path === "/merchant/products/prod-active" && opts.method === "GET")
          return ACTIVE_PRODUCT;
        if (path.startsWith("/merchant/categories")) {
          return {
            items: [
              {
                id: "cat-1",
                slug: "training",
                title: "Training Gear",
                effectiveActive: true,
                active: true,
                sortOrder: 0,
                version: 1,
              },
            ],
            hasMore: false,
          };
        }
        if (path === "/merchant/products/prod-active/categories" && opts.method === "GET") {
          return {
            productId: "prod-active",
            productVersion: 3,
            items: savedCategoryIds.map((id) => ({
              id,
              slug: "training",
              title: "Training Gear",
              effectiveActive: true,
            })),
          };
        }
        if (path === "/merchant/products/prod-active/categories" && opts.method === "PUT") {
          const ids = (opts.body as { categoryIds: string[] }).categoryIds;
          savedCategoryIds.splice(0, savedCategoryIds.length, ...ids);
          return { productId: "prod-active", productVersion: 4, items: [] };
        }
        if (path.startsWith("/merchant/attributes")) return { items: [], hasMore: false };
        if (path === "/merchant/products/prod-active/attributes") {
          return { productId: "prod-active", productVersion: 3, items: [] };
        }
        if (path.endsWith("/variants")) return { items: [] };
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-active");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Aero Training Knit Top" },
      { timeout: 10000 },
    );
    fireEvent.click(screen.getByRole("tab", { name: "Categories & Attributes" }));
    const checkbox = await screen.findByLabelText(/Training Gear/i);

    // Dirty on toggle -> contextual discard dialog blocks silent tab switch
    fireEvent.click(checkbox);
    fireEvent.click(screen.getByRole("tab", { name: "Details" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("Discard unsaved taxonomy changes?")).toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));

    // Unchecking back to baseline clears dirty flag and disables Save categories
    fireEvent.click(checkbox);
    expect(screen.getByRole("button", { name: "Save categories" })).toBeDisabled();

    // Check again and save -> clears dirty state and allows clean tab switch
    fireEvent.click(checkbox);
    fireEvent.click(screen.getByRole("button", { name: "Save categories" }));
    await screen.findByText("Categories saved");
    await waitFor(() => {
      expect(screen.getByRole("button", { name: "Save categories" })).toBeDisabled();
    });
    fireEvent.click(screen.getByRole("tab", { name: "Variants & SKUs" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    unmount();
  }, 15000);

  it("keeps ARCHIVED products read-only across editor tabs including Publish & Collections", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => makeWorkspaces()),
      request: vi.fn(async (path: string, opts: { method: string }) => {
        if (path === "/merchant/products/prod-archived" && opts.method === "GET")
          return ARCHIVED_PRODUCT;
        if (path.endsWith("/categories")) {
          return { items: [], productVersion: 5, hasMore: false };
        }
        if (path.endsWith("/attributes")) {
          return { items: [], productVersion: 5, hasMore: false };
        }
        if (path.endsWith("/addons")) {
          return { productId: "prod-archived", productVersion: 5, bindings: [] };
        }
        if (path.endsWith("/variants") || path.endsWith("/images")) {
          return { items: [] };
        }
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = renderAtPath(apiClient, "/products/prod-archived");
    await screen.findByRole(
      "heading",
      { level: 1, name: "Retired Practice Jersey" },
      { timeout: 5000 },
    );
    expect(screen.queryByRole("button", { name: "Archive" })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("tab", { name: "Categories & Attributes" }));
    await screen.findByRole("heading", { name: "Categories" });
    expect(screen.queryByRole("button", { name: "Save categories" })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("tab", { name: "Publish & Collections" }));
    await screen.findByText(/Publication status & advisory readiness/i);
    expect(screen.queryByRole("button", { name: "Publish product" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Save size guide" })).not.toBeInTheDocument();
    unmount();
  });
});
