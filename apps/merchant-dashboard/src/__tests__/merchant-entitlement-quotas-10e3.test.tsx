import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantSubscriptionResponse,
  MerchantWorkspaceSummary,
  PlanCatalogItemView,
  QuotaUsageMetricView,
  SubscriptionRecoveryResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  formatBytesCompact,
  formatEntitlementGateMeta,
  formatQuotaUsageSummary,
} from "../features/billing/billing-format";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom-10e3",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: ["BILLING_MANAGE", "STORE_SETTINGS_MANAGE", "AUDIT_VIEW_FULL"],
  extraPermissions: [],
  mfaMandatory: true,
};

const PLANS: PlanCatalogItemView[] = [
  {
    code: "STARTER",
    version: 1,
    name: "Starter",
    unitPricePaise: 79900,
    currency: "INR",
    billingInterval: "MONTHLY",
    pricingProvisional: true,
    availableForNewSubscriptions: true,
    trialEligible: true,
    entitlements: [
      { featureCode: "max_products", limitValue: 100, enabled: true },
      { featureCode: "max_storage_mb", limitValue: 1024, enabled: true },
      { featureCode: "custom_domain_enabled", limitValue: 0, enabled: false },
    ],
  },
  {
    code: "GROWTH",
    version: 1,
    name: "Growth",
    unitPricePaise: 149900,
    currency: "INR",
    billingInterval: "MONTHLY",
    pricingProvisional: true,
    availableForNewSubscriptions: true,
    trialEligible: false,
    entitlements: [
      { featureCode: "max_products", limitValue: 500, enabled: true },
      { featureCode: "max_storage_mb", limitValue: 5120, enabled: true },
      { featureCode: "custom_domain_enabled", limitValue: 1, enabled: true },
    ],
  },
];

function makeBaseSubscription(
  overrides: Partial<MerchantSubscriptionResponse> = {},
): MerchantSubscriptionResponse {
  return {
    tenantId: "tenant-kitroom-10e3",
    summary: {
      subscriptionId: "sub-10e3",
      planCode: "STARTER",
      planName: "Starter",
      state: "ACTIVE",
      periodStart: "2027-01-01T00:00:00Z",
      periodEnd: "2027-01-31T00:00:00Z",
      provisionalCommercialPolicy: true,
      entitlementEnforcementGate: "ENFORCED",
    },
    workspaceStatus: "ACTIVE",
    planVersion: 1,
    billingInterval: "MONTHLY",
    currency: "INR",
    unitPricePaise: 79900,
    cancelAtPeriodEnd: false,
    providerLinked: true,
    providerStatus: "active",
    mandateStatus: "AUTHORIZED",
    preDebitStatus: "NOT_SCHEDULED",
    preDebitRequiresAfa: false,
    renewalFailureCount: 0,
    invoices: [],
    version: 2,
    pricingProvisional: true,
    availableNextActions: ["CHANGE_PLAN"],
    availablePlans: PLANS,
    termsHistory: [],
    entitlementEnforcementGate: "ENFORCED",
    usageQuotas: [],
    ...overrides,
  };
}

