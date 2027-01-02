import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantOnboardingReadinessResponse,
  MerchantWorkspaceSummary,
  TestCheckoutResultResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: ["STORE_SETTINGS_MANAGE", "INTEGRATIONS_MANAGE", "AUDIT_VIEW_FULL"],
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

const CATALOG_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeReadiness(
  overrides?: Partial<MerchantOnboardingReadinessResponse>,
): MerchantOnboardingReadinessResponse {
  return {
    tenantId: "tenant-kitroom",
    items: [
      {
        id: "storeIdentity",
        title: "Business & grievance identity",
        status: "COMPLETE",
        requiredForPublish: true,
        detail: "Legal name, support email, and grievance officer details are configured.",
        actionPath: "/settings",
      },
      {
        id: "paymentTestConnection",
        title: "TEST payment gateway verification",
        status: "VERIFIED",
        requiredForPublish: true,
        detail: "Active TEST connection verified.",
        actionPath: "/payments",
        externalGate: "REAL_RAZORPAY_TEST_VERIFICATION_PENDING",
      },
      {
        id: "testCheckout",
        title: "Isolated TEST checkout verification",
        status: "NOT_STARTED",
        requiredForPublish: true,
        detail: "Run an isolated TEST checkout against your verified TEST payment connection.",
        actionPath: "/onboarding",
      },
      {
        id: "storefrontPublication",
        title: "Storefront publication gate",
        status: "BLOCKED",
        requiredForPublish: true,
        detail: "Self-serve publish endpoint is deferred to Phase 10A platform onboarding.",
        actionPath: "/onboarding",
      },
    ],
    canRunTestCheckout: true,
    allEngineeringChecksReady: false,
    storefrontPublished: false,
    publicationGateStatus: "PREREQUISITES_INCOMPLETE",
    sampleServiceablePin: "560001",
    eligibleTestVariants: [
      {
        productId: "prod-1",
        variantId: "var-1",
        productTitle: "Match Jersey",
        sku: "KIT-HOME-M",
        optionSignature: "size=M",
        unitPricePaise: 149900,
        availableQty: 10,
      },
    ],
    ...overrides,
  };
}

function renderOnboarding(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/onboarding"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

function makeClient(
  workspace: MerchantWorkspaceSummary,
  requestImpl?: (path: string, options?: { method?: string; idempotencyKey?: string }) => unknown,
) {
  const requestMock = vi.fn(
    async (path: string, options?: { method?: string; idempotencyKey?: string }) => {
      if (requestImpl) {
        return requestImpl(path, options);
      }
      throw new Error(`Unexpected request: ${options?.method ?? "GET"} ${path}`);
    },
  );
  return {
    requestMock,
    apiClient: createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [workspace] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
      stepUpMfa: vi.fn(async () => ({
        mfaVerifiedAt: new Date().toISOString(),
        stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
      })),
    }),
  };
}

