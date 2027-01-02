import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  DisconnectDomainResponse,
  DomainVerificationResponse,
  MerchantWorkspaceSummary,
  RegisteredCustomDomainResponse,
  TenantDomainListResponse,
  TenantDomainResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  deriveDomainStage,
  previewCustomHostname,
} from "../features/domains/validation/domain-validation";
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

const SUBDOMAIN_ROW: TenantDomainResponse = {
  id: "dom-sub-1",
  normalizedHost: "kitroom.commerceos.local",
  domainType: "SUBDOMAIN",
  status: "VERIFIED",
  tlsStatus: "ACTIVE",
  primary: false,
  permanent: true,
  removable: false,
  routingEnabled: true,
  version: 2,
  challengeGeneration: 0,
  verificationAttempts: 0,
};

const CONNECTED_CUSTOM_ROW: TenantDomainResponse = {
  id: "dom-cust-1",
  normalizedHost: "shop.kitroom.example",
  domainType: "CUSTOM",
  status: "VERIFIED",
  tlsStatus: "ACTIVE",
  primary: true,
  permanent: false,
  removable: true,
  routingEnabled: true,
  version: 3,
  challengeGeneration: 1,
  verificationAttempts: 1,
};

const PENDING_CUSTOM_ROW: TenantDomainResponse = {
  id: "dom-cust-2",
  normalizedHost: "new.kitroom.example",
  domainType: "CUSTOM",
  status: "PENDING",
  tlsStatus: "PENDING",
  primary: false,
  permanent: false,
  removable: true,
  routingEnabled: false,
  version: 1,
  challengeGeneration: 1,
  challengeExpiresAt: "2027-01-03T10:00:00Z",
  dnsTxtRecordName: "_commerceos-challenge.new.kitroom.example",
  lastVerificationErrorCode: "DNS_TXT_NOT_FOUND",
  verificationAttempts: 1,
};

