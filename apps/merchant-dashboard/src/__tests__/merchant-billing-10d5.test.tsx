import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  BillingInvoiceDownloadResponse,
  BillingInvoiceView,
  MerchantSubscriptionResponse,
  MerchantWorkspaceSummary,
  SubscriptionOperationResponse,
  SubscriptionRecoveryResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  formatGraceCountdown,
  formatInrPaise,
  getSafeAuthorizationUrl,
  getSafeBillingDownloadHref,
} from "../features/billing/billing-format";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: ["BILLING_MANAGE", "STORE_SETTINGS_MANAGE", "AUDIT_VIEW_FULL"],
  extraPermissions: [],
  mfaMandatory: true,
};

const OWNER_LOOMCRAFT: MerchantWorkspaceSummary = {
  tenantId: "tenant-loomcraft",
  slug: "loomcraft",
  name: "Loomcraft",
  systemRole: "OWNER",
  effectivePermissions: ["BILLING_MANAGE", "STORE_SETTINGS_MANAGE", "AUDIT_VIEW_FULL"],
  extraPermissions: [],
  mfaMandatory: true,
};

const MANAGER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["CATALOG_READ", "ORDER_VIEW"],
  extraPermissions: [],
  mfaMandatory: false,
};

const PLANS = [
  {
    code: "STARTER",
    version: 1,
    name: "Starter",
    billingInterval: "MONTHLY",
    currency: "INR",
    unitPricePaise: 99900,
    availableForNewSubscriptions: true,
    pricingProvisional: true,
    trialEligible: true,
    entitlements: [{ featureCode: "CUSTOM_DOMAIN", enabled: false }],
  },
  {
    code: "GROWTH",
    version: 2,
    name: "Growth",
    billingInterval: "MONTHLY",
    currency: "INR",
    unitPricePaise: 1999900,
    availableForNewSubscriptions: true,
    pricingProvisional: true,
    trialEligible: false,
    entitlements: [{ featureCode: "CUSTOM_DOMAIN", enabled: true, limitValue: 3 }],
  },
];

const ACTIVE_SUBSCRIPTION: MerchantSubscriptionResponse = {
  tenantId: "tenant-kitroom",
  summary: {
    subscriptionId: "sub-kit-1",
    planCode: "STARTER",
    planName: "Starter",
    state: "ACTIVE",
    periodStart: "2026-12-01T00:00:00Z",
    periodEnd: "2027-01-01T00:00:00Z",
    provisionalCommercialPolicy: true,
    entitlementEnforcementGate: "BLOCKED_BY_PENDING_PHASE_10E",
  },
  planVersion: 1,
  billingInterval: "MONTHLY",
  currency: "INR",
  unitPricePaise: 99900,
  lastPaidPeriodStart: "2026-12-01T00:00:00Z",
  lastPaidPeriodEnd: "2027-01-01T00:00:00Z",
  cancelAtPeriodEnd: false,
  providerLinked: true,
  providerStatus: "active",
  mandateStatus: "AUTHORIZED",
  mandateAuthorizedAt: "2026-12-01T00:05:00Z",
  nextChargeAt: "2027-01-01T00:00:00Z",
  preDebitStatus: "QUEUED",
  preDebitScheduledFor: "2026-12-31T00:00:00Z",
  preDebitRequiresAfa: true,
  renewalFailureCount: 0,
  invoices: [],
  version: 4,
  pricingProvisional: true,
  availableNextActions: ["CHANGE_PLAN"],
  availablePlans: PLANS,
  termsHistory: [
    {
      id: "hist-1",
      eventKind: "INITIAL_ACTIVATION",
      previousState: "PENDING_AUTHORIZATION",
      newState: "ACTIVE",
      planCode: "STARTER",
      planVersion: 1,
      billingInterval: "MONTHLY",
      currency: "INR",
      baseAmountPaise: 99900,
      pricingProvisional: true,
      createdAt: "2026-12-01T00:05:00Z",
    },
  ],
  entitlementEnforcementGate: "BLOCKED_BY_PENDING_PHASE_10E",
};

const INVOICES: BillingInvoiceView[] = [
  {
    id: "inv-1",
    invoiceNumber: "COS-26-27-0001",
    fiscalSeries: "FY26-27",
    planCode: "STARTER",
    planVersion: 1,
    billingInterval: "MONTHLY",
    currency: "INR",
    baseAmountPaise: 99900,
    taxPaise: 17982,
    cgstPaise: 8991,
    sgstPaise: 8991,
    igstPaise: 0,
    totalAmountPaise: 117882,
    taxRateBps: 1800,
    supplyType: "INTRA_STATE",
    gstProvisional: true,
    state: "ISSUED",
    issuedAt: "2026-12-01T00:06:00Z",
    periodStart: "2026-12-01T00:00:00Z",
    periodEnd: "2027-01-01T00:00:00Z",
    pdfAvailable: true,
  },
];