afterEach(() => {
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("Phase 9G.5 OnboardingPage", () => {
  it("renders live checklist, honest Phase 10A notice, and zero fake publish button", async () => {
    const { apiClient } = makeClient(OWNER_KITROOM, (path, options) => {
      if (path === "/merchant/onboarding/readiness" && (options?.method ?? "GET") === "GET") {
        return makeReadiness();
      }
      throw new Error(`Unexpected: ${options?.method} ${path}`);
    });
    renderOnboarding(apiClient);

    await screen.findByRole(
      "heading",
      { level: 1, name: "Onboarding & readiness" },
      { timeout: 5000 },
    );
    expect(
      screen.getAllByText(/Subscription entitlement required to publish|ENFORCED/i).length,
    ).toBeGreaterThanOrEqual(1);
    expect(screen.getByText(/REAL_RAZORPAY_TEST_VERIFICATION_PENDING/)).toBeInTheDocument();
    expect(await screen.findByText("Business & grievance identity")).toBeInTheDocument();
    expect(screen.getByText("Isolated TEST checkout verification")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /publish storefront/i })).toBeDisabled();
    expect(screen.queryByRole("button", { name: /^publish$/i })).not.toBeInTheDocument();
  });

  it("validates confirmation checkbox and PIN before sending TEST checkout request", async () => {
    let checkoutCalls = 0;
    const { apiClient } = makeClient(OWNER_KITROOM, (path, options) => {
      if (path === "/merchant/onboarding/readiness" && (options?.method ?? "GET") === "GET") {
        return makeReadiness();
      }
      if (path === "/merchant/onboarding/test-checkout" && options?.method === "POST") {
        checkoutCalls += 1;
        return {};
      }
      throw new Error(`Unexpected: ${options?.method} ${path}`);
    });
    renderOnboarding(apiClient);

    await screen.findByRole("button", { name: /run isolated test checkout/i }, { timeout: 5000 });
    const pinInput = screen.getByLabelText(/test shipping pin code/i);
    fireEvent.change(pinInput, { target: { value: "000111" } });
    fireEvent.click(screen.getByRole("button", { name: /run isolated test checkout/i }));
    expect(await screen.findByText(/valid 6-digit indian pin code/i)).toBeInTheDocument();

    fireEvent.change(pinInput, { target: { value: "560001" } });
    fireEvent.click(screen.getByRole("button", { name: /run isolated test checkout/i }));
    expect(
      await screen.findByText(/confirm that this executes an isolated test checkout/i),
    ).toBeInTheDocument();
    expect(checkoutCalls).toBe(0);
  });

  it("runs step-up MFA and replays with identical Idempotency-Key on success", async () => {
    const keys: string[] = [];
    let attempt = 0;
    let verified = false;
    const result: TestCheckoutResultResponse = {
      status: "VERIFIED",
      orderId: "ord-test-1",
      orderNumber: "TEST-2026-0001",
      paymentAttemptId: "pay-test-1",
      providerOrderId: "order_test_0001",
      subtotalPaise: 149900,
      shippingPaise: 7500,
      grandTotalPaise: 157400,
      currency: "INR",
      paymentMode: "TEST",
      reservationReleased: true,
      idempotentReplay: false,
      testCheckoutVerifiedAt: "2026-12-27T08:00:00Z",
    };

    const { apiClient } = makeClient(OWNER_KITROOM, (path, options) => {
      if (path === "/merchant/onboarding/readiness" && (options?.method ?? "GET") === "GET") {
        return makeReadiness(
          verified
            ? {
                allEngineeringChecksReady: true,
                testCheckoutVerifiedAt: "2026-12-27T08:00:00Z",
                lastTestOrder: {
                  orderId: "ord-test-1",
                  orderNumber: "TEST-2026-0001",
                  status: "PENDING_PAYMENT",
                  grandTotalPaise: 157400,
                  currency: "INR",
                  providerOrderId: "order_test_0001",
                  createdAt: "2026-12-27T08:00:00Z",
                },
              }
            : undefined,
        );
      }
      if (path === "/merchant/onboarding/test-checkout" && options?.method === "POST") {
        keys.push(options.idempotencyKey ?? "");
        attempt += 1;
        if (attempt === 1) {
          throw new MerchantApiError({
            kind: "MFA_STEP_UP_REQUIRED",
            status: 403,
            code: "MFA_STEP_UP_REQUIRED",
            title: "MFA Required",
            detail: "Fresh TOTP required",
          });
        }
        verified = true;
        return result;
      }
      throw new Error(`Unexpected: ${options?.method} ${path}`);
    });

    renderOnboarding(apiClient);
    await screen.findByRole("button", { name: /run isolated test checkout/i }, { timeout: 5000 });
    fireEvent.click(
      screen.getByLabelText(/i confirm this runs an isolated test order without live credentials/i),
    );
    fireEvent.click(screen.getByRole("button", { name: /run isolated test checkout/i }));

    const mfaHeading = await screen.findByText(/Confirm your identity/i);
    const mfaDialog = mfaHeading.closest("[role='dialog']") as HTMLElement;
    fireEvent.change(within(mfaDialog).getByLabelText(/6-digit|verification code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfaDialog).getByRole("button", { name: /Verify/i }));

    expect(await screen.findByText(/Isolated TEST checkout verified/i)).toBeInTheDocument();
    expect(screen.getAllByText("TEST-2026-0001").length).toBeGreaterThanOrEqual(1);
    expect(keys.length).toBe(2);
    expect(keys[0]).toBe(keys[1]);
    expect(keys[0]).toMatch(/^onb-test-/);
  });

  it("shows honest failure alert and keeps checklist unverified on provider error", async () => {
    const { apiClient } = makeClient(OWNER_KITROOM, (path, options) => {
      if (path === "/merchant/onboarding/readiness" && (options?.method ?? "GET") === "GET") {
        return makeReadiness();
      }
      if (path === "/merchant/onboarding/test-checkout" && options?.method === "POST") {
        throw new MerchantApiError({
          kind: "SERVICE_UNAVAILABLE",
          status: 502,
          code: "PAYMENT_CONNECTION_UNAVAILABLE",
          title: "Bad Gateway",
          detail: "Razorpay TEST provider returned HTTP 502.",
        });
      }
      throw new Error(`Unexpected: ${options?.method} ${path}`);
    });

    renderOnboarding(apiClient);
    await screen.findByRole("button", { name: /run isolated test checkout/i }, { timeout: 5000 });
    fireEvent.click(
      screen.getByLabelText(/i confirm this runs an isolated test order without live credentials/i),
    );
    fireEvent.click(screen.getByRole("button", { name: /run isolated test checkout/i }));

    expect(await screen.findByText(/TEST checkout did not succeed/i)).toBeInTheDocument();
    expect(screen.getAllByText(/Prerequisites incomplete/i).length).toBeGreaterThanOrEqual(1);
  });

  it("denies MANAGER and CATALOG roles before fetching readiness", async () => {
    for (const workspace of [MANAGER_KITROOM, CATALOG_KITROOM]) {
      const { apiClient, requestMock } = makeClient(workspace);
      const view = renderOnboarding(apiClient);
      expect(await screen.findByText("Permission required")).toBeInTheDocument();
      await waitFor(() => {
        expect(
          requestMock.mock.calls.some(([path]) => String(path).includes("/merchant/onboarding")),
        ).toBe(false);
      });
      view.unmount();
    }
  });
});
