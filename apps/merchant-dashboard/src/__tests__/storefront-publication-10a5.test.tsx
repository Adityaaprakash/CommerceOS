import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantOnboardingReadinessResponse,
  MerchantWorkspaceSummary,
  StorefrontPublicationResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { MerchantApiError } from "../lib/api/errors";
import type { MerchantApiClient } from "../lib/api/merchant-client";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_WS: MerchantWorkspaceSummary = {
  tenantId: "tenant-pub-a",
  slug: "pub-a",
  name: "Pub Store A",
  systemRole: "OWNER",
  effectivePermissions: ["STORE_SETTINGS_MANAGE", "INTEGRATIONS_MANAGE"],
  extraPermissions: [],
  mfaMandatory: true,
};

function makeReadiness(
  overrides?: Partial<MerchantOnboardingReadinessResponse>,
): MerchantOnboardingReadinessResponse {
  return {
    tenantId: "tenant-pub-a",
    items: [],
    canRunTestCheckout: false,
    allEngineeringChecksReady: false,
    storefrontPublished: false,
    publicationGateStatus: "PREREQUISITES_INCOMPLETE",
    canPublishStorefront: false,
    publishBlockers: ["NO_PUBLISHED_PRODUCT", "TEST_CHECKOUT_REQUIRED"],
    primaryHost: "pub-a.commerceos.test",
    sampleServiceablePin: "",
    eligibleTestVariants: [],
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

afterEach(() => {
  vi.restoreAllMocks();
});

describe("Phase 10A.5 — Storefront publication readiness and guarded publish UI", () => {
  it("lists server publish blockers and disables publish when prerequisites are incomplete or blocked by Phase 10E", async () => {
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_WS] })),
      request: vi.fn(async (path: string) => {
        if (path === "/merchant/onboarding/readiness") {
          return makeReadiness({
            allEngineeringChecksReady: true,
            canPublishStorefront: false,
            publicationGateStatus: "BLOCKED_BY_PENDING_PHASE_10E",
            publishBlockers: ["BLOCKED_BY_PENDING_PHASE_10E"],
          });
        }
        throw new Error(`Unexpected path: ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });
    renderOnboarding(client);

    expect(await screen.findByText(/blocked by pending phase 10e entitlements/i)).toBeVisible();
    expect(screen.getByRole("button", { name: /publish storefront/i })).toBeDisabled();
  });

  it("confirms publication, replays after MFA_STEP_UP_REQUIRED with same Idempotency-Key, and refreshes authoritative state", async () => {
    const keys: string[] = [];
    let published = false;
    let publishCalls = 0;
    const stepUpSpy = vi.fn(async () => ({
      stepUpVerifiedAt: "2026-12-29T17:00:00Z",
      stepUpExpiresAt: "2026-12-29T17:10:00Z",
    }));

    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_WS] })),
      stepUpMfa: stepUpSpy,
      request: vi.fn(async (path: string, opts?: { method?: string; idempotencyKey?: string }) => {
        if (path === "/merchant/onboarding/readiness") {
          return makeReadiness({
            allEngineeringChecksReady: true,
            canPublishStorefront: !published,
            storefrontPublished: published,
            publicationGateStatus: published ? "PUBLISHED" : "READY_TO_PUBLISH",
            publishBlockers: [],
            publishedAt: published ? "2026-12-29T17:00:00Z" : undefined,
          });
        }
        if (path === "/merchant/onboarding/publish" && opts?.method === "POST") {
          publishCalls += 1;
          keys.push(opts.idempotencyKey ?? "");
          if (publishCalls === 1) {
            throw new MerchantApiError({
              kind: "MFA_STEP_UP_REQUIRED",
              status: 403,
              code: "MFA_STEP_UP_REQUIRED",
              title: "Step-up MFA required",
              detail: "Fresh MFA required.",
            });
          }
          published = true;
          const res: StorefrontPublicationResponse = {
            tenantId: "tenant-pub-a",
            storefrontPublished: true,
            idempotentReplay: false,
            primaryHost: "pub-a.commerceos.test",
            publicationGateStatus: "PUBLISHED",
            publishedAt: "2026-12-29T17:00:00Z",
            message: "Storefront published successfully.",
          };
          return res;
        }
        throw new Error(`Unexpected path: ${path}`);
      }) as unknown as MerchantApiClient["request"],
    });
    renderOnboarding(client);

    const publishBtn = await screen.findByRole("button", { name: /publish storefront/i });
    expect(publishBtn).toBeEnabled();
    fireEvent.click(publishBtn);
    fireEvent.click(await screen.findByRole("button", { name: /confirm & publish/i }));

    const totpInput = await screen.findByLabelText(/6-digit authenticator code/i);
    fireEvent.change(totpInput, { target: { value: "123456" } });
    fireEvent.click(screen.getByRole("button", { name: /verify & continue/i }));

    await waitFor(() => {
      expect(publishCalls).toBe(2);
    });
    expect(keys[0]).toBeTruthy();
    expect(keys[0]).toBe(keys[1]);
    expect(await screen.findByText(/storefront is published/i)).toBeVisible();
    expect(screen.getByRole("link", { name: /open storefront/i })).toHaveAttribute(
      "href",
      "https://pub-a.commerceos.test",
    );
  });
});