function renderBillingRoute(
  requestMock: ReturnType<typeof vi.fn>,
  workspaces: readonly MerchantWorkspaceSummary[],
  initialEntry = "/billing",
  stepUpMock = vi.fn().mockResolvedValue({
    mfaVerifiedAt: "2027-01-01T10:00:00Z",
    stepUpExpiresAt: "2027-01-01T10:10:00Z",
  }),
) {
  const apiClient = createMockMerchantApiClient({
    request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    getSession: vi.fn().mockResolvedValue({
      authenticated: true,
      audience: "MERCHANT",
      authState: "AUTHENTICATED",
      displayName: "Kitroom Owner",
      emailMasked: "o***@kitroom.example",
      mfaEnabled: true,
      csrfToken: "csrf-test-token",
    }),
    listAuthorizedWorkspaces: vi.fn().mockResolvedValue({
      workspaces,
      requiresSelection: false,
    }),
    stepUpMfa: stepUpMock,
  });

  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });

  return {
    apiClient,
    ...render(
      <MemoryRouter initialEntries={[initialEntry]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          apiClient={apiClient}
          queryClient={queryClient}
        >
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    ),
  };
}

describe("Phase 10D.5 — merchant subscription and billing workspace", () => {
  afterEach(() => {
    window.localStorage.clear();
    window.sessionStorage.clear();
    vi.restoreAllMocks();
  });

  it("formats INR integer paise, grace countdowns, and rejects unsafe URLs", () => {
    expect(formatInrPaise(99900)).toBe("₹999.00");
    expect(formatInrPaise(1999900)).toBe("₹19,999.00");
    expect(formatInrPaise(null)).toBe("—");

    const now = Date.parse("2027-01-01T00:00:00Z");
    expect(formatGraceCountdown("2027-01-03T05:00:00Z", now)).toBe("2d 5h remaining");
    expect(formatGraceCountdown("2026-12-31T23:59:00Z", now)).toBe("Grace period ended");

    expect(getSafeAuthorizationUrl("https://rzp.io/i/abc")).toBe("https://rzp.io/i/abc");
    expect(getSafeAuthorizationUrl("javascript:alert(1)")).toBeNull();
    expect(getSafeAuthorizationUrl("http://127.0.0.1:9000/file.pdf")).toBeNull();
    expect(getSafeBillingDownloadHref("http://127.0.0.1:19000/inv.pdf", true)).toBe(
      "http://127.0.0.1:19000/inv.pdf",
    );
    expect(getSafeBillingDownloadHref("http://127.0.0.1:19000/inv.pdf", false)).toBeNull();
  });

  it("renders subscription overview, RBI AFA alert, Phase 10E gate, invoices, and handles safe PDF download", async () => {
    const clickedHrefs: string[] = [];
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (
      this: HTMLAnchorElement,
    ) {
      clickedHrefs.push(this.getAttribute("href") ?? "");
    });

    const downloadResp: BillingInvoiceDownloadResponse = {
      invoiceId: "inv-1",
      invoiceNumber: "COS-26-27-0001",
      downloadUrl: "https://storage.commerceos.example/invoices/inv-1.pdf?sig=abc",
      expiresAt: "2099-01-01T00:05:00Z",
      contentType: "application/pdf",
      gstProvisional: true,
    };

    const requestMock = vi.fn(async (path: string) => {
      if (path === "/merchant/subscription") return ACTIVE_SUBSCRIPTION;
      if (path.startsWith("/merchant/subscription/invoices?")) return INVOICES;
      if (path === "/merchant/subscription/invoices/inv-1/download") return downloadResp;
      throw new Error(`Unexpected request: ${path}`);
    });

    renderBillingRoute(requestMock, [OWNER_KITROOM]);

    expect(
      await screen.findByRole("heading", { level: 1, name: /Subscription & billing/i }),
    ).toBeInTheDocument();
    expect(await screen.findByText(/Starter \(STARTER v1\)/i)).toBeInTheDocument();
    expect(screen.getAllByText(/BLOCKED_BY_PENDING_PHASE_10E/i).length).toBeGreaterThan(0);
    expect(screen.getByText(/exceeds ₹15,000\.00/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^Current plan$/i })).toBeDisabled();
    expect(screen.getByText("COS-26-27-0001")).toBeInTheDocument();
    expect(screen.getByText(/CGST ₹89\.91 \+ SGST ₹89\.91/i)).toBeInTheDocument();

    fireEvent.click(
      screen.getByRole("button", { name: /Download PDF for invoice COS-26-27-0001/i }),
    );
    await waitFor(() => expect(clickedHrefs).toEqual([downloadResp.downloadUrl!]));
    expect(screen.getByText(/Invoice download started/i)).toBeInTheDocument();
    expect(window.localStorage.length + window.sessionStorage.length).toBe(0);
  });

  it("initiates plan change with fresh MFA step-up reusing the same Idempotency-Key", async () => {
    const idempotencyKeys: string[] = [];
    let attemptCount = 0;

    const opResponse: SubscriptionOperationResponse = {
      operationId: "op-1",
      status: "AWAITING_AUTHORIZATION",
      targetPlanCode: "GROWTH",
      targetPlanVersion: 2,
      authorizationUrl: "https://rzp.io/i/test123",
    };

    const requestMock = vi.fn(async (path: string, opts?: { idempotencyKey?: string }) => {
      if (path === "/merchant/subscription") {
        return attemptCount >= 2
          ? {
              ...ACTIVE_SUBSCRIPTION,
              pendingOperation: {
                operationId: "op-1",
                status: "AWAITING_AUTHORIZATION",
                targetPlanCode: "GROWTH",
                targetPlanVersion: 2,
                authorizationUrl: "https://rzp.io/i/test123",
              },
            }
          : ACTIVE_SUBSCRIPTION;
      }
      if (path.startsWith("/merchant/subscription/invoices?")) return [];
      if (path === "/merchant/subscription/change-plan") {
        attemptCount += 1;
        idempotencyKeys.push(opts?.idempotencyKey ?? "");
        if (attemptCount === 1) {
          throw new MerchantApiError({
            kind: "MFA_STEP_UP_REQUIRED",
            status: 403,
            code: "MFA_STEP_UP_REQUIRED",
            title: "Step-up required",
            detail: "Verify MFA to continue.",
          });
        }
        return opResponse;
      }
      throw new Error(`Unexpected request: ${path}`);
    });

    renderBillingRoute(requestMock, [OWNER_KITROOM]);

    fireEvent.click(await screen.findByRole("button", { name: /^Select plan$/i }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/₹19,999\.00/i)).toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole("button", { name: /Confirm & continue/i }));

    const totpInput = await screen.findByLabelText(/6-digit authenticator code/i);
    fireEvent.change(totpInput, { target: { value: "123456" } });
    fireEvent.click(screen.getByRole("button", { name: /Verify & continue/i }));

    await waitFor(() => expect(idempotencyKeys.length).toBe(2));
    expect(idempotencyKeys[0]).toMatch(/^sub-tenant-kitro-GROWTH-v2-/);
    expect(idempotencyKeys[0]).toBe(idempotencyKeys[1]);
    expect(await screen.findByRole("link", { name: /Complete authorization/i })).toHaveAttribute(
      "href",
      "https://rzp.io/i/test123",
    );
  });

  it("handles ambiguous OUTCOME_UNKNOWN blocking duplicate changes and supports recovery check", async () => {
    let recovered = false;
    const recoveryResp: SubscriptionRecoveryResponse = {
      operationsScanned: 1,
      operationsReconciled: 1,
      operationsEscalated: 0,
      operationsUnavailable: 0,
      currentSubscriptionState: "ACTIVE",
      entitlementEnforcementGate: "BLOCKED_BY_PENDING_PHASE_10E",
    };

    const requestMock = vi.fn(async (path: string) => {
      if (path === "/merchant/subscription") {
        if (recovered) return ACTIVE_SUBSCRIPTION;
        return {
          ...ACTIVE_SUBSCRIPTION,
          summary: {
            ...ACTIVE_SUBSCRIPTION.summary,
            state: "PAST_DUE",
            graceEnd: "2027-01-05T00:00:00Z",
          },
          renewalFailureCount: 2,
          pendingOperation: {
            operationId: "op-ambig",
            status: "OUTCOME_UNKNOWN",
            targetPlanCode: "GROWTH",
            targetPlanVersion: 2,
            uncertaintyReason: "PROVIDER_TIMEOUT",
          },
        };
      }
      if (path.startsWith("/merchant/subscription/invoices?")) return [];
      if (path === "/merchant/subscription/recover") {
        recovered = true;
        return recoveryResp;
      }
      throw new Error(`Unexpected request: ${path}`);
    });

    renderBillingRoute(requestMock, [OWNER_KITROOM]);

    expect(
      await screen.findByText(/Payment confirmation pending reconciliation/i),
    ).toBeInTheDocument();
    expect(screen.getByText(/2 renewal failures/i)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^Select plan$/i })).toBeDisabled();

    fireEvent.click(screen.getByRole("button", { name: /Check provider status/i }));
    await waitFor(() => expect(screen.getByText(/Provider status checked/i)).toBeInTheDocument());
    expect(await screen.findByRole("button", { name: /^Select plan$/i })).toBeEnabled();
  });

  it("denies non-OWNER access and hides Billing navigation item", async () => {
    const requestMock = vi.fn();
    renderBillingRoute(requestMock, [MANAGER_KITROOM]);

    expect(await screen.findByText(/permission required/i)).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /^Billing$/i })).not.toBeInTheDocument();
    expect(requestMock).not.toHaveBeenCalledWith(
      expect.stringContaining("/merchant/subscription"),
      expect.anything(),
    );
  });

  it("isolates subscription state cleanly when switching workspaces", async () => {
    const requestMock = vi.fn(async (path: string) => {
      if (path === "/merchant/subscription") {
        return ACTIVE_SUBSCRIPTION;
      }
      if (path.startsWith("/merchant/subscription/invoices?")) return INVOICES;
      throw new Error(`Unexpected path: ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/subscription") {
          const active = currentTenant;
          if (active === "tenant-loomcraft") {
            return {
              ...ACTIVE_SUBSCRIPTION,
              tenantId: "tenant-loomcraft",
              summary: {
                ...ACTIVE_SUBSCRIPTION.summary,
                planCode: "TRIAL",
                planName: "Loomcraft Trial Plan",
                state: "TRIALING",
                trialEnd: "2027-01-15T00:00:00Z",
              },
              invoices: [],
            };
          }
          return ACTIVE_SUBSCRIPTION;
        }
        if (path.startsWith("/merchant/subscription/invoices?")) {
          return currentTenant === "tenant-loomcraft" ? [] : INVOICES;
        }
        return requestMock(path);
      }) as ReturnType<typeof createMockMerchantApiClient>["request"],
      getSession: vi.fn().mockResolvedValue({
        authenticated: true,
        audience: "MERCHANT",
        authState: "AUTHENTICATED",
        displayName: "Multi Owner",
        emailMasked: "o***@example.com",
        mfaEnabled: true,
        csrfToken: "csrf-test-token",
      }),
      listAuthorizedWorkspaces: vi.fn().mockResolvedValue({
        workspaces: [OWNER_KITROOM, OWNER_LOOMCRAFT],
        requiresSelection: true,
      }),
    });
    let currentTenant = "tenant-kitroom";

    const queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    });

    render(
      <MemoryRouter initialEntries={["/billing"]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          apiClient={apiClient}
          queryClient={queryClient}
        >
          <AppRouter />
        </AppProviders>
      </MemoryRouter>,
    );

    const kitBtn = await screen.findByRole("button", { name: /Kitroom/i });
    fireEvent.click(kitBtn);
    expect(await screen.findByText(/Starter \(STARTER v1\)/i)).toBeInTheDocument();
    expect(screen.getByText("COS-26-27-0001")).toBeInTheDocument();

    currentTenant = "tenant-loomcraft";
    fireEvent.click(screen.getByRole("button", { name: /Kitroom.*switch workspace/i }));
    fireEvent.click(await screen.findByRole("menuitemradio", { name: /Loomcraft/i }));

    expect(await screen.findByText(/Loomcraft Trial Plan/i)).toBeInTheDocument();
    expect(screen.queryByText("COS-26-27-0001")).not.toBeInTheDocument();
  });

  it("shows empty, loading, and error states with retry for subscription and invoices", async () => {
    let failFirst = true;
    const requestMock = vi.fn(async (path: string) => {
      if (path === "/merchant/subscription") {
        if (failFirst) {
          failFirst = false;
          throw new MerchantApiError({
            kind: "SERVICE_UNAVAILABLE",
            status: 503,
            code: "PROVIDER_UNAVAILABLE",
            title: "Service unavailable",
            detail: "Billing service temporarily unavailable.",
          });
        }
        return {
          ...ACTIVE_SUBSCRIPTION,
          summary: undefined,
          invoices: [],
          termsHistory: [],
        };
      }
      if (path.startsWith("/merchant/subscription/invoices?")) return [];
      throw new Error(`Unexpected path: ${path}`);
    });

    renderBillingRoute(requestMock, [OWNER_KITROOM]);

    expect(await screen.findByText(/Could not load subscription details/i)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /Retry|Try again/i }));
    expect(await screen.findByText(/No SaaS billing invoices issued yet/i)).toBeInTheDocument();
    expect(screen.getByText(/No subscription history recorded yet/i)).toBeInTheDocument();
  });
});
