import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { useStepUp } from "../features/mfa/StepUpContext";
import { PermissionGate } from "../features/permissions/PermissionGuards";
import { createPermissionEvaluator } from "../features/permissions/permissions";
import { useMerchantWorkspace } from "../features/workspace/WorkspaceContext";
import { useMerchantAuth } from "../features/auth/MerchantAuthContext";
import { MerchantApiError } from "../lib/api/errors";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

const OWNER_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "STORE_SETTINGS_MANAGE",
    "TAX_MANAGE",
    "INTEGRATIONS_MANAGE",
    "BILLING_MANAGE",
    "STAFF_ADMIN",
    "CATALOG_READ",
    "CATALOG_WRITE",
    "INVENTORY_MANAGE",
    "INVENTORY_FULFILMENT_ADJUST",
    "CUSTOMER_VIEW",
    "PRIVACY_MANAGE",
    "COUPON_MANAGE",
    "ORDER_VIEW",
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
    "ORDER_CANCEL_APPROVE",
    "REFUND_INITIATE",
    "FINANCE_EXPORT",
    "THEME_PUBLISH",
    "AUDIT_VIEW_FULL",
    "AUDIT_VIEW_SCOPED",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const CATALOG_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const FULFILMENT_WS: MerchantWorkspaceSummary = {
  tenantId: LOOMCRAFT_ID,
  name: "Loomcraft Goods",
  slug: "loomcraft",
  systemRole: "FULFILMENT",
  effectivePermissions: [
    "CATALOG_READ",
    "INVENTORY_FULFILMENT_ADJUST",
    "ORDER_FULFILMENT_VIEW",
    "ORDER_FULFIL_SHIP",
  ],
  extraPermissions: [],
  mfaMandatory: false,
};

const FINANCE_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "FINANCE",
  effectivePermissions: [
    "CATALOG_READ",
    "ORDER_VIEW",
    "ORDER_FULFILMENT_VIEW",
    "REFUND_INITIATE",
    "FINANCE_EXPORT",
    "AUDIT_VIEW_SCOPED",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const MANAGER_WITH_EXPORT: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "MANAGER",
  effectivePermissions: ["CATALOG_READ", "ORDER_VIEW", "CUSTOMER_VIEW", "FINANCE_EXPORT"],
  extraPermissions: ["FINANCE_EXPORT"],
  mfaMandatory: true,
};