function renderBilling(requestMock: ReturnType<typeof vi.fn>) {
  const apiClient = createMockMerchantApiClient({
    request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    getSession: vi.fn().mockResolvedValue({
      authenticated: true,
      audience: "MERCHANT",
      authState: "AUTHENTICATED",
      displayName: "Kitroom Owner",
      emailMasked: "o***@kitroom.example",
      mfaEnabled: true,
      csrfToken: "csrf-10e3",
    }),
    listAuthorizedWorkspaces: vi.fn().mockResolvedValue({
      workspaces: [OWNER_KITROOM],
    }),
    stepUpMfa: vi.fn().mockResolvedValue({
      mfaVerifiedAt: "2027-01-02T10:00:00Z",
      stepUpExpiresAt: "2027-01-02T10:15:00Z",
    }),
  });

  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });

  render(
    <MemoryRouter initialEntries={["/billing"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("Phase 10E.3 Billing quota telemetry, restricted mode & recovery UI", () => {
  it("formats BYTES, DAYS, BOOLEAN and gate metadata deterministically", () => {
    expect(formatBytesCompact(512 * 1024)).toBe("512 KB");
    expect(formatBytesCompact(250 * 1_048_576)).toBe("250 MB");
    expect(formatBytesCompact(1_024 * 1_048_576)).toBe("1.00 GB");

    const storageMetric: QuotaUsageMetricView = {
      resourceKey: "max_storage_mb",
      label: "Media storage",
      unit: "BYTES",
      usedValue: 850 * 1_048_576,
      limitValue: 1024 * 1_048_576,
      percentUsed: 83,
      featureEnabled: true,
      warningThresholdReached: true,
      limitReached: false,
      exceededAfterDowngrade: false,
    };
    expect(formatQuotaUsageSummary(storageMetric)).toBe("850 MB / 1.00 GB");

    const daysMetric: QuotaUsageMetricView = {
      resourceKey: "analytics_retention_days",
      unit: "DAYS",
      limitValue: 90,
      featureEnabled: true,
    };
    expect(formatQuotaUsageSummary(daysMetric)).toBe("90 days");

    const badgeMetric: QuotaUsageMetricView = {
      resourceKey: "remove_platform_badge",
      unit: "BOOLEAN",
      featureEnabled: false,
    };
    expect(formatQuotaUsageSummary(badgeMetric)).toBe("Upgrade required");

    expect(formatEntitlementGateMeta("TENANT_RESTRICTED", "RESTRICTED").tone).toBe("danger");
    expect(formatEntitlementGateMeta("ENFORCED", "ACTIVE").tone).toBe("success");
  });

  it("renders metered quota progress bars, >=80% warning, 100% hard cap, and downgrade non-deletion alert", async () => {
    const quotas: QuotaUsageMetricView[] = [
      {
        resourceKey: "max_products",
        label: "Products",
        period: "LIFETIME",
        usedValue: 120,
        limitValue: 100,
        unit: "COUNT",
        percentUsed: 120,
        featureEnabled: true,
        warningThresholdReached: true,
        limitReached: true,
        exceededAfterDowngrade: true,
      },
      {
        resourceKey: "max_skus",
        label: "SKUs",
        period: "LIFETIME",
        usedValue: 420,
        limitValue: 500,
        unit: "COUNT",
        percentUsed: 84,
        featureEnabled: true,
        warningThresholdReached: true,
        limitReached: false,
        exceededAfterDowngrade: false,
      },
      {
        resourceKey: "max_monthly_orders",
        label: "Monthly orders",
        period: "2027-01",
        usedValue: 250,
        limitValue: 250,
        unit: "COUNT",
        percentUsed: 100,
        featureEnabled: true,
        warningThresholdReached: true,
        limitReached: true,
        exceededAfterDowngrade: false,
      },
      {
        resourceKey: "max_storage_mb",
        label: "Media storage",
        period: "LIFETIME",
        usedValue: 512 * 1_048_576,
        limitValue: 1024 * 1_048_576,
        unit: "BYTES",
        percentUsed: 50,
        featureEnabled: true,
        warningThresholdReached: false,
        limitReached: false,
        exceededAfterDowngrade: false,
      },
      {
        resourceKey: "analytics_retention_days",
        label: "Analytics retention",
        period: "PLAN",
        usedValue: 0,
        limitValue: 90,
        unit: "DAYS",
        featureEnabled: true,
        warningThresholdReached: false,
        limitReached: false,
        exceededAfterDowngrade: false,
      },
      {
        resourceKey: "remove_platform_badge",
        label: "White-label storefront",
        period: "PLAN",
        usedValue: 0,
        unit: "BOOLEAN",
        featureEnabled: false,
        warningThresholdReached: false,
        limitReached: false,
        exceededAfterDowngrade: false,
      },
    ];

    const requestMock = vi.fn(async (path: string) => {
      if (path === "/merchant/subscription") {
        return makeBaseSubscription({ usageQuotas: quotas });
      }
      if (path.startsWith("/merchant/subscription/invoices?")) return [];
      throw new Error(`Unexpected path: ${path}`);
    });

    renderBilling(requestMock);

    expect(
      await screen.findByRole("heading", { name: /Plan usage & quotas/i }),
    ).toBeInTheDocument();
    expect(screen.getByText(/Existing usage exceeds downgraded plan limits/i)).toBeInTheDocument();
    expect(
      screen.getByText(/never deletes your existing products, SKUs, staff, coupons, or domains/i),
    ).toBeInTheDocument();
    expect(screen.getByText(/Approaching plan quota threshold \(>= 80%\)/i)).toBeInTheDocument();
    expect(screen.getByText(/Plan quota limit reached/i)).toBeInTheDocument();
    expect(screen.getByText("120 / 100")).toBeInTheDocument();
    expect(screen.getByText("420 / 500")).toBeInTheDocument();
    expect(screen.getByText("512 MB / 1.00 GB")).toBeInTheDocument();
    expect(screen.getByText("Month 2027-01")).toBeInTheDocument();
    expect(screen.getByText("90 days")).toBeInTheDocument();
    expect(screen.getAllByRole("progressbar").length).toBeGreaterThanOrEqual(4);
  });

  it("renders RESTRICTED workspace recovery banner with preserved capabilities and recovers back to ENFORCED", async () => {
    let recovered = false;
    const recoverResp: SubscriptionRecoveryResponse = {
      operationsScanned: 1,
      operationsReconciled: 1,
      operationsEscalated: 0,
      operationsUnavailable: 0,
      currentSubscriptionState: "ACTIVE",
      entitlementEnforcementGate: "ENFORCED",
    };

    const requestMock = vi.fn(async (path: string) => {
      if (path === "/merchant/subscription") {
        if (recovered) {
          return makeBaseSubscription({
            workspaceStatus: "ACTIVE",
            entitlementEnforcementGate: "ENFORCED",
            summary: {
              subscriptionId: "sub-rec-1",
              planCode: "GROWTH",
              planName: "Growth",
              state: "ACTIVE",
              periodStart: "2027-01-02T00:00:00Z",
              periodEnd: "2027-02-01T00:00:00Z",
              entitlementEnforcementGate: "ENFORCED",
            },
          });
        }
        return makeBaseSubscription({
          workspaceStatus: "RESTRICTED",
          entitlementEnforcementGate: "TENANT_RESTRICTED",
          expiredAt: "2027-01-01T00:00:00Z",
          summary: {
            subscriptionId: "sub-expired-1",
            planCode: "STARTER",
            planName: "Starter",
            state: "EXPIRED",
            periodStart: "2026-12-01T00:00:00Z",
            periodEnd: "2026-12-25T00:00:00Z",
            graceEnd: "2027-01-01T00:00:00Z",
            entitlementEnforcementGate: "TENANT_RESTRICTED",
          },
          availableNextActions: ["START_SUBSCRIPTION"],
        });
      }
      if (path.startsWith("/merchant/subscription/invoices?")) return [];
      if (path === "/merchant/subscription/recover") {
        recovered = true;
        return recoverResp;
      }
      throw new Error(`Unexpected path: ${path}`);
    });

    renderBilling(requestMock);

    expect(
      await screen.findByText(/Workspace in RESTRICTED mode — subscription recovery required/i),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        /Existing order fulfilment, shipping, refunds, invoices, compliance CSV exports/i,
      ),
    ).toBeInTheDocument();
    expect(screen.getAllByText("Workspace restricted").length).toBeGreaterThanOrEqual(1);

    fireEvent.click(screen.getByRole("button", { name: /Check provider status/i }));

    await waitFor(() => expect(screen.getByText(/Growth \(GROWTH v1\)/i)).toBeInTheDocument());
    expect(screen.getAllByText(/ENFORCED/i).length).toBeGreaterThan(0);
    expect(
      screen.queryByText(/Workspace in RESTRICTED mode — subscription recovery required/i),
    ).not.toBeInTheDocument();
  });
});
