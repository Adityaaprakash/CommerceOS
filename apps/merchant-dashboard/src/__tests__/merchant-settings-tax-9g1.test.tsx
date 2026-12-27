import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantSettingsResponse,
  MerchantWorkspaceSummary,
  TaxRulePageResponse,
  TaxRuleResponse,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  buildGstSettingsPatch,
  buildStoreSettingsPatch,
  computeGstinCheckDigit,
  formatGstRateBps,
  getTaxRuleLockState,
  parseGstRatePercentToBps,
  settingsToGstForm,
  settingsToStoreForm,
  validateGstin,
  validateTaxRuleForm,
} from "../features/settings/validation/settings-validation";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const VALID_MH_PREFIX = "27ABCDE1234F1Z";
const VALID_MH_GSTIN = `${VALID_MH_PREFIX}${computeGstinCheckDigit(VALID_MH_PREFIX)}`;
const VALID_KA_PREFIX = "29ABCDE1234F1Z";
const VALID_KA_GSTIN = `${VALID_KA_PREFIX}${computeGstinCheckDigit(VALID_KA_PREFIX)}`;

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "STORE_SETTINGS_MANAGE",
    "TAX_MANAGE",
    "INTEGRATIONS_MANAGE",
    "INVENTORY_MANAGE",
    "ORDER_VIEW",
    "THEME_PUBLISH",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const STORE_ONLY_WORKSPACE: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["STORE_SETTINGS_MANAGE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const TAX_ONLY_WORKSPACE: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["TAX_MANAGE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const THEME_ONLY_WORKSPACE: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["THEME_PUBLISH"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeSettings(overrides?: Partial<MerchantSettingsResponse>): MerchantSettingsResponse {
  return {
    tenantId: "tenant-kitroom",
    legalName: "Kitroom Retail Private Limited",
    supportEmail: "care@kitroom.example",
    supportPhone: "+91 22 4000 1000",
    grievanceOfficerName: "Asha Rao",
    grievanceOfficerContact: "grievance@kitroom.example",
    gstRegistrationType: "REGULAR",
    gstin: VALID_MH_GSTIN,
    registeredStateCode: "27",
    taxInclusivePricing: true,
    fiscalSeries: "KIT26",
    shippingSettingsVersion: 2,
    reservationTtlMinutes: 15,
    codEnabled: true,
    version: 3,
    updatedAt: "2026-12-26T08:00:00Z",
    ...overrides,
  };
}

function makeTaxRule(overrides?: Partial<TaxRuleResponse>): TaxRuleResponse {
  return {
    id: "rule-1111",
    taxClass: "STANDARD",
    hsnCode: "6109",
    minUnitPricePaise: 0,
    maxUnitPricePaise: 100000,
    gstRateBps: 500,
    effectiveFrom: "2026-01-01T00:00:00Z",
    effectiveTo: undefined,
    status: "ACTIVE",
    version: 2,
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
    ...overrides,
  };
}

function renderSettings(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/settings"]}>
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

describe("Phase 9G.1 merchant settings & tax validation helpers", () => {
  it("validates Indian GSTIN format, state code, and mod-36 check digit", () => {
    const valid = validateGstin(` ${VALID_MH_GSTIN.toLowerCase()} `);
    expect(valid).toEqual({ ok: true, normalized: VALID_MH_GSTIN });

    expect(validateGstin(`${VALID_MH_PREFIX}0`).ok).toBe(VALID_MH_GSTIN.endsWith("0"));
    const badCheck = VALID_MH_GSTIN.endsWith("A") ? `${VALID_MH_PREFIX}B` : `${VALID_MH_PREFIX}A`;
    expect(validateGstin(badCheck).ok).toBe(false);

    const otherTerrPrefix = "97ABCDE1234F1Z";
    const otherTerrGstin = `${otherTerrPrefix}${computeGstinCheckDigit(otherTerrPrefix)}`;
    expect(validateGstin(otherTerrGstin).ok).toBe(false);
  });

  it("converts GST percentages to exact integer basis points", () => {
    expect(parseGstRatePercentToBps("18")).toEqual({ ok: true, bps: 1800 });
    expect(parseGstRatePercentToBps("2.5")).toEqual({ ok: true, bps: 250 });
    expect(parseGstRatePercentToBps("12.25")).toEqual({ ok: true, bps: 1225 });
    expect(parseGstRatePercentToBps("100.01").ok).toBe(false);
    expect(parseGstRatePercentToBps("5.125").ok).toBe(false);
    expect(formatGstRateBps(500)).toBe("5%");
    expect(formatGstRateBps(250)).toBe("2.5%");
    expect(formatGstRateBps(1800)).toBe("18%");
  });

  it("separates store-settings and GST PATCH payloads cleanly", () => {
    const current = makeSettings();
    const storeForm = { ...settingsToStoreForm(current), supportPhone: "+91 22 4999 0000" };
    const storePatch = buildStoreSettingsPatch(current, storeForm);
    expect(storePatch).toEqual({ supportPhone: "+91 22 4999 0000" });
    expect("gstin" in storePatch).toBe(false);
    expect("fiscalSeries" in storePatch).toBe(false);

    const gstForm = {
      ...settingsToGstForm(current),
      gstRegistrationType: "UNREGISTERED" as const,
      gstin: "",
    };
    const gstPatch = buildGstSettingsPatch(current, gstForm);
    expect(gstPatch).toEqual({ gstRegistrationType: "UNREGISTERED", clearGstin: true });
    expect("gstin" in gstPatch).toBe(false);
  });

  it("enforces tax rule validation rules mirroring backend policy", () => {
    const result = validateTaxRuleForm(
      {
        taxClass: "EXEMPT",
        hsnCode: "61",
        minUnitPriceInr: "500.00",
        maxUnitPriceInr: "100.00",
        gstRatePercent: "5",
        effectiveFromLocal: "2027-01-01T10:00",
        effectiveToLocal: "2026-12-31T10:00",
        status: "ARCHIVED",
      },
      { existingRule: null, lockState: getTaxRuleLockState(null) },
    );
    expect(result.errors.hsnCode).toBeTruthy();
    expect(result.errors.maxUnitPriceInr).toBeTruthy();
    expect(result.errors.gstRatePercent).toMatch(/0%/);
    expect(result.errors.effectiveToLocal).toBeTruthy();
    expect(result.errors.status).toMatch(/Archived/i);
  });
});

describe("Phase 9G.1 SettingsPage workflows", () => {
  it("loads store settings, saves non-tax patch with If-Match, and guards dirty tab switch", async () => {
    let settings = makeSettings();
    const requestMock = vi.fn(
      async (path: string, opts?: { method?: string; body?: unknown; ifMatchVersion?: number }) => {
        if (path === "/merchant/settings" && opts?.method === "GET") {
          return settings;
        }
        if (path === "/merchant/settings" && opts?.method === "PATCH") {
          expect(opts.ifMatchVersion).toBe(3);
          const body = opts.body as Record<string, unknown>;
          expect(body).toEqual({ supportPhone: "+91 22 4111 2222", reservationTtlMinutes: 20 });
          settings = { ...settings, ...body, version: 4 };
          return settings;
        }
        if (path.startsWith("/merchant/tax-rules")) {
          return { items: [], hasMore: false } satisfies TaxRulePageResponse;
        }
        throw new Error(`Unexpected request: ${opts?.method} ${path}`);
      },
    );

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderSettings(apiClient);

    const phoneInput = await screen.findByLabelText(/Support phone/i, undefined, { timeout: 5000 });
    expect(phoneInput).toHaveValue("+91 22 4000 1000");

    fireEvent.change(phoneInput, { target: { value: "+91 22 4111 2222" } });
    fireEvent.change(screen.getByLabelText(/Inventory reservation hold/i), {
      target: { value: "20" },
    });

    // Tab switch while dirty opens confirmation dialog.
    fireEvent.click(screen.getByRole("tab", { name: /Tax rules/i }));
    const confirmDialog = await screen.findByRole("dialog");
    expect(
      within(confirmDialog).getByText("Discard unsaved settings changes?"),
    ).toBeInTheDocument();
    fireEvent.click(within(confirmDialog).getByRole("button", { name: "Cancel" }));

    fireEvent.click(screen.getByRole("button", { name: /Save store settings/i }));
    expect(await screen.findByText("Store settings saved.")).toBeInTheDocument();
    expect(await screen.findByText("v4")).toBeInTheDocument();
  });

  it("handles 412 precondition conflict and reloads latest settings", async () => {
    let fetchCount = 0;
    const requestMock = vi.fn(async (path: string, opts?: { method?: string }) => {
      if (path === "/merchant/settings" && opts?.method === "GET") {
        fetchCount += 1;
        return makeSettings({
          version: fetchCount === 1 ? 3 : 5,
          supportPhone: fetchCount === 1 ? "+91 22 4000 1000" : "+91 22 5000 5000",
        });
      }
      if (path === "/merchant/settings" && opts?.method === "PATCH") {
        throw new MerchantApiError({
          kind: "PRECONDITION_FAILED",
          status: 412,
          code: "PRECONDITION_FAILED",
          title: "Precondition failed",
          detail: "Tenant settings ETag mismatch; reload and retry.",
        });
      }
      throw new Error(`Unexpected request: ${opts?.method} ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderSettings(apiClient);

    const phoneInput = await screen.findByLabelText(/Support phone/i, undefined, { timeout: 5000 });
    fireEvent.change(phoneInput, { target: { value: "+91 22 4111 0000" } });
    fireEvent.click(screen.getByRole("button", { name: /Save store settings/i }));

    expect(await screen.findByText("Newer settings version available")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /Reload latest/i }));
    await waitFor(() => {
      expect(screen.getByLabelText(/Support phone/i)).toHaveValue("+91 22 5000 5000");
    });
    expect(screen.getByText("v5")).toBeInTheDocument();
  });

  it("offers GSTIN state-prefix sync helper and blocks mismatched saves", async () => {
    const requestMock = vi.fn(async (path: string, opts?: { method?: string; body?: unknown }) => {
      if (path === "/merchant/settings" && opts?.method === "GET") {
        return makeSettings();
      }
      if (path === "/merchant/settings" && opts?.method === "PATCH") {
        expect(opts.body).toEqual({ gstin: VALID_KA_GSTIN, registeredStateCode: "29" });
        return makeSettings({ gstin: VALID_KA_GSTIN, registeredStateCode: "29", version: 4 });
      }
      throw new Error(`Unexpected request: ${opts?.method} ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderSettings(apiClient);

    const gstinInput = await screen.findByLabelText(/^GSTIN/i, undefined, { timeout: 5000 });
    fireEvent.change(gstinInput, { target: { value: VALID_KA_GSTIN } });
    fireEvent.click(screen.getByRole("button", { name: /Save GST settings/i }));
    expect(await screen.findByText(/does not match GSTIN state prefix '29'/i)).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Match state to GSTIN prefix \(29\)/i }));
    fireEvent.click(screen.getByRole("button", { name: /Save GST settings/i }));
    expect(await screen.findByText("GST & tax registration settings saved.")).toBeInTheDocument();
  });

  it("renders read-only masked GST view for STORE_SETTINGS_MANAGE-only role", async () => {
    const requestMock = vi.fn(async (path: string, opts?: { method?: string }) => {
      if (path === "/merchant/settings" && opts?.method === "GET") {
        return makeSettings();
      }
      throw new Error(`Unexpected request: ${opts?.method} ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [STORE_ONLY_WORKSPACE] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderSettings(apiClient);

    expect(
      await screen.findByText("Read-only GST view", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Save GST settings/i })).not.toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: /Tax rules/i })).not.toBeInTheDocument();
  });

  it("makes zero settings or tax-rule API calls for THEME_PUBLISH-only role", async () => {
    const requestMock = vi.fn(async (path: string) => {
      throw new Error(`Should not fetch: ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [THEME_ONLY_WORKSPACE] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderSettings(apiClient);

    expect(
      await screen.findByText(
        "Store and tax configuration require additional permissions",
        undefined,
        { timeout: 5000 },
      ),
    ).toBeInTheDocument();
    expect(requestMock).not.toHaveBeenCalled();
  });

  it("opens Tax rules directly for TAX_MANAGE-only role, creates rule, shows 409 overlap, locks active effective terms, and archives", async () => {
    const effectiveRule = makeTaxRule({ id: "rule-eff", effectiveFrom: "2025-01-01T00:00:00Z" });
    const archivedRule = makeTaxRule({
      id: "rule-arch",
      status: "ARCHIVED",
      gstRateBps: 1200,
      hsnCode: "6203",
    });
    let failOverlapOnce = true;
    const requestMock = vi.fn(
      async (path: string, opts?: { method?: string; body?: unknown; ifMatchVersion?: number }) => {
        if (path.startsWith("/merchant/tax-rules?") && opts?.method === "GET") {
          return {
            items: [effectiveRule, archivedRule],
            hasMore: false,
          } satisfies TaxRulePageResponse;
        }
        if (path === "/merchant/tax-rules" && opts?.method === "POST") {
          if (failOverlapOnce) {
            failOverlapOnce = false;
            throw new MerchantApiError({
              kind: "CONFLICT",
              status: 409,
              code: "CONFLICT",
              title: "Overlap conflict",
              detail:
                "Active tax rule overlaps an existing active rule for the same taxClass, HSN, price band, and effective period.",
            });
          }
          expect(opts.body).toMatchObject({
            taxClass: "REDUCED",
            hsnCode: "610910",
            minUnitPricePaise: 149950,
            gstRateBps: 1250,
            status: "ACTIVE",
          });
          return makeTaxRule({
            id: "rule-new",
            taxClass: "REDUCED",
            hsnCode: "610910",
            minUnitPricePaise: 149950,
            gstRateBps: 1250,
          });
        }
        if (path === "/merchant/tax-rules/rule-eff" && opts?.method === "PATCH") {
          expect(opts.ifMatchVersion).toBe(2);
          expect(opts.body).toEqual({ status: "ARCHIVED" });
          return { ...effectiveRule, status: "ARCHIVED", version: 3 };
        }
        throw new Error(`Unexpected request: ${opts?.method} ${path}`);
      },
    );

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [TAX_ONLY_WORKSPACE] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderSettings(apiClient);

    expect(await screen.findByText("HSN 6109", undefined, { timeout: 5000 })).toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: /Store & GST/i })).not.toBeInTheDocument();

    // Open already-effective ACTIVE rule -> terms locked.
    const editButtons = screen.getAllByRole("button", { name: "Edit" });
    fireEvent.click(editButtons[0]!);
    const editDialog = await screen.findByRole("dialog");
    expect(within(editDialog).getByText("Already-effective rule terms locked")).toBeInTheDocument();
    expect(within(editDialog).getByLabelText(/GST rate/i)).toBeDisabled();
    fireEvent.click(within(editDialog).getByRole("button", { name: "Cancel" }));

    // Open ARCHIVED rule -> read-only.
    fireEvent.click(screen.getByRole("button", { name: "View" }));
    const viewDialog = await screen.findByRole("dialog");
    expect(within(viewDialog).getByText("Immutable historical record")).toBeInTheDocument();
    expect(
      within(viewDialog).queryByRole("button", { name: /Save changes/i }),
    ).not.toBeInTheDocument();
    fireEvent.click(within(viewDialog).getByRole("button", { name: "Close" }));

    // Create rule -> 409 overlap -> retry succeeds.
    fireEvent.click(screen.getByRole("button", { name: /New tax rule/i }));
    const createDialog = await screen.findByRole("dialog");
    fireEvent.change(within(createDialog).getByLabelText(/Tax class/i), {
      target: { value: "REDUCED" },
    });
    fireEvent.change(within(createDialog).getByLabelText(/HSN code/i), {
      target: { value: "610910" },
    });
    fireEvent.change(within(createDialog).getByLabelText(/Minimum unit price/i), {
      target: { value: "1499.50" },
    });
    fireEvent.change(within(createDialog).getByLabelText(/GST rate/i), {
      target: { value: "12.5" },
    });
    fireEvent.click(within(createDialog).getByRole("button", { name: "Create tax rule" }));
    expect(
      await within(createDialog).findByText(/overlaps an existing active rule/i),
    ).toBeInTheDocument();

    fireEvent.click(within(createDialog).getByRole("button", { name: "Create tax rule" }));
    expect(await screen.findByText("Tax rule created")).toBeInTheDocument();

    // Archive rule via ConfirmDialog.
    fireEvent.click(screen.getByRole("button", { name: "Archive" }));
    const archiveDialog = await screen.findByRole("dialog");
    fireEvent.click(within(archiveDialog).getByRole("button", { name: "Archive rule" }));
    expect(await screen.findByText("Tax rule archived")).toBeInTheDocument();
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });
});
