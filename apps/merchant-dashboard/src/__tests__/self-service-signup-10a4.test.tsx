import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { MerchantOnboardingReadinessResponse } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

function renderAt(initialPath: string, apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <AppProviders
        config={{
          appEnv: "development",
          apiBaseUrl: "/api/v1",
          platformBaseDomain: "commerceos.test",
          isProduction: false,
        }}
        queryClient={queryClient}
        apiClient={apiClient}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

const ANON_SESSION = {
  authenticated: false,
  audience: "MERCHANT" as const,
  csrfToken: "csrf-anon-fixture",
};

afterEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  vi.restoreAllMocks();
});

describe("Phase 10A.4 — Self-service signup, provisioning, MFA and trial onboarding", () => {
  it("validates signup inputs and blocks reserved subdomains, weak passwords, BiDi chars, and unchecked terms", async () => {
    const client = createMockMerchantApiClient({
      getSession: vi.fn(async () => ANON_SESSION),
    });
    renderAt("/signup", client);

    await screen.findByRole("heading", { name: /create your merchant store/i });
    fireEvent.change(screen.getByLabelText(/your full name/i), {
      target: { value: "Bad\u202EName" },
    });
    fireEvent.change(screen.getByLabelText(/work email/i), {
      target: { value: "not-an-email" },
    });
    fireEvent.change(screen.getByLabelText(/^password/i), {
      target: { value: "short" },
    });
    fireEvent.change(screen.getByLabelText(/store name/i), {
      target: { value: "A" },
    });
    fireEvent.change(screen.getByLabelText(/preferred store subdomain/i), {
      target: { value: "admin" },
    });
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));

    expect(await screen.findByText(/prohibited control or bidirectional/i)).toBeInTheDocument();
    expect(screen.getByText(/valid email address/i)).toBeInTheDocument();
    expect(screen.getByText(/at least 12 characters/i)).toBeInTheDocument();
    expect(screen.getByText(/at least 2 characters/i)).toBeInTheDocument();
    expect(screen.getByText(/reserved by the platform/i)).toBeInTheDocument();
    expect(screen.getByText(/must accept the terms/i)).toBeInTheDocument();
    expect(client.submitSelfServiceSignup).not.toHaveBeenCalled();
  });

  it("submits valid signup with non-enumerating 202 confirmation and keeps secrets out of browser storage", async () => {
    const submitSpy = vi.fn<
      (
        payload: unknown,
        key: string,
        csrf: string,
      ) => Promise<{ accepted: boolean; status: string; message: string }>
    >(async () => ({
      accepted: true,
      status: "VERIFICATION_PENDING",
      message: "If signup is eligible, check your email for verification instructions.",
    }));
    const client = createMockMerchantApiClient({
      getSession: vi.fn(async () => ANON_SESSION),
      submitSelfServiceSignup: submitSpy,
    });
    renderAt("/signup", client);

    await screen.findByRole("heading", { name: /create your merchant store/i });
    fireEvent.change(screen.getByLabelText(/your full name/i), {
      target: { value: "Ananya Rao" },
    });
    fireEvent.change(screen.getByLabelText(/work email/i), {
      target: { value: "ananya@loom.test" },
    });
    fireEvent.change(screen.getByLabelText(/^password/i), {
      target: { value: "StrongMerchantPass#2026" },
    });
    fireEvent.change(screen.getByLabelText(/store name/i), {
      target: { value: "Loom House" },
    });
    fireEvent.change(screen.getByLabelText(/preferred store subdomain/i), {
      target: { value: "Loom-House" },
    });
    expect(screen.getByText("https://loom-house.commerceos.test")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("checkbox"));
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));

    expect(await screen.findByRole("heading", { name: /check your email/i })).toBeInTheDocument();
    expect(screen.getByText(/if signup is eligible/i)).toBeInTheDocument();
    expect(submitSpy).toHaveBeenCalledTimes(1);
    const [payload, idemKey, csrf] = submitSpy.mock.calls[0]!;
    expect(payload).toEqual({
      ownerDisplayName: "Ananya Rao",
      email: "ananya@loom.test",
      password: "StrongMerchantPass#2026",
      storeDisplayName: "Loom House",
      subdomain: "loom-house",
      termsAccepted: true,
    });
    expect(idemKey).toMatch(/^ss-signup-/);
    expect(csrf).toBe("csrf-anon-fixture");
    expect(localStorage.length).toBe(0);
    expect(sessionStorage.length).toBe(0);
  });

  it("reuses Idempotency-Key across network timeout retries and rotates key after field edits", async () => {
    const keys: string[] = [];
    const submitSpy = vi.fn(async (_payload, key: string) => {
      keys.push(key);
      if (keys.length === 1) {
        throw new MerchantApiError({
          kind: "NETWORK",
          status: 0,
          code: "NETWORK_ERROR",
          title: "Network error",
          detail: "Timed out.",
        });
      }
      if (keys.length === 2) {
        throw new MerchantApiError({
          kind: "CONFLICT",
          status: 409,
          code: "CONFLICT",
          title: "Conflict",
          detail: "Subdomain slug is already claimed or reserved.",
        });
      }
      return {
        accepted: true,
        status: "VERIFICATION_PENDING",
        message: "If signup is eligible, check your email for verification instructions.",
      };
    });
    const client = createMockMerchantApiClient({
      getSession: vi.fn(async () => ANON_SESSION),
      submitSelfServiceSignup: submitSpy,
    });
    renderAt("/signup", client);

    await screen.findByRole("heading", { name: /create your merchant store/i });
    fireEvent.change(screen.getByLabelText(/your full name/i), { target: { value: "Dev Test" } });
    fireEvent.change(screen.getByLabelText(/work email/i), { target: { value: "dev@store.test" } });
    fireEvent.change(screen.getByLabelText(/^password/i), {
      target: { value: "StrongMerchantPass#2026" },
    });
    fireEvent.change(screen.getByLabelText(/store name/i), { target: { value: "Dev Store" } });
    fireEvent.change(screen.getByLabelText(/preferred store subdomain/i), {
      target: { value: "dev-store-1" },
    });
    fireEvent.click(screen.getByRole("checkbox"));
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));

    expect(await screen.findByText(/connection interrupted/i)).toBeInTheDocument();
    // Retry WITHOUT edits -> exact same Idempotency-Key.
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));
    expect(await screen.findByText(/already claimed or reserved/i)).toBeInTheDocument();
    expect(keys[0]).toBe(keys[1]);

    // Edit subdomain after 409 -> fresh Idempotency-Key.
    fireEvent.change(screen.getByLabelText(/preferred store subdomain/i), {
      target: { value: "dev-store-2" },
    });
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));
    expect(await screen.findByRole("heading", { name: /check your email/i })).toBeInTheDocument();
    expect(keys[2]).not.toBe(keys[0]);
  });

  it("handles 429 Retry-After and 503 email delivery unavailability honestly", async () => {
    const submitSpy = vi
      .fn()
      .mockRejectedValueOnce(
        new MerchantApiError({
          kind: "RATE_LIMITED",
          status: 429,
          code: "RATE_LIMIT_EXCEEDED",
          title: "Too many requests",
          detail: "Slow down.",
          retryAfterSeconds: 45,
        }),
      )
      .mockRejectedValueOnce(
        new MerchantApiError({
          kind: "SERVICE_UNAVAILABLE",
          status: 503,
          code: "AUTH_INFRASTRUCTURE_UNAVAILABLE",
          title: "Unavailable",
          detail: "Transactional email provider is unavailable.",
        }),
      );
    const client = createMockMerchantApiClient({
      getSession: vi.fn(async () => ANON_SESSION),
      submitSelfServiceSignup: submitSpy,
    });
    renderAt("/signup", client);

    await screen.findByRole("heading", { name: /create your merchant store/i });
    fireEvent.change(screen.getByLabelText(/your full name/i), { target: { value: "Dev Test" } });
    fireEvent.change(screen.getByLabelText(/work email/i), { target: { value: "dev@store.test" } });
    fireEvent.change(screen.getByLabelText(/^password/i), {
      target: { value: "StrongMerchantPass#2026" },
    });
    fireEvent.change(screen.getByLabelText(/store name/i), { target: { value: "Dev Store" } });
    fireEvent.change(screen.getByLabelText(/preferred store subdomain/i), {
      target: { value: "dev-store-rl" },
    });
    fireEvent.click(screen.getByRole("checkbox"));
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));

    expect(await screen.findByText(/wait 45 seconds/i)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /create merchant account/i }));
    expect(await screen.findByText(/email delivery is currently unavailable/i)).toBeInTheDocument();
  });

  it("redirects authenticated verified merchant into mandatory MFA enrollment after provisioning", async () => {
    let callCount = 0;
    const getSessionSpy = vi.fn(async () => {
      callCount += 1;
      if (callCount === 1) {
        return {
          ...AUTHENTICATED_SESSION_FIXTURE,
          mfaEnabled: false,
          authState: "AUTHENTICATED" as const,
        };
      }
      return {
        ...AUTHENTICATED_SESSION_FIXTURE,
        mfaEnabled: false,
        authState: "MFA_ENROLL_REQUIRED" as const,
      };
    });
    const provisionSpy = vi.fn(async () => ({
      tenantId: "33333333-3333-4333-8333-333333333333",
      slug: "mint-goods",
      primaryHost: "mint-goods.commerceos.test",
      status: "ACTIVE" as const,
      storefrontPublished: false,
      ownerRole: "OWNER",
      mfaEnrollmentRequired: true,
      idempotentReplay: false,
    }));
    const client = createMockMerchantApiClient({
      getSession: getSessionSpy,
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [] })),
      provisionSelfServiceWorkspace: provisionSpy,
    });
    renderAt("/signup/provision", client);

    await screen.findByRole("heading", { name: /create your store workspace/i });
    fireEvent.change(screen.getByLabelText(/store name/i), { target: { value: "Mint Goods" } });
    fireEvent.change(screen.getByLabelText(/permanent platform subdomain/i), {
      target: { value: "mint-goods" },
    });
    fireEvent.click(screen.getByRole("checkbox"));
    fireEvent.click(screen.getByRole("button", { name: /create workspace/i }));

    await waitFor(() => {
      expect(provisionSpy).toHaveBeenCalledTimes(1);
    });
    expect(
      await screen.findByRole("heading", { name: /set up two-step verification/i }),
    ).toBeInTheDocument();
  });

  it("blocks provisioning route when session already requires MFA enrollment", async () => {
    const client = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        ...AUTHENTICATED_SESSION_FIXTURE,
        mfaEnabled: false,
        authState: "MFA_ENROLL_REQUIRED" as const,
      })),
    });
    renderAt("/signup/provision", client);

    expect(
      await screen.findByRole("heading", { name: /set up two-step verification/i }),
    ).toBeInTheDocument();
  });

  it("renders authoritative read-only trial status on onboarding and links empty workspace screen to provisioning", async () => {
    const readiness: MerchantOnboardingReadinessResponse = {
      tenantId: "11111111-1111-4111-8111-111111111111",
      items: [],
      canRunTestCheckout: false,
      allEngineeringChecksReady: false,
      storefrontPublished: false,
      publicationGateStatus: "PREREQUISITES_INCOMPLETE",
      sampleServiceablePin: "",
      eligibleTestVariants: [],
      trialSubscription: {
        subscriptionId: "sub-1",
        planCode: "STARTER",
        planName: "Starter",
        state: "TRIALING",
        periodStart: "2026-12-29T10:00:00Z",
        periodEnd: "2027-01-12T10:00:00Z",
        trialEnd: "2027-01-12T10:00:00Z",
        provisionalCommercialPolicy: true,
        entitlementEnforcementGate: "BLOCKED_BY_PENDING_PHASE_10E",
      },
    };
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({
        workspaces: [
          {
            tenantId: "11111111-1111-4111-8111-111111111111",
            name: "New Store",
            slug: "new-store",
            systemRole: "OWNER" as const,
            effectivePermissions: [
              "STORE_SETTINGS_MANAGE" as const,
              "INTEGRATIONS_MANAGE" as const,
            ],
            extraPermissions: [],
            mfaMandatory: true,
          },
        ],
      })),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/onboarding/readiness") {
          return readiness;
        }
        throw new Error(`Unexpected path: ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });
    const { unmount } = renderAt("/onboarding", client);
    expect(await screen.findByText(/trial & plan status/i)).toBeInTheDocument();
    expect(screen.getByText(/Starter \(STARTER\)/i)).toBeInTheDocument();
    expect(screen.getByText("TRIALING")).toBeInTheDocument();
    expect(screen.getAllByText("BLOCKED_BY_PENDING_PHASE_10E").length).toBeGreaterThanOrEqual(1);
    unmount();

    const emptyWsClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [] })),
    });
    renderAt("/", emptyWsClient);
    expect(await screen.findByRole("link", { name: /create your store/i })).toHaveAttribute(
      "href",
      "/signup/provision",
    );
  });
});
