import { fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { App } from "../App";
import { createMockMerchantApiClient } from "./auth-test-helpers";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
  MoneyCell,
  QuantityCell,
} from "../components/tables/DataTable";
import { ConfirmDialog } from "../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../components/layout/PagePrimitives";
import { MerchantShell } from "../app/layouts/MerchantShell";
import {
  findActiveMerchantRoute,
  getMerchantNavRoutes,
  isMerchantRouteActive,
} from "../components/navigation/nav-config";
import { ProfileMenu } from "../components/navigation/ProfileMenu";

describe("Phase 9A.2 — merchant design system, responsive shell, and operational UI", () => {
  it("A17–A22: organizes navigation groups, marks nested active paths, and supports future RBAC predicate", () => {
    expect(isMerchantRouteActive("/", "/")).toBe(true);
    expect(isMerchantRouteActive("/orders", "/")).toBe(false);
    expect(isMerchantRouteActive("/orders/ord-123", "/orders")).toBe(true);
    expect(findActiveMerchantRoute("/orders/ord-123")?.id).toBe("orders");

    const filtered = getMerchantNavRoutes(
      (route) => route.id === "overview" || route.id === "orders",
    );
    expect(filtered.map((r) => r.id)).toEqual(["overview", "orders"]);

    render(
      <MemoryRouter initialEntries={["/orders/ord-123"]}>
        <MerchantShell>
          <h1>Order detail</h1>
        </MerchantShell>
      </MemoryRouter>,
    );

    const nav = screen.getByRole("navigation", { name: /merchant workspace navigation/i });
    expect(within(nav).getByRole("group", { name: "Overview" })).toBeInTheDocument();
    expect(within(nav).getByRole("group", { name: "Commerce" })).toBeInTheDocument();
    expect(within(nav).getByRole("group", { name: "Insights" })).toBeInTheDocument();
    expect(within(nav).getByRole("group", { name: "Administration" })).toBeInTheDocument();

    const activeOrdersLink = within(nav).getByRole("link", { name: "Orders" });
    expect(activeOrdersLink).toHaveAttribute("aria-current", "page");
    expect(within(nav).getByRole("link", { name: "Overview" })).not.toHaveAttribute("aria-current");
  });

  it("A21/A23: toggles desktop sidebar collapse and exposes accessible labels without losing navigation", async () => {
    render(
      <MemoryRouter initialEntries={["/"]}>
        <App apiClient={createMockMerchantApiClient()} />
      </MemoryRouter>,
    );

    const collapseBtn = await screen.findByRole("button", { name: /collapse sidebar navigation/i });
    expect(collapseBtn).toHaveAttribute("aria-expanded", "true");
    fireEvent.click(collapseBtn);

    const expandBtn = screen.getByRole("button", { name: /expand sidebar navigation/i });
    expect(expandBtn).toHaveAttribute("aria-expanded", "false");
    const sidebar = document.querySelector('[data-slot="merchant-sidebar"]');
    expect(sidebar).toHaveAttribute("data-collapsed", "true");
    expect(screen.getByRole("link", { name: "Orders" })).toBeInTheDocument();
  });

  it("A24/A33: opens mobile navigation drawer, closes on Escape, and restores trigger focus", async () => {
    render(
      <MemoryRouter initialEntries={["/"]}>
        <App apiClient={createMockMerchantApiClient()} />
      </MemoryRouter>,
    );

    const openBtn = await screen.findByRole("button", { name: /open navigation menu/i });
    openBtn.focus();
    fireEvent.click(openBtn);

    const dialog = screen.getByRole("dialog", { name: /commerceos merchant/i });
    expect(dialog).toBeInTheDocument();

    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog", { name: /commerceos merchant/i })).not.toBeInTheDocument();
    expect(document.activeElement).toBe(openBtn);
  });

  it("A25/A26/A33: handles ProfileMenu keyboard navigation, Escape focus restore, and long display names", () => {
    const onSignOut = vi.fn();
    const longName = "Very Long Merchant Operations Administrator Name That Should Truncate";
    render(
      <ProfileMenu
        displayName={longName}
        emailMasked="m***@example.com"
        mfaEnabled={true}
        onSignOut={onSignOut}
      />,
    );

    const trigger = screen.getByRole("button", { name: new RegExp(longName) });
    trigger.focus();
    fireEvent.click(trigger);

    expect(trigger).toHaveAttribute("aria-expanded", "true");
    const menu = screen.getByRole("menu", { name: /account menu/i });
    const signOutItem = within(menu).getByRole("menuitem", { name: /sign out/i });
    expect(document.activeElement).toBe(signOutItem);

    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("menu", { name: /account menu/i })).not.toBeInTheDocument();
    expect(document.activeElement).toBe(trigger);

    fireEvent.click(trigger);
    fireEvent.click(screen.getByRole("menuitem", { name: /sign out/i }));
    expect(onSignOut).toHaveBeenCalledTimes(1);
  });

  it("A27–A31: renders Overview with zero fabricated KPIs or notification bells and supports operational primitives", async () => {
    const onSearch = vi.fn();
    const onConfirm = vi.fn();
    const onClose = vi.fn();

    render(
      <MemoryRouter initialEntries={["/"]}>
        <App apiClient={createMockMerchantApiClient()} />
      </MemoryRouter>,
    );

    expect(
      await screen.findByText(/No live sales, order, or customer metrics are displayed here/i),
    ).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /notification/i })).not.toBeInTheDocument();
    expect(screen.queryByText(/₹\s?\d/)).not.toBeInTheDocument();

    render(
      <MemoryRouter>
        <PageHeader
          title="Sample list"
          description="Operational table verification."
          breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Sample list" }]}
        />
        <SurfaceCard title="Records">
          <DataTableContainer
            caption="Sample operational records"
            toolbar={
              <DataTableToolbar
                searchValue=""
                onSearchChange={onSearch}
                searchLabel="Search sample records"
              />
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Item</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Qty</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Amount</DataTableHeaderCell>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td>Jersey</td>
                <td className="text-right">
                  <QuantityCell value={12} />
                </td>
                <td className="text-right">
                  <MoneyCell amountMinor={149900} />
                </td>
              </tr>
            </tbody>
          </DataTableContainer>
          <DataTableContainer caption="Loading state">
            <DataTableLoadingRows columns={2} rows={2} />
          </DataTableContainer>
          <DataTableContainer caption="Empty state">
            <DataTableEmptyRow colSpan={2} title="Nothing yet" />
          </DataTableContainer>
        </SurfaceCard>
        <ConfirmDialog
          open={true}
          onClose={onClose}
          onConfirm={onConfirm}
          title="Archive item"
          description="This action hides the record from active operations."
          destructive
          confirmLabel="Archive"
        />
      </MemoryRouter>,
    );

    fireEvent.change(screen.getByLabelText("Search sample records"), { target: { value: "kit" } });
    expect(onSearch).toHaveBeenCalledWith("kit");
    expect(screen.getByText(/1,499\.00/)).toBeInTheDocument();
    expect(screen.getByText("12")).toBeInTheDocument();
    expect(screen.getByText("Nothing yet")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Archive" }));
    expect(onConfirm).toHaveBeenCalledTimes(1);
    expect(screen.queryByText(/₹\s?0\.00/)).not.toBeInTheDocument();
  });
});
