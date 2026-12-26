import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type {
  MerchantAnalyticsResponse,
  MerchantExportJobResponse,
  MerchantWorkspaceSummary,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

vi.mock("recharts", () => ({
  ResponsiveContainer: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
  BarChart: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
  Bar: () => null,
  CartesianGrid: () => null,
  ReferenceLine: () => null,
  Tooltip: () => null,
  XAxis: () => null,
  YAxis: () => null,
}));

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT", "INVENTORY_MANAGE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const OWNER_LOOMCRAFT: MerchantWorkspaceSummary = {
  tenantId: "tenant-loomcraft",
  slug: "loomcraft",
  name: "Loomcraft",
  systemRole: "OWNER",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeAnalytics(
  tenantId: string,
  overrides?: Partial<MerchantAnalyticsResponse>,
): MerchantAnalyticsResponse {
  return {
    tenantId,
    startDate: "2026-12-20",
    endDate: "2026-12-26",
    timezone: "UTC",
    definitionVersion: 1,
    currency: "INR",
    metricFocus: "ALL",
    netSalesFormula:
      "merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise",
    freshness: {
      lastAggregatedAt: "2026-12-26T08:00:00Z",
      pendingDirtyBuckets: 0,
      upToDate: true,
    },
    summary: {
      eligibleOrderCount: 2,
      prepaidOrderCount: 1,
      codOrderCount: 1,
      replacementOrderCount: 0,
      cancelledOrderCount: 0,
      refundCount: 1,
      unitsSold: 2,
      grossMerchandiseValuePaise: 659800,
      grossSalesPaise: 656700,
      discountsPaise: 20000,
      merchandiseTaxablePaise: 639800,
      shippingPaise: 12000,
      codFeePaise: 4900,
      taxPaise: 0,
      capturedPaymentPaise: 315900,
      codCollectedPaise: 0,
      successfulRefundPaise: 100000,
      recognizedProductRefundPaise: 98101,
      cancelledUnrefundedProductPaise: 0,
      netSalesPaise: -100000,
      averageOrderValueGrossPaise: 328350,
      averageOrderValueMerchandisePaise: 319900,
      sourceEventCount: 5,
    },
    dailyTrend: [
      {
        metricDay: "2026-12-26",
        eligibleOrderCount: 2,
        prepaidOrderCount: 1,
        codOrderCount: 1,
        replacementOrderCount: 0,
        cancelledOrderCount: 0,
        refundCount: 1,
        unitsSold: 2,
        grossMerchandiseValuePaise: 659800,
        grossSalesPaise: 656700,
        discountsPaise: 20000,
        merchandiseTaxablePaise: 639800,
        shippingPaise: 12000,
        codFeePaise: 4900,
        taxPaise: 0,
        capturedPaymentPaise: 315900,
        codCollectedPaise: 0,
        successfulRefundPaise: 100000,
        recognizedProductRefundPaise: 98101,
        cancelledUnrefundedProductPaise: 0,
        netSalesPaise: -100000,
        sourceEventCount: 5,
        lastAggregatedAt: "2026-12-26T08:00:00Z",
      },
    ],
    ...overrides,
  };
}

function renderApp(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/analytics"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Analytics-to-export handoff, reconciliation & isolation (Phase 9F.5)", () => {
  it("opens reused ExportRequestDialog pre-populated with validated period/timezone without auto-submitting, keeps chart/table on one fetch, and clears tenant banner on switch", async () => {
    const analyticsCalls: string[] = [];
    const postPayloads: Array<{ body: Record<string, unknown>; key: string }> = [];

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-owner",
        displayName: "Store Owner",
        emailMasked: "o***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({
        workspaces: [OWNER_KITROOM, OWNER_LOOMCRAFT],
      }),
      request: vi.fn().mockImplementation(
        async (
          path: string,
          opts?: {
            method?: string;
            body?: Record<string, unknown>;
            idempotencyKey?: string;
          },
        ) => {
          if (path.startsWith("/merchant/analytics")) {
            analyticsCalls.push(path);
            return path.includes("tenant-loomcraft")
              ? makeAnalytics("tenant-loomcraft", { dailyTrend: [] })
              : makeAnalytics("tenant-kitroom");
          }
          if (path === "/merchant/exports" && opts?.method === "POST") {
            postPayloads.push({
              body: opts.body ?? {},
              key: opts.idempotencyKey ?? "",
            });
            const created: MerchantExportJobResponse = {
              id: "eeeeeeee-5555-4555-8555-555555555555",
              type: "SALES",
              status: "PENDING",
              filters: { startDate: "2026-12-20", endDate: "2026-12-26", timezone: "UTC" },
            };
            return created;
          }
          throw new MerchantApiError({
            kind: "NOT_FOUND",
            status: 404,
            code: "NOT_FOUND",
            title: "Not found",
            detail: path,
            violations: [],
          });
        },
      ),
    });

    renderApp(apiClient);
    fireEvent.click(await screen.findByRole("button", { name: /Kitroom/i }));

    // Negative net sales uses explicit minus sign AND explanatory non-color text
    expect(
      await screen.findByTestId("kpi-netSales", undefined, { timeout: 5000 }),
    ).toHaveTextContent("-₹1,000.00");
    expect(screen.getByText(/Negative net sales from refunds\/cancellations/i)).toBeTruthy();

    // Toggling Chart -> Table does NOT re-fetch analytics
    const countBeforeToggle = analyticsCalls.length;
    fireEvent.click(screen.getByRole("button", { name: "Table" }));
    const table = await screen.findByRole("table");
    expect(within(table).getByText("-₹1,000.00")).toBeTruthy();
    expect(analyticsCalls.length).toBe(countBeforeToggle);

    // Apply custom UTC range (change timezone first, wait for fetch settle, then apply custom dates)
    fireEvent.change(screen.getByLabelText("Reporting timezone"), { target: { value: "UTC" } });
    await waitFor(() => expect(analyticsCalls.some((p) => p.includes("timezone=UTC"))).toBe(true));
    await waitFor(() =>
      expect(screen.getByRole("button", { name: "Apply range" }).hasAttribute("disabled")).toBe(
        false,
      ),
    );
    fireEvent.change(screen.getByLabelText("Start date"), { target: { value: "2026-12-20" } });
    fireEvent.change(screen.getByLabelText("End date"), { target: { value: "2026-12-26" } });
    fireEvent.click(screen.getByRole("button", { name: "Apply range" }));
    await waitFor(() =>
      expect(
        analyticsCalls.some(
          (p) => p.includes("startDate=2026-12-20") && p.includes("timezone=UTC"),
        ),
      ).toBe(true),
    );

    // Contextual "Export SALES CSV" opens reused dialog pre-populated, NEVER auto-submits!
    fireEvent.click(await screen.findByRole("button", { name: /Export SALES CSV/i }));
    const dialog = await screen.findByRole("dialog", { name: "Request CSV export" });
    expect(postPayloads.length).toBe(0);
    expect((within(dialog).getByLabelText(/Export category/i) as HTMLSelectElement).value).toBe(
      "SALES",
    );
    expect((within(dialog).getByLabelText(/Export timezone/i) as HTMLSelectElement).value).toBe(
      "UTC",
    );
    expect((within(dialog).getByLabelText(/Start date/i) as HTMLInputElement).value).toBe(
      "2026-12-20",
    );
    expect((within(dialog).getByLabelText(/End date/i) as HTMLInputElement).value).toBe(
      "2026-12-26",
    );

    // Submit explicitly -> exact SALES payload sent with Idempotency-Key
    fireEvent.click(within(dialog).getByRole("button", { name: "Queue export" }));
    await waitFor(() => expect(postPayloads.length).toBe(1));
    expect(postPayloads[0]?.body).toEqual({
      type: "SALES",
      startDate: "2026-12-20",
      endDate: "2026-12-26",
      timezone: "UTC",
    });
    expect(postPayloads[0]?.key).toMatch(/^exp-/);
    await screen.findByText("Export job queued");
    expect(screen.getByRole("link", { name: "Open Exports" })).toBeTruthy();

    // Switching workspace via header switcher clears prior tenant's export banner!
    fireEvent.click(screen.getByRole("button", { name: /Kitroom/i }));
    const loomBtn = await screen.findByRole("menuitemradio", { name: /Loomcraft/i });
    fireEvent.click(loomBtn);
    await waitFor(() => expect(screen.queryByText("Export job queued")).toBeNull());
  }, 15000);
});
