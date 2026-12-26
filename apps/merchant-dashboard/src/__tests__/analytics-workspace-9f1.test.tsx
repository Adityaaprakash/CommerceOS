import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type { MerchantAnalyticsResponse, MerchantWorkspaceSummary } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

vi.mock("recharts", () => ({
  ResponsiveContainer: ({ children }: { children: React.ReactNode }) => (
    <div data-testid="recharts-responsive-stub">{children}</div>
  ),
  BarChart: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
  Bar: () => null,
  CartesianGrid: () => null,
  ReferenceLine: () => null,
  Tooltip: () => null,
  XAxis: () => null,
  YAxis: () => null,
}));
import {
  formatAnalyticsMoney,
  getTodayInTimezone,
  resolvePresetRange,
  validateAnalyticsDateRange,
} from "../features/analytics/analytics-format";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT"],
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

const FULFILMENT_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "FULFILMENT",
  effectivePermissions: ["ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeAnalytics(overrides?: Partial<MerchantAnalyticsResponse>): MerchantAnalyticsResponse {
  return {
    tenantId: "tenant-kitroom",
    startDate: "2026-11-27",
    endDate: "2026-12-26",
    timezone: "Asia/Kolkata",
    definitionVersion: 1,
    currency: "INR",
    metricFocus: "ALL",
    netSalesFormula:
      "merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise",
    freshness: {
      lastAggregatedAt: "2026-12-26T07:00:00Z",
      pendingDirtyBuckets: 0,
      upToDate: true,
    },
    summary: {
      eligibleOrderCount: 3,
      prepaidOrderCount: 2,
      codOrderCount: 1,
      replacementOrderCount: 1,
      cancelledOrderCount: 0,
      refundCount: 1,
      unitsSold: 4,
      grossMerchandiseValuePaise: 980000,
      grossSalesPaise: 998000,
      discountsPaise: 20000,
      merchandiseTaxablePaise: 960000,
      shippingPaise: 12000,
      codFeePaise: 6000,
      taxPaise: 0,
      capturedPaymentPaise: 659800,
      codCollectedPaise: 0,
      successfulRefundPaise: 100000,
      recognizedProductRefundPaise: 100000,
      cancelledUnrefundedProductPaise: 0,
      netSalesPaise: 860000,
      averageOrderValueGrossPaise: 332666,
      averageOrderValueMerchandisePaise: 320000,
      sourceEventCount: 6,
    },
    dailyTrend: [
      {
        metricDay: "2026-12-25",
        eligibleOrderCount: 3,
        prepaidOrderCount: 2,
        codOrderCount: 1,
        replacementOrderCount: 1,
        cancelledOrderCount: 0,
        refundCount: 1,
        unitsSold: 4,
        grossMerchandiseValuePaise: 980000,
        grossSalesPaise: 998000,
        discountsPaise: 20000,
        merchandiseTaxablePaise: 960000,
        shippingPaise: 12000,
        codFeePaise: 6000,
        taxPaise: 0,
        capturedPaymentPaise: 659800,
        codCollectedPaise: 0,
        successfulRefundPaise: 100000,
        recognizedProductRefundPaise: 100000,
        cancelledUnrefundedProductPaise: 0,
        netSalesPaise: 860000,
        sourceEventCount: 6,
        lastAggregatedAt: "2026-12-26T07:00:00Z",
      },
    ],
    ...overrides,
  };
}