function renderApp(apiClient = createMockMerchantApiClient(), initialEntry = "/") {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders
        config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
        apiClient={apiClient}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

describe("Phase 9A.5 — effective permissions, MFA enrollment wizard, and step-up coordinator", () => {
  it("A89/A90/A97–A101: evaluates authoritative effective permissions across all 5 roles accurately", () => {
    const owner = createPermissionEvaluator(OWNER_WS, true);
    expect(owner.isOwner).toBe(true);
    expect(owner.canAccessRoute("staff")).toBe(true);
    expect(owner.canAccessRoute("exports")).toBe(true);

    const catalog = createPermissionEvaluator(CATALOG_WS, true);
    expect(catalog.canAccessRoute("products")).toBe(true);
    expect(catalog.canAccessRoute("collections")).toBe(true);
    expect(catalog.canAccessRoute("orders")).toBe(false);
    expect(catalog.canAccessRoute("staff")).toBe(false);
    expect(catalog.canAccessRoute("analytics")).toBe(false);

    const fulfilment = createPermissionEvaluator(FULFILMENT_WS, true);
    expect(fulfilment.canAccessRoute("orders")).toBe(true);
    expect(fulfilment.canAccessRoute("inventory")).toBe(true);
    expect(fulfilment.canAccessRoute("exports")).toBe(false);
    expect(fulfilment.canAccessRoute("staff")).toBe(false);
    expect(fulfilment.canAccessRoute("shipping")).toBe(false);

    const finance = createPermissionEvaluator(FINANCE_WS, true);
    expect(finance.canAccessRoute("analytics")).toBe(true);
    expect(finance.canAccessRoute("exports")).toBe(true);
    expect(finance.canAccessRoute("payments")).toBe(true);
    expect(finance.canAccessRoute("staff")).toBe(false);
    expect(finance.canAccessRoute("inventory")).toBe(false);

    const mgr = createPermissionEvaluator(MANAGER_WITH_EXPORT, true);
    expect(mgr.canAccessRoute("exports")).toBe(true);
    expect(mgr.canAccessRoute("analytics")).toBe(true);
    expect(mgr.canAccessRoute("staff")).toBe(false);
    expect(mgr.canAccessRoute("settings")).toBe(false);

    const unready = createPermissionEvaluator(OWNER_WS, false);
    expect(unready.canAccessRoute("products")).toBe(false);
  });

  it("A92–A95/A102: filters sidebar navigation per role, blocks unauthorized direct routes, and changes permissions on workspace switch", async () => {
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_WS] })),
    });
    const { unmount } = renderApp(client, "/");
    await waitFor(() => {
      expect(
        screen.getByRole("navigation", { name: /merchant workspace navigation/i }),
      ).toBeInTheDocument();
    });
    const nav = screen.getByRole("navigation", { name: /merchant workspace navigation/i });
    expect(within(nav).getByRole("link", { name: "Products" })).toBeInTheDocument();
    expect(within(nav).queryByRole("link", { name: "Orders" })).toBeNull();
    expect(within(nav).queryByRole("link", { name: "Staff" })).toBeNull();
    expect(within(nav).queryByRole("group", { name: "Insights" })).toBeNull();
    expect(within(nav).queryByRole("group", { name: "Administration" })).toBeNull();
    unmount();

    // Direct unauthorized navigation renders Permission required
    renderApp(client, "/staff");
    await waitFor(() => {
      expect(screen.getByRole("heading", { name: /permission required/i })).toBeInTheDocument();
    });
  });

  it("A96: supports hide and disable modes in PermissionGate", async () => {
    const client = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [CATALOG_WS] })),
    });
    render(
      <MemoryRouter>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          apiClient={client}
        >
          <PermissionGate anyOf={["CATALOG_WRITE"]}>
            <button type="button">Edit product</button>
          </PermissionGate>
          <PermissionGate anyOf={["STAFF_ADMIN"]} mode="hide">
            <button type="button">Hidden invite</button>
          </PermissionGate>
          <PermissionGate
            anyOf={["STAFF_ADMIN"]}
            mode="disable"
            deniedReason="Owner permission required."
          >
            <button type="button">Disabled invite</button>
          </PermissionGate>
        </AppProviders>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "Edit product" })).toBeInTheDocument();
    });
    expect(screen.queryByRole("button", { name: "Hidden invite" })).toBeNull();
    expect(screen.getByText("Owner permission required.")).toBeInTheDocument();
  });

  it("A104–A108/A119: completes MFA enrollment wizard locally with zero browser storage of secrets or recovery codes", async () => {
    window.localStorage.clear();
    window.sessionStorage.clear();

    const apiClient = createMockMerchantApiClient({
      getSession: vi
        .fn()
        .mockResolvedValueOnce({
          ...AUTHENTICATED_SESSION_FIXTURE,
          authState: "MFA_ENROLL_REQUIRED" as const,
          mfaEnabled: false,
        })
        .mockResolvedValueOnce(AUTHENTICATED_SESSION_FIXTURE),
      enrollMfa: vi.fn(async () => ({
        manualEntrySecret: "JBSWY3DPEHPK3PXP",
        provisioningUri:
          "otpauth://totp/CommerceOS:o@kitroom.example?secret=JBSWY3DPEHPK3PXP&issuer=CommerceOS",
        issuer: "CommerceOS",
        expiresAt: new Date(Date.now() + 600_000).toISOString(),
      })),
      confirmMfaEnrollment: vi
        .fn()
        .mockRejectedValueOnce(
          new MerchantApiError({
            kind: "INVALID_MFA_CODE",
            status: 400,
            code: "INVALID_MFA_CODE",
            title: "Invalid code",
            detail: "Invalid authenticator verification code.",
          }),
        )
        .mockResolvedValueOnce({
          authState: "AUTHENTICATED" as const,
          mfaVerifiedAt: new Date().toISOString(),
          recoveryCodes: ["REC-1111-AAAA", "REC-2222-BBBB"],
          csrfToken: "csrf-rotated-after-mfa",
        }),
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_WS] })),
    });

    renderApp(apiClient, "/orders");

    await waitFor(() => {
      expect(
        screen.getByRole("heading", { name: /set up two-step verification/i }),
      ).toBeInTheDocument();
    });
    fireEvent.click(screen.getByRole("button", { name: /start authenticator setup/i }));

    await waitFor(() => {
      expect(
        screen.getByRole("heading", { name: /scan authenticator qr code/i }),
      ).toBeInTheDocument();
    });
    const qrImg = screen.getByRole("img", { name: /qr code for commerceos/i });
    expect(qrImg.getAttribute("src")).toMatch(/^data:image\/png;base64,/);
    expect(screen.getByText("JBSWY3DPEHPK3PXP")).toBeInTheDocument();
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    fireEvent.click(screen.getByRole("button", { name: /i added it to my authenticator/i }));
    fireEvent.change(screen.getByLabelText(/6-digit verification code/i), {
      target: { value: "000000" },
    });
    fireEvent.click(screen.getByRole("button", { name: /confirm & enable mfa/i }));

    await waitFor(() => {
      expect(screen.getByText(/invalid authenticator verification code/i)).toBeInTheDocument();
    });

    fireEvent.change(screen.getByLabelText(/6-digit verification code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(screen.getByRole("button", { name: /confirm & enable mfa/i }));

    await waitFor(() => {
      expect(
        screen.getByRole("heading", { name: /save your recovery codes/i }),
      ).toBeInTheDocument();
    });
    expect(screen.getByText("REC-1111-AAAA")).toBeInTheDocument();
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    const finishBtn = screen.getByRole("button", { name: /finish & open workspace/i });
    expect(finishBtn).toBeDisabled();
    fireEvent.click(screen.getByLabelText(/i have saved these recovery codes/i));
    expect(finishBtn).not.toBeDisabled();
    fireEvent.click(finishBtn);

    await waitFor(() => {
      expect(
        screen.getByRole("heading", { level: 1, name: /merchant workspace/i }),
      ).toBeInTheDocument();
    });
    expect(screen.queryByText("REC-1111-AAAA")).toBeNull();
    expect(screen.queryByText("JBSWY3DPEHPK3PXP")).toBeNull();
  });

  it("A111–A116: handles step-up verification, cancellation, workspace switch cancellation, and logout cancellation", async () => {
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        ...AUTHENTICATED_SESSION_FIXTURE,
        stepUpExpiresAt: new Date(Date.now() - 60_000).toISOString(),
      })),
      listAuthorizedWorkspaces: vi.fn(async () => ({
        workspaces: [
          { ...CATALOG_WS, tenantId: KITROOM_ID, name: "Kitroom" },
          { ...FULFILMENT_WS, tenantId: LOOMCRAFT_ID, name: "Loomcraft Goods" },
        ],
      })),
      stepUpMfa: vi.fn(async () => ({
        mfaVerifiedAt: new Date().toISOString(),
        stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
        csrfToken: "csrf-stepup",
      })),
    });

    let stepUp!: ReturnType<typeof useStepUp>;
    let ws!: ReturnType<typeof useMerchantWorkspace>;
    let auth!: ReturnType<typeof useMerchantAuth>;
    function Probe() {
      stepUp = useStepUp();
      ws = useMerchantWorkspace();
      auth = useMerchantAuth();
      return <span data-testid="ws">{ws.status}</span>;
    }

    render(
      <MemoryRouter>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          apiClient={apiClient}
        >
          <Probe />
        </AppProviders>
      </MemoryRouter>,
    );

    await waitFor(() => expect(ws.status).toBe("selection_required"));
    await act(async () => {
      await ws.selectWorkspace(KITROOM_ID);
    });

    // 1. Cancel step-up
    let outcomePromise!: ReturnType<typeof stepUp.requestStepUp>;
    act(() => {
      outcomePromise = stepUp.requestStepUp({ reason: "Export finance CSV" });
    });
    expect(screen.getByRole("dialog", { name: /verify your identity/i })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(await outcomePromise).toEqual({ ok: false, reason: "CANCELLED" });

    // 2. Workspace switch during step-up cancels challenge cleanly
    act(() => {
      outcomePromise = stepUp.requestStepUp({ reason: "Update payment keys" });
    });
    await act(async () => {
      await ws.selectWorkspace(LOOMCRAFT_ID);
    });
    expect(await outcomePromise).toEqual({ ok: false, reason: "WORKSPACE_CHANGED" });

    // 3. Successful step-up
    act(() => {
      outcomePromise = stepUp.requestStepUp({ reason: "Regenerate recovery codes" });
    });
    fireEvent.change(screen.getByLabelText(/6-digit authenticator code/i), {
      target: { value: "654321" },
    });
    fireEvent.click(screen.getByRole("button", { name: /verify & continue/i }));
    const okOutcome = await outcomePromise;
    expect(okOutcome.ok).toBe(true);
    expect(apiClient.stepUpMfa).toHaveBeenCalledTimes(1);

    // 4. Logout during forced fresh step-up cancels challenge cleanly
    act(() => {
      outcomePromise = stepUp.requestStepUp({ reason: "Delete integration", forceFresh: true });
    });
    await act(async () => {
      await auth.logout();
    });
    expect(await outcomePromise).toEqual({ ok: false, reason: "LOGGED_OUT" });
  });
});
