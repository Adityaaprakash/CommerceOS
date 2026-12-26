import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type { MerchantAnalyticsResponse, MerchantWorkspaceSummary } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { createMockMerchantApiClient } from "./auth-test-helpers";

vi.mock("recharts", async () => {
  const actual = await vi.importActual<typeof import("recharts")>("recharts");
  const React = await import("react");
  return {
    ...actual,
    ResponsiveContainer: ({ children }: { children: React.ReactElement }) =>
      React.cloneElement(children, { width: 640, height: 260 } as Record<string, unknown>),
  };
});

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeTrendAnalytics(
  overrides?: Partial<MerchantAnalyticsResponse>,
): MerchantAnalyticsResponse {
  return {
    tenantId: "tenant-kitroom",
    startDate: "2026-12-24",
    endDate: "2026-12-26",
    timezone: "Asia/Kolkata",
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
      recognizedProductRefundPaise: 100000,
      cancelledUnrefundedProductPaise: 0,
      netSalesPaise: 539800,
      averageOrderValueGrossPaise: 328350,
      averageOrderValueMerchandisePaise: 319900,
      sourceEventCount: 5,
    },
    // Intentionally omits 2026-12-25 to verify missing calendar days are NOT fabricated!
    dailyTrend: [
      {
        metricDay: "2026-12-24",
        eligibleOrderCount: 2,
        prepaidOrderCount: 1,
        codOrderCount: 1,
        replacementOrderCount: 0,
        cancelledOrderCount: 0,
        refundCount: 0,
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
        successfulRefundPaise: 0,
        recognizedProductRefundPaise: 0,
        cancelledUnrefundedProductPaise: 0,
        netSalesPaise: 639800,
        sourceEventCount: 4,
        lastAggregatedAt: "2026-12-26T08:00:00Z",
      },
      {
        metricDay: "2026-12-26",
        eligibleOrderCount: 0,
        prepaidOrderCount: 0,
        codOrderCount: 0,
        replacementOrderCount: 0,
        cancelledOrderCount: 0,
        refundCount: 1,
        unitsSold: 0,
        grossMerchandiseValuePaise: 0,
        grossSalesPaise: 0,
        discountsPaise: 0,
        merchandiseTaxablePaise: 0,
        shippingPaise: 0,
        codFeePaise: 0,
        taxPaise: 0,
        capturedPaymentPaise: 0,
        codCollectedPaise: 0,
        successfulRefundPaise: 100000,
        recognizedProductRefundPaise: 100000,
        cancelledUnrefundedProductPaise: 0,
        netSalesPaise: -100000,
        sourceEventCount: 1,
        lastAggregatedAt: "2026-12-26T08:00:00Z",
      },
    ],
    ...overrides,
  };
}

function renderTrendsPage(response: MerchantAnalyticsResponse) {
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
    listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [OWNER_KITROOM] }),
    request: vi.fn().mockResolvedValue(response),
  });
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

describe("Analytics trends, Recharts & accessible HTML table (Phase 9F.2)", () => {
  it("switches series, preserves chart/table value parity, omits missing days, and renders negative net sales", async () => {
    renderTrendsPage(makeTrendAnalytics());

    // Chart view initially displays Net sales with accessible summary including negative day total
    const chartImg = await screen.findByRole(
      "img",
      {
        name: /Net sales daily bar chart in IST covering 2 recorded day\(s\); total ₹5,398\.00/i,
      },
      { timeout: 15000 },
    );
    expect(chartImg).toBeTruthy();

    // Switch series to Eligible orders (count scale, not mixed dual-axis)
    fireEvent.click(screen.getByRole("button", { name: "Eligible orders" }));
    expect(
      screen.getByRole("img", {
        name: /Eligible orders daily bar chart in IST covering 2 recorded day\(s\); total 2 orders/i,
      }),
    ).toBeTruthy();

    // Toggle to accessible HTML table alternative
    fireEvent.click(screen.getByRole("button", { name: "Table" }));
    const table = await screen.findByRole("table");
    const rows = within(table).getAllByRole("row");
    // 1 header row + exactly 2 backend rows (2026-12-25 is NOT fabricated)
    expect(rows.length).toBe(3);
    expect(within(table).getByText("2026-12-24")).toBeTruthy();
    expect(within(table).queryByText("2026-12-25")).toBeNull();
    expect(within(table).getByText("2026-12-26")).toBeTruthy();
    expect(within(table).getByText("₹6,398.00")).toBeTruthy();
    expect(within(table).getByText("-₹1,000.00")).toBeTruthy();
    expect(within(table).getByText("2 (1 / 1)")).toBeTruthy();

    // Metric definitions match backend formula verbatim
    expect(
      screen.getByText(
        "merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise",
      ),
    ).toBeTruthy();
    expect(screen.getByText(/not statutory GST filing/i)).toBeTruthy();
  }, 30000);

  it("shows honest empty trend state without fabricating chart points", async () => {
    renderTrendsPage(makeTrendAnalytics({ dailyTrend: [] }));
    await screen.findByText("No daily metrics for this period");
    expect(screen.queryByRole("table")).toBeNull();
    expect(screen.queryByRole("img", { name: /daily bar chart/i })).toBeNull();
  });
});