function renderDomainsRoute(
  requestMock: ReturnType<typeof vi.fn>,
  workspaces: readonly MerchantWorkspaceSummary[],
  initialEntry = "/domains",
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
    stepUpMfa: vi.fn().mockResolvedValue({
      mfaVerifiedAt: "2026-12-31T08:00:00Z",
      stepUpExpiresAt: "2026-12-31T08:10:00Z",
    }),
  });

  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });

  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Phase 10C.5 merchant domain management", () => {
  afterEach(() => {
    window.localStorage.clear();
    window.sessionStorage.clear();
    vi.restoreAllMocks();
  });

  it("normalizes valid custom hostnames and rejects unsafe inputs", () => {
    expect(previewCustomHostname("  Shop.Brand.COM. ")).toEqual({
      valid: true,
      normalized: "shop.brand.com",
      error: null,
    });
    expect(previewCustomHostname("https://shop.brand.com").valid).toBe(false);
    expect(previewCustomHostname("shop.brand.com:8443").valid).toBe(false);
    expect(previewCustomHostname("*.brand.com").valid).toBe(false);
    expect(previewCustomHostname("127.0.0.1").valid).toBe(false);
    expect(previewCustomHostname("localhost").valid).toBe(false);
    expect(previewCustomHostname("api.internal").valid).toBe(false);
    expect(previewCustomHostname("singlelabel").valid).toBe(false);
  });

  it("maps distinct server-derived domain stages without conflating DNS and TLS", () => {
    expect(deriveDomainStage(SUBDOMAIN_ROW).id).toBe("PERMANENT_SUBDOMAIN");
    expect(deriveDomainStage(PENDING_CUSTOM_ROW).id).toBe("OWNERSHIP_PENDING");
    expect(
      deriveDomainStage({
        ...CONNECTED_CUSTOM_ROW,
        tlsStatus: "PENDING",
        routingEnabled: false,
      }).id,
    ).toBe("CERT_PENDING");
    expect(
      deriveDomainStage({
        ...CONNECTED_CUSTOM_ROW,
        tlsStatus: "FAILED",
        routingEnabled: false,
      }).id,
    ).toBe("CERT_FAILED");
    expect(deriveDomainStage(CONNECTED_CUSTOM_ROW).id).toBe("CONNECTED");
    expect(
      deriveDomainStage({
        ...CONNECTED_CUSTOM_ROW,
        status: "DISCONNECTED",
        tlsStatus: "REVOKED",
        routingEnabled: false,
      }).id,
    ).toBe("DISCONNECTED");
  });

  it("denies non-OWNER workspace roles from /domains", async () => {
    const requestMock = vi.fn();
    renderDomainsRoute(requestMock, [MANAGER_KITROOM]);
    await waitFor(() => {
      expect(screen.getByText(/permission required/i)).toBeTruthy();
    });
    expect(requestMock).not.toHaveBeenCalled();
  });

  it("shows plan upgrade gate, ADR-012 boundary, and allows disconnect while gated", async () => {
    let disconnected = false;
    const requestMock = vi
      .fn()
      .mockImplementation(async (path: string, opts: { method: string }) => {
        if (path === "/merchant/domains" && opts.method === "GET") {
          const list: TenantDomainListResponse = {
            permanentSubdomain: "kitroom.commerceos.local",
            customDomainEntitlementStatus: "PLAN_UPGRADE_REQUIRED",
            domains: [
              disconnected ? { ...SUBDOMAIN_ROW, primary: true } : SUBDOMAIN_ROW,
              disconnected
                ? {
                    ...CONNECTED_CUSTOM_ROW,
                    status: "DISCONNECTED",
                    tlsStatus: "REVOKED",
                    primary: false,
                    removable: false,
                    routingEnabled: false,
                    version: 4,
                    disconnectedAt: "2026-12-31T08:05:00Z",
                    disconnectReason: "Moving domain",
                  }
                : CONNECTED_CUSTOM_ROW,
            ],
          };
          return list;
        }
        if (path === "/merchant/domains/dom-cust-1/disconnect" && opts.method === "POST") {
          disconnected = true;
          const res: DisconnectDomainResponse = {
            domain: {
              ...CONNECTED_CUSTOM_ROW,
              status: "DISCONNECTED",
              tlsStatus: "REVOKED",
              primary: false,
              removable: false,
              routingEnabled: false,
              version: 4,
            },
            alreadyDisconnected: false,
            restoredPrimarySubdomain: "kitroom.commerceos.local",
          };
          return res;
        }
        throw new Error(`Unexpected request: ${opts.method} ${path}`);
      });

    renderDomainsRoute(requestMock, [OWNER_KITROOM], "/merchant/domains");

    await waitFor(() => {
      expect(screen.getAllByText("kitroom.commerceos.local").length).toBeGreaterThan(0);
    });
    expect(
      screen.getAllByText(/Growth or Pro plan with an active subscription is required/i).length,
    ).toBeGreaterThan(0);
    expect(screen.getByText(/Non-removable/i)).toBeTruthy();
    expect(screen.getByText(/Self-service release or transfer is disabled/i)).toBeTruthy();
    expect(document.querySelector('input[type="file"]')).toBeNull();
    expect(screen.getByRole("button", { name: /add custom domain/i })).toBeDisabled();

    fireEvent.click(screen.getByRole("button", { name: /disconnect/i }));
    const reasonInput = await screen.findByLabelText(/reason \(optional\)/i);
    fireEvent.change(reasonInput, { target: { value: "Moving domain" } });
    fireEvent.click(screen.getByRole("button", { name: /disconnect domain/i }));

    await waitFor(() => {
      expect(
        screen.getByText(/Primary storefront host restored to kitroom.commerceos.local/i),
      ).toBeTruthy();
    });
    expect(requestMock).toHaveBeenCalledWith(
      "/merchant/domains/dom-cust-1/disconnect",
      expect.objectContaining({
        method: "POST",
        ifMatchVersion: 3,
        body: { reason: "Moving domain" },
      }),
    );
  });

  it("handles registration, in-memory one-time DNS token, rotation, and 429 cooldown without browser storage", async () => {
    const requestMock = vi
      .fn()
      .mockImplementation(async (path: string, opts: { method: string }) => {
        if (path === "/merchant/domains" && opts.method === "GET") {
          const list: TenantDomainListResponse = {
            permanentSubdomain: "kitroom.commerceos.local",
            customDomainEntitlementStatus: "AVAILABLE",
            domains: [SUBDOMAIN_ROW, PENDING_CUSTOM_ROW],
          };
          return list;
        }
        if (path === "/merchant/domains" && opts.method === "POST") {
          const created: RegisteredCustomDomainResponse = {
            domain: { ...PENDING_CUSTOM_ROW, id: "dom-cust-3", normalizedHost: "brand.example" },
            dnsTxtRecordName: "_commerceos-challenge.brand.example",
            challengeToken: "cos-verify-v1-ephemeral-token-check",
            challengeGeneration: 1,
            challengeExpiresAt: "2027-01-03T10:00:00Z",
          };
          return created;
        }
        if (path === "/merchant/domains/dom-cust-2/verify" && opts.method === "POST") {
          throw new MerchantApiError({
            kind: "RATE_LIMITED",
            status: 429,
            code: "RATE_LIMIT_EXCEEDED",
            title: "Too many requests",
            detail: "DNS verification rate limit reached.",
            retryAfterSeconds: 45,
          });
        }
        if (path === "/merchant/domains/dom-cust-2/challenge/rotate" && opts.method === "POST") {
          const rotated: RegisteredCustomDomainResponse = {
            domain: { ...PENDING_CUSTOM_ROW, version: 2, challengeGeneration: 2 },
            dnsTxtRecordName: "_commerceos-challenge.new.kitroom.example",
            challengeToken: "cos-verify-v1-rotated-check",
            challengeGeneration: 2,
            challengeExpiresAt: "2027-01-03T12:00:00Z",
          };
          return rotated;
        }
        const fallback: DomainVerificationResponse = {
          domain: PENDING_CUSTOM_ROW,
          verified: false,
          alreadyVerified: false,
          routingEnabled: false,
        };
        return fallback;
      });

    renderDomainsRoute(requestMock, [OWNER_KITROOM]);

    await waitFor(() => {
      expect(screen.getByText("new.kitroom.example")).toBeTruthy();
    });

    const hostInput = screen.getByLabelText(/custom storefront hostname/i);
    fireEvent.change(hostInput, { target: { value: "Brand.Example." } });
    expect(screen.getByText(/normalized hostname preview/i)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: /add custom domain/i }));

    await waitFor(() => {
      expect(screen.getByTestId("dns-copy-value-value").textContent).toBe(
        "cos-verify-v1-ephemeral-token-check",
      );
    });
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    fireEvent.click(screen.getByRole("button", { name: /verify dns txt/i }));
    await waitFor(() => {
      expect(screen.getByText(/rate limit cooldown active/i)).toBeTruthy();
    });
    expect(screen.getByText(/45s/i)).toBeTruthy();
  });
});
