import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

const TWO_WORKSPACES: readonly MerchantWorkspaceSummary[] = [
  {
    tenantId: KITROOM_ID,
    name: "Kitroom",
    slug: "kitroom",
    systemRole: "OWNER",
    effectivePermissions: [
      "ORDER_VIEW",
      "ORDER_FULFILMENT_VIEW",
      "ORDER_FULFIL_SHIP",
      "FINANCE_EXPORT",
      "INTEGRATIONS_MANAGE",
    ],
    extraPermissions: [],
    mfaMandatory: true,
  },
  {
    tenantId: LOOMCRAFT_ID,
    name: "Loomcraft Goods",
    slug: "loomcraft",
    systemRole: "OWNER",
    effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT"],
    extraPermissions: [],
    mfaMandatory: true,
  },
];

describe("Phase 9D.6 — shell WCAG 2.5.3 label-content-name parity & multi-workspace orders closure", () => {
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
  });

  it("ensures MerchantSidebar and WorkspaceSwitcher accessible names include their exact visible text", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [...TWO_WORKSPACES] })),
      request: vi.fn(async () => ({ items: [], hasMore: false })) as never,
    });

    render(
      <MemoryRouter initialEntries={["/orders"]}>
        <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );

    await screen.findByRole("heading", { name: /select a workspace/i });
    fireEvent.click(screen.getByRole("button", { name: /kitroom/i }));

    const brandLink = await screen.findByRole("link", {
      name: /CommerceOS\s*Merchant/i,
    });
    expect(brandLink).not.toHaveAttribute("aria-label");

    const collapseButton = screen.getByRole("button", { name: "Collapse sidebar navigation" });
    expect(collapseButton.getAttribute("aria-label")).toContain(
      collapseButton.textContent?.trim() ?? "",
    );

    const switcherButton = screen.getByRole("button", { name: "Kitroom — switch workspace" });
    expect(switcherButton.getAttribute("aria-label")).toContain(
      switcherButton.textContent?.trim() ?? "",
    );
  }, 15000);

  it("blocks CATALOG role from /orders and /orders/reconciliation with zero orders API traffic", async () => {
    const requests: string[] = [];
    const catalogWorkspace: MerchantWorkspaceSummary = {
      tenantId: KITROOM_ID,
      name: "Kitroom",
      slug: "kitroom",
      systemRole: "CATALOG",
      effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
      extraPermissions: [],
      mfaMandatory: false,
    };
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({
        workspaces: [catalogWorkspace],
      })),
      request: vi.fn(async (path: string) => {
        requests.push(path);
        return { items: [], hasMore: false };
      }) as never,
    });

    const { unmount } = render(
      <MemoryRouter initialEntries={["/orders"]}>
        <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );
    await screen.findByText("Permission required");
    expect(requests.filter((p) => p.includes("/orders"))).toHaveLength(0);
    unmount();

    render(
      <MemoryRouter initialEntries={["/orders/reconciliation"]}>
        <AppProviders apiClient={apiClient} queryClient={createMerchantQueryClient()}>
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );
    await screen.findByText("Permission required");
    expect(
      requests.filter((p) => p.includes("/cod-collections") || p.includes("/refunds")),
    ).toHaveLength(0);
  }, 15000);
});