function renderAnalytics(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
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

describe("analytics-format helpers (Phase 9F.1)", () => {
  it("computes timezone-aware calendar dates across UTC and Asia/Kolkata midnight", () => {
    const instant = new Date("2026-12-31T19:00:00Z"); // 2027-01-01 00:30 IST
    expect(getTodayInTimezone("UTC", instant)).toBe("2026-12-31");
    expect(getTodayInTimezone("Asia/Kolkata", instant)).toBe("2027-01-01");
    expect(resolvePresetRange("TODAY", "Asia/Kolkata", instant)).toEqual({
      startDate: "2027-01-01",
      endDate: "2027-01-01",
    });
    expect(resolvePresetRange("CURRENT_MONTH", "Asia/Kolkata", instant)).toEqual({
      startDate: "2027-01-01",
      endDate: "2027-01-01",
    });
    expect(resolvePresetRange("LAST_7_DAYS", "UTC", instant)).toEqual({
      startDate: "2026-12-25",
      endDate: "2026-12-31",
    });
  });

  it("validates date range bounds and formats negative net sales cleanly", () => {
    expect(validateAnalyticsDateRange("2026-12-10", "2026-12-01").ok).toBe(false);
    expect(validateAnalyticsDateRange("2026-01-01", "2026-04-04").ok).toBe(false); // 94 days
    expect(validateAnalyticsDateRange("2026-01-01", "2026-04-03")).toEqual({
      ok: true,
      inclusiveDays: 93,
    });
    expect(formatAnalyticsMoney(-125050, "INR")).toBe("-₹1,250.50");
    expect(formatAnalyticsMoney(860000, "INR")).toBe("₹8,600.00");
  });
});

describe("AnalyticsPage (Phase 9F.1)", () => {
  it("renders four authoritative KPI cards in one request and validates custom ranges client-side", async () => {
    const requestMock = vi.fn().mockImplementation(async (path: string) => {
      if (path.startsWith("/merchant/analytics")) {
        return makeAnalytics();
      }
      throw new MerchantApiError({
        kind: "NOT_FOUND",
        status: 404,
        code: "NOT_FOUND",
        title: "Not found",
        detail: path,
        violations: [],
      });
    });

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
      request: requestMock,
    });

    renderAnalytics(apiClient);

    fireEvent.click(await screen.findByRole("button", { name: /Kitroom/i }));

    expect(
      await screen.findByTestId("kpi-netSales", undefined, { timeout: 5000 }),
    ).toHaveTextContent("₹8,600.00");
    expect(screen.getByTestId("kpi-grossSales")).toHaveTextContent("₹9,980.00");
    expect(screen.getByTestId("kpi-eligibleOrders")).toHaveTextContent("3");
    expect(screen.getByTestId("kpi-averageOrderValueGross")).toHaveTextContent("₹3,326.66");
    expect(screen.getByText(/Rollup up to date/i)).toBeTruthy();

    // Only one summary request issued for all 4 KPI cards
    expect(
      requestMock.mock.calls.filter(([p]) => String(p).startsWith("/merchant/analytics")).length,
    ).toBe(1);

    // Inverted range blocked client-side without issuing another request
    fireEvent.change(screen.getByLabelText("Start date"), { target: { value: "2026-12-20" } });
    fireEvent.change(screen.getByLabelText("End date"), { target: { value: "2026-12-10" } });
    fireEvent.click(screen.getByRole("button", { name: "Apply range" }));
    await screen.findByText(/Start date must be on or before end date/i);
    expect(
      requestMock.mock.calls.filter(([p]) => String(p).startsWith("/merchant/analytics")).length,
    ).toBe(1);

    // Switching timezone re-queries with UTC explicitly
    fireEvent.change(screen.getByLabelText("Reporting timezone"), { target: { value: "UTC" } });
    await waitFor(() => {
      const lastCall = requestMock.mock.calls
        .filter(([p]) => String(p).startsWith("/merchant/analytics"))
        .at(-1);
      expect(String(lastCall?.[0] ?? "")).toContain("timezone=UTC");
    });
  }, 15000);

  it("distinguishes unavailable backend errors from authoritative empty periods", async () => {
    let fail = true;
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
      request: vi.fn().mockImplementation(async () => {
        if (fail) {
          throw new MerchantApiError({
            kind: "SERVER_ERROR",
            status: 503,
            code: "SERVICE_UNAVAILABLE",
            title: "Unavailable",
            detail: "Backend busy",
            violations: [],
          });
        }
        return makeAnalytics({
          dailyTrend: [],
          summary: {
            ...makeAnalytics().summary!,
            eligibleOrderCount: 0,
            netSalesPaise: 0,
            grossSalesPaise: 0,
            averageOrderValueGrossPaise: 0,
          },
        });
      }),
    });

    renderAnalytics(apiClient);
    await screen.findByText("Analytics unavailable");
    expect(screen.queryByTestId("kpi-netSales")).toBeNull();

    fail = false;
    fireEvent.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByTestId("kpi-netSales")).toHaveTextContent("₹0.00");
    expect(screen.getByText(/No daily metrics for this period/i)).toBeTruthy();
  });

  it("blocks FULFILMENT without FINANCE_EXPORT from /analytics", async () => {
    const requestedPaths: string[] = [];
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        userId: "u-ful",
        displayName: "Fulfilment Ops",
        emailMasked: "f***@kitroom.example",
        emailVerified: true,
        mfaEnabled: true,
        csrfToken: "csrf-1",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({ workspaces: [FULFILMENT_KITROOM] }),
      request: vi.fn().mockImplementation(async (path: string) => {
        requestedPaths.push(path);
        throw new MerchantApiError({
          kind: "FORBIDDEN",
          status: 403,
          code: "FORBIDDEN",
          title: "Forbidden",
          detail: path,
          violations: [],
        });
      }),
    });

    renderAnalytics(apiClient);
    await screen.findByText("Permission required");
    expect(requestedPaths.some((p) => p.includes("/analytics"))).toBe(false);
  });
});
