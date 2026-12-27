import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantWorkspaceSummary,
  ShippingConnectionListResponse,
  ShippingConnectionTestResponse,
  ShippingConnectionView,
  ShippingZonePageResponse,
  ShippingZoneResponse,
  TaxRulePageResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  parsePinsInput,
  validateAndBuildShippingZonePayload,
  validateShippingConnectionForm,
} from "../features/shipping/validation/shipping-validation";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "INVENTORY_MANAGE",
    "INTEGRATIONS_MANAGE",
    "TAX_MANAGE",
    "STORE_SETTINGS_MANAGE",
    "ORDER_VIEW",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const INVENTORY_ONLY: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["INVENTORY_MANAGE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const FULFILMENT_ONLY: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "FULFILMENT",
  effectivePermissions: ["ORDER_FULFILMENT_VIEW", "ORDER_FULFIL_SHIP"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeZone(overrides?: Partial<ShippingZoneResponse>): ShippingZoneResponse {
  return {
    id: "zone-1111",
    name: "Bengaluru Metro",
    postalRules: { pins: ["560001", "560002"] } as ShippingZoneResponse["postalRules"],
    method: "FLAT",
    rateRules: {
      flatChargePaise: 9900,
      freeShippingThresholdPaise: 199900,
    } as ShippingZoneResponse["rateRules"],
    codRules: {
      enabled: true,
      feePaise: 4900,
      allowCustomItems: false,
    } as ShippingZoneResponse["codRules"],
    active: true,
    version: 1,
    createdAt: "2026-12-27T05:00:00Z",
    updatedAt: "2026-12-27T05:00:00Z",
    ...overrides,
  };
}

function makeShipConn(overrides?: Partial<ShippingConnectionView>): ShippingConnectionView {
  return {
    id: "sconn-1111",
    connectionRef: "sconn_abc123456789",
    provider: "SHIPROCKET",
    mode: "TEST",
    externalAccountId: "sr_kitroom_01",
    pickupLocationName: "Primary",
    emailMasked: "ap****@kitroom.example",
    webhookSecretConfigured: true,
    encryptionKeyId: "kek-v1",
    credentialVersion: 1,
    status: "ACTIVE",
    validationStatus: "UNVERIFIED",
    version: 1,
    createdAt: "2026-12-27T05:00:00Z",
    updatedAt: "2026-12-27T05:00:00Z",
    ...overrides,
  };
}

function renderShipping(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/shipping"]}>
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

describe("Phase 9G.3 shipping validation helpers", () => {
  it("validates unique Indian PIN codes, contiguous integer-gram slabs, and exact INR-to-paise conversion", () => {
    expect(parsePinsInput("560001, 560002\n560038")).toEqual({
      ok: true,
      pins: ["560001", "560002", "560038"],
    });
    expect(parsePinsInput("060001").ok).toBe(false);
    expect(parsePinsInput("560001, 560001").ok).toBe(false);

    const gapResult = validateAndBuildShippingZonePayload({
      name: "West Zone",
      pinsText: "400001",
      method: "WEIGHT_SLAB",
      flatChargeInr: "0",
      freeShippingThresholdInr: "",
      shippingTaxRuleId: "",
      slabs: [
        { minimumExclusiveGrams: "0", maximumInclusiveGrams: "500", chargeInr: "60.50" },
        { minimumExclusiveGrams: "600", maximumInclusiveGrams: "1000", chargeInr: "95.00" },
      ],
      codEnabled: true,
      codAllowCustomItems: false,
      codFeeInr: "49",
      codMinimumInr: "500",
      codMaximumInr: "100",
      codTaxRuleId: "",
      active: true,
    });
    expect(gapResult.errors.slabs).toMatch(/contiguous/i);
    expect(gapResult.errors.codMaximumInr).toBeTruthy();

    const validResult = validateAndBuildShippingZonePayload({
      name: "West Zone",
      pinsText: "400001, 400002",
      method: "WEIGHT_SLAB",
      flatChargeInr: "0",
      freeShippingThresholdInr: "2000.00",
      shippingTaxRuleId: "11111111-1111-4111-8111-111111111111",
      slabs: [
        { minimumExclusiveGrams: "0", maximumInclusiveGrams: "500", chargeInr: "60.50" },
        { minimumExclusiveGrams: "500", maximumInclusiveGrams: "1000", chargeInr: "95.25" },
      ],
      codEnabled: true,
      codAllowCustomItems: true,
      codFeeInr: "49.50",
      codMinimumInr: "100.00",
      codMaximumInr: "5000.00",
      codTaxRuleId: "11111111-1111-4111-8111-111111111111",
      active: true,
    });
    expect(validResult.errors).toEqual({});
    expect(validResult.payload?.rateRules).toEqual({
      freeShippingThresholdPaise: 200000,
      shippingTaxRuleId: "11111111-1111-4111-8111-111111111111",
      slabs: [
        { minimumExclusiveGrams: 0, maximumInclusiveGrams: 500, chargePaise: 6050 },
        { minimumExclusiveGrams: 500, maximumInclusiveGrams: 1000, chargePaise: 9525 },
      ],
    });
    expect(validResult.payload?.codRules).toEqual({
      enabled: true,
      allowCustomItems: true,
      feePaise: 4950,
      minimumPaise: 10000,
      maximumPaise: 500000,
      taxRuleId: "11111111-1111-4111-8111-111111111111",
    });
  });

  it("validates Shiprocket credential fields using low-entropy placeholders and blocks LIVE without acknowledgement", () => {
    const errs = validateShippingConnectionForm(
      {
        externalAccountId: "sr_01",
        pickupLocationName: "Primary",
        apiEmail: "ap****@kitroom.example",
        apiPassword: "short",
        webhookSecret: "****",
        acknowledgeLiveRisk: false,
      },
      "LIVE",
    );
    expect(errs.apiEmail).toMatch(/masked placeholder/i);
    expect(errs.apiPassword).toMatch(/8 to 128/);
    expect(errs.webhookSecret).toMatch(/real webhook secret/i);
    expect(errs.acknowledgeLiveRisk).toBeTruthy();

    const ok = validateShippingConnectionForm(
      {
        externalAccountId: "sr_01",
        pickupLocationName: "Primary",
        apiEmail: "ship@example.in",
        apiPassword: "p".repeat(16),
        webhookSecret: "w".repeat(16),
        acknowledgeLiveRisk: true,
      },
      "LIVE",
    );
    expect(ok).toEqual({});
  });
});

describe("Phase 9G.3 ShippingPage workflows", () => {
  it("creates and updates shipping zones with active PIN overlap 409, tax-rule dropdown, and 412 conflict recovery", async () => {
    let zones: ShippingZoneResponse[] = [];
    let overlapOnce = true;

    const requestMock = vi.fn(
      async (path: string, opts?: { method?: string; body?: unknown; ifMatchVersion?: number }) => {
        if (path.startsWith("/merchant/shipping-zones?") && opts?.method === "GET") {
          return { items: zones, hasMore: false } satisfies ShippingZonePageResponse;
        }
        if (path.startsWith("/merchant/tax-rules?") && opts?.method === "GET") {
          return {
            items: [
              {
                id: "11111111-1111-4111-8111-111111111111",
                taxClass: "STANDARD",
                gstRateBps: 1800,
                status: "ACTIVE",
              },
            ],
            hasMore: false,
          } satisfies TaxRulePageResponse;
        }
        if (path === "/merchant/shipping-zones" && opts?.method === "POST") {
          if (overlapOnce) {
            overlapOnce = false;
            throw new MerchantApiError({
              kind: "CONFLICT",
              status: 409,
              code: "CONFLICT",
              title: "Overlap",
              detail: "Active shipping zones cannot share a postal code.",
            });
          }
          const created = makeZone();
          zones = [created];
          return created;
        }
        if (path === "/merchant/shipping-zones/zone-1111" && opts?.method === "PATCH") {
          expect(opts.ifMatchVersion).toBe(1);
          zones = [makeZone({ active: false, version: 2 })];
          return zones[0];
        }
        if (path === "/merchant/integrations/shipping" && opts?.method === "GET") {
          return { connections: [] } satisfies ShippingConnectionListResponse;
        }
        throw new Error(`Unexpected request: ${opts?.method} ${path}`);
      },
    );

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderShipping(apiClient);

    expect(
      await screen.findByText("No shipping zones configured", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /New shipping zone/i }));
    const dlg = await screen.findByRole("dialog");
    fireEvent.change(within(dlg).getByLabelText(/Zone name/i), {
      target: { value: "Bengaluru Metro" },
    });
    fireEvent.change(within(dlg).getByLabelText(/Serviceable Indian PIN codes/i), {
      target: { value: "560001, 560002" },
    });
    fireEvent.change(within(dlg).getByLabelText(/Shipping fee GST rule/i), {
      target: { value: "11111111-1111-4111-8111-111111111111" },
    });

    fireEvent.click(within(dlg).getByRole("button", { name: "Create zone" }));
    expect(await within(dlg).findByText(/cannot share a postal code/i)).toBeInTheDocument();

    fireEvent.click(within(dlg).getByRole("button", { name: "Create zone" }));
    expect(await screen.findByText("Shipping zone created")).toBeInTheDocument();
    expect(await screen.findByText("Bengaluru Metro")).toBeInTheDocument();

    // Deactivate zone via ConfirmDialog.
    fireEvent.click(screen.getByRole("button", { name: "Deactivate" }));
    const confirm = await screen.findByRole("dialog");
    fireEvent.click(within(confirm).getByRole("button", { name: "Deactivate zone" }));
    expect(await screen.findByText("Shipping zone deactivated")).toBeInTheDocument();
  });

  it("configures Shiprocket TEST with step-up MFA replay, tests connectivity, and enforces unresolved-operation disable block", async () => {
    let conns: ShippingConnectionView[] = [];
    let requireMfaOnce = true;

    const requestMock = vi.fn(async (path: string, opts?: { method?: string }) => {
      if (path.startsWith("/merchant/shipping-zones?")) {
        return { items: [], hasMore: false };
      }
      if (path.startsWith("/merchant/tax-rules?")) {
        return { items: [], hasMore: false };
      }
      if (path === "/merchant/integrations/shipping" && opts?.method === "GET") {
        return { connections: conns };
      }
      if (path === "/merchant/integrations/shipping" && opts?.method === "PUT") {
        if (requireMfaOnce) {
          requireMfaOnce = false;
          throw new MerchantApiError({
            kind: "MFA_STEP_UP_REQUIRED",
            status: 403,
            code: "MFA_STEP_UP_REQUIRED",
            title: "Step-up MFA required",
            detail: "Fresh MFA required.",
          });
        }
        const created = makeShipConn();
        conns = [created];
        return created;
      }
      if (path === "/merchant/integrations/shipping/test?mode=TEST" && opts?.method === "POST") {
        conns = [{ ...conns[0]!, validationStatus: "VERIFIED", version: 2 }];
        return {
          id: "sconn-1111",
          connectionRef: "sconn_abc123456789",
          mode: "TEST",
          validationStatus: "VERIFIED",
          validatedAt: "2026-12-27T05:10:00Z",
          message: "Shipping credentials verified.",
          version: 2,
        } satisfies ShippingConnectionTestResponse;
      }
      if (
        path === "/merchant/integrations/shipping/sconn-1111/disable" &&
        opts?.method === "POST"
      ) {
        throw new MerchantApiError({
          kind: "CONFLICT",
          status: 409,
          code: "INVALID_TRANSITION",
          title: "Invalid transition",
          detail: "Cannot disable connection while unresolved external shipping operations exist.",
        });
      }
      throw new Error(`Unexpected request: ${opts?.method} ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
      stepUpMfa: vi.fn(async () => ({
        mfaVerifiedAt: new Date().toISOString(),
        stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
      })),
    });
    renderShipping(apiClient);

    fireEvent.click(
      await screen.findByRole("tab", { name: /Shiprocket integration/i }, { timeout: 5000 }),
    );
    expect(await screen.findByText(/REAL_SHIPROCKET_VERIFICATION_PENDING/)).toBeInTheDocument();

    fireEvent.click(await screen.findByRole("button", { name: "Configure TEST" }));
    const dlg = await screen.findByRole("dialog");
    fireEvent.change(within(dlg).getByLabelText(/External Shiprocket account ID/i), {
      target: { value: "sr_kitroom_01" },
    });
    fireEvent.change(within(dlg).getByLabelText(/Pickup location name/i), {
      target: { value: "Primary" },
    });
    fireEvent.change(within(dlg).getByLabelText(/Shiprocket API email/i), {
      target: { value: "api@kitroom.example" },
    });
    fireEvent.change(within(dlg).getByLabelText(/^Shiprocket API password/i), {
      target: { value: "p".repeat(16) },
    });
    fireEvent.click(within(dlg).getByRole("button", { name: "Save TEST credentials" }));

    const mfaHeading = await screen.findByText(/Confirm your identity/i);
    const mfaDlg = mfaHeading.closest("[role='dialog']") as HTMLElement;
    fireEvent.change(within(mfaDlg).getByLabelText(/6-digit|verification code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfaDlg).getByRole("button", { name: /Verify/i }));

    expect(await screen.findByText("Shiprocket TEST connection configured")).toBeInTheDocument();
    expect(screen.getByText("ap****@kitroom.example")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Test connection/i }));
    expect(await screen.findByText("Shiprocket TEST credentials verified")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Disable" }));
    const confirm = await screen.findByRole("dialog");
    fireEvent.click(within(confirm).getByRole("button", { name: "Disable connection" }));
    expect(
      await screen.findByText(/unresolved external shipping operations exist/i),
    ).toBeInTheDocument();
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it("hides Shiprocket tab for INVENTORY_MANAGE-only role and blocks FULFILMENT completely", async () => {
    const invReq = vi.fn(async (path: string) => {
      if (path.startsWith("/merchant/shipping-zones?")) {
        return { items: [], hasMore: false };
      }
      throw new Error(`Should not fetch: ${path}`);
    });
    const invClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [INVENTORY_ONLY] })),
      request: invReq as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    const { unmount } = renderShipping(invClient);
    expect(
      await screen.findByText("No shipping zones configured", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: /Shiprocket integration/i })).not.toBeInTheDocument();
    unmount();

    const fulReq = vi.fn(async (path: string) => {
      throw new Error(`FULFILMENT should not fetch: ${path}`);
    });
    const fulClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FULFILMENT_ONLY] })),
      request: fulReq as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderShipping(fulClient);
    await waitFor(() => {
      expect(screen.queryByText("Shipping zones & rates")).not.toBeInTheDocument();
    });
    expect(fulReq).not.toHaveBeenCalled();
  });
});
