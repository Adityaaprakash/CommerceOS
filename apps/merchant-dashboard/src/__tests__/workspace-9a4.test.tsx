import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, useLocation } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type { MerchantWorkspaceSummary, WorkspaceListResponse } from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { WorkspaceSwitcher } from "../components/navigation/WorkspaceSwitcher";
import { useMerchantAuth } from "../features/auth/MerchantAuthContext";
import { useMerchantWorkspace } from "../features/workspace/WorkspaceContext";
import {
  resolveSafeWorkspaceRoute,
  validateRememberedTenantId,
} from "../features/workspace/workspace-routing";
import { MerchantApiError } from "../lib/api/errors";
import { createMerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { isTenantScopedQueryKey, merchantQueryKeys } from "../lib/query/query-keys";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

const KITROOM_ID = "11111111-1111-4111-8111-111111111111";
const LOOMCRAFT_ID = "22222222-2222-4222-8222-222222222222";

const KITROOM_WS: MerchantWorkspaceSummary = {
  tenantId: KITROOM_ID,
  name: "Kitroom",
  slug: "kitroom",
  systemRole: "CATALOG",
  effectivePermissions: ["CATALOG_READ", "CATALOG_WRITE"],
  extraPermissions: [],
  mfaMandatory: false,
};

const LOOMCRAFT_WS: MerchantWorkspaceSummary = {
  tenantId: LOOMCRAFT_ID,
  name: "Loomcraft Goods",
  slug: "loomcraft",
  systemRole: "MANAGER",
  effectivePermissions: ["CATALOG_READ", "ORDER_VIEW"],
  extraPermissions: [],
  mfaMandatory: false,
};

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function renderWithProviders(
  apiClient = createMockMerchantApiClient(),
  initialEntry = "/",
  queryClient = createMerchantQueryClient(),
) {
  const view = render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders
        config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
        queryClient={queryClient}
        apiClient={apiClient}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
  return { ...view, queryClient };
}

describe("Phase 9A.4 — multi-tenant workspace switching, header control, and cache isolation", () => {
  it("A68/A82: validates remembered tenant IDs against live memberships and resets resource detail routes", () => {
    expect(validateRememberedTenantId(KITROOM_ID, [KITROOM_WS, LOOMCRAFT_WS])).toBe(KITROOM_ID);
    expect(
      validateRememberedTenantId("99999999-9999-4999-8999-999999999999", [KITROOM_WS]),
    ).toBeNull();
    expect(validateRememberedTenantId("   ", [KITROOM_WS])).toBeNull();

    expect(resolveSafeWorkspaceRoute("/orders/ord-123")).toBe("/orders");
    expect(resolveSafeWorkspaceRoute("/products/prod-99", "?cursor=abc&status=DRAFT")).toBe(
      "/products",
    );
    expect(resolveSafeWorkspaceRoute("/orders", "?cursor=old-cursor&status=PAID")).toBe(
      "/orders?status=PAID",
    );
    expect(resolveSafeWorkspaceRoute("/settings")).toBe("/settings");
  });

  it("A72/A73: injects X-Tenant-Id strictly from active workspace and rejects missing tenant on /merchant/**", async () => {
    let activeTenant: string | null = null;
    const seenHeaders: Array<{ url: string; tenant: string | null }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const hdrs = new Headers(init?.headers);
      seenHeaders.push({ url, tenant: hdrs.get("X-Tenant-Id") });
      return new Response(JSON.stringify({ items: [], workspaces: [] }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    });

    const client = createMerchantApiClient({
      baseUrl: "/api/v1",
      fetchImpl: fetchMock as unknown as typeof fetch,
      getActiveTenantId: () => activeTenant,
    });

    // Missing active tenant blocks /merchant/** before network call
    await expect(client.listMerchantProducts()).rejects.toMatchObject({
      kind: "TENANT_CONTEXT_INVALID",
      code: "TENANT_SELECTION_REQUIRED",
    });
    expect(fetchMock).not.toHaveBeenCalled();

    // /auth/workspaces remains tenant-independent even when activeTenant is set
    activeTenant = KITROOM_ID;
    await client.listAuthorizedWorkspaces();
    await client.listMerchantProducts({ limit: 5 });

    expect(seenHeaders).toEqual([
      { url: "/api/v1/auth/workspaces", tenant: null },
      { url: "/api/v1/merchant/products?limit=5", tenant: KITROOM_ID },
    ]);
  });

  it("A66/A69: auto-selects single workspace and blocks accounts with zero memberships", async () => {
    const singleClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [KITROOM_WS] })),
    });
    const { unmount } = renderWithProviders(singleClient, "/");
    await waitFor(() => {
      expect(
        screen.getByRole("heading", { level: 1, name: /merchant workspace/i }),
      ).toBeInTheDocument();
    });
    expect(screen.getByText("Kitroom")).toBeInTheDocument();
    unmount();

    const emptyClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [] })),
    });
    renderWithProviders(emptyClient, "/orders");
    await waitFor(() => {
      expect(
        screen.getByRole("heading", { level: 1, name: /no workspace access/i }),
      ).toBeInTheDocument();
    });
    expect(screen.queryByRole("heading", { name: "Orders" })).toBeNull();
  });

  it("A67/A70/A71/A88: requires explicit selection for multi-tenant accounts and supports keyboard WorkspaceSwitcher without UUID labels", async () => {
    const multiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] })),
    });
    const { unmount } = renderWithProviders(multiClient, "/");

    await waitFor(() => {
      expect(
        screen.getByRole("heading", { level: 1, name: /select a workspace/i }),
      ).toBeInTheDocument();
    });
    expect(screen.queryByText(KITROOM_ID)).toBeNull();
    expect(screen.queryByText(LOOMCRAFT_ID)).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: /kitroom/i }));
    await waitFor(() => {
      expect(
        screen.getByRole("heading", { level: 1, name: /merchant workspace/i }),
      ).toBeInTheDocument();
    });
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
    unmount();

    // Direct standalone keyboard test for WorkspaceSwitcher
    const onSelect = vi.fn();
    const longWs: MerchantWorkspaceSummary = {
      ...LOOMCRAFT_WS,
      name: "Very Long Multi-Tenant Merchant Workspace Display Name",
    };
    render(
      <WorkspaceSwitcher
        workspaces={[KITROOM_WS, longWs]}
        activeWorkspace={KITROOM_WS}
        onSelectWorkspace={onSelect}
      />,
    );
    const trigger = screen.getByRole("button", { name: /switch workspace \(current: kitroom\)/i });
    trigger.focus();
    fireEvent.click(trigger);
    const menu = screen.getByRole("menu", { name: /authorized workspaces/i });
    expect(within(menu).queryByText(LOOMCRAFT_ID)).toBeNull();
    fireEvent.keyDown(document, { key: "ArrowDown" });
    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("menu")).toBeNull();
    expect(document.activeElement).toBe(trigger);

    fireEvent.click(trigger);
    fireEvent.click(screen.getByRole("menuitemradio", { name: /very long multi-tenant/i }));
    expect(onSelect).toHaveBeenCalledWith(LOOMCRAFT_ID);
  });

  it("A74–A78/A83/A85: partitions query keys, purges previous-tenant cache, fences rapid A->B->A and late mutation scopes", async () => {
    expect(isTenantScopedQueryKey(merchantQueryKeys.tenant(KITROOM_ID).products())).toBe(true);
    expect(isTenantScopedQueryKey(merchantQueryKeys.auth.session())).toBe(false);

    const dSwitchB = deferred<WorkspaceListResponse>();
    const dSwitchA = deferred<WorkspaceListResponse>();
    const listWorkspaces = vi
      .fn()
      .mockResolvedValueOnce({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] })
      .mockImplementationOnce(() => dSwitchB.promise)
      .mockImplementationOnce(() => dSwitchA.promise);

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
      listAuthorizedWorkspaces: listWorkspaces,
    });
    const queryClient = createMerchantQueryClient();
    queryClient.setQueryData(merchantQueryKeys.tenant(KITROOM_ID).products(), [
      { name: "Kitroom Jersey" },
    ]);
    queryClient.setQueryData(merchantQueryKeys.auth.session(), { ok: true });

    let probeApi!: ReturnType<typeof useMerchantWorkspace>;
    let probePath = "";
    function Probe() {
      probeApi = useMerchantWorkspace();
      probePath = useLocation().pathname;
      return <div data-testid="ws-status">{probeApi.status}</div>;
    }

    render(
      <MemoryRouter initialEntries={["/orders/ord-123"]}>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          queryClient={queryClient}
          apiClient={apiClient}
        >
          <Probe />
        </AppProviders>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(probeApi.status).toBe("selection_required");
    });

    // Capture stale scope before switching
    const staleScope = probeApi.captureRequestScope();
    const endMut = probeApi.beginPendingMutation(KITROOM_ID);

    // Start switch to Loomcraft (slow), then immediately switch back to Kitroom (faster)
    let pB!: Promise<unknown>;
    let pA!: Promise<unknown>;
    await act(async () => {
      pB = probeApi.selectWorkspace(LOOMCRAFT_ID);
      pA = probeApi.selectWorkspace(KITROOM_ID);
    });

    // Tenant cache cleared immediately; auth query preserved
    expect(
      queryClient.getQueryData(merchantQueryKeys.tenant(KITROOM_ID).products()),
    ).toBeUndefined();
    expect(queryClient.getQueryData(merchantQueryKeys.auth.session())).toEqual({ ok: true });
    expect(probeApi.isScopeCurrent(staleScope)).toBe(false);

    // Resolve faster A first, then late B -> late B MUST be ignored!
    await act(async () => {
      dSwitchA.resolve({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] });
      dSwitchB.resolve({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] });
      await Promise.all([pA, pB]);
    });

    expect(probeApi.activeTenantId).toBe(KITROOM_ID);
    expect(probeApi.status).toBe("ready");
    expect(probePath).toBe("/orders");
    endMut();
  });

  it("A79/A81/A84: handles logout during switch, revoked membership, and failed-switch recovery safely", async () => {
    const slowSwitch = deferred<WorkspaceListResponse>();
    const listWorkspaces = vi
      .fn()
      .mockResolvedValueOnce({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] })
      .mockResolvedValueOnce({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] })
      .mockImplementationOnce(() => slowSwitch.promise);

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: listWorkspaces,
    });

    let ws!: ReturnType<typeof useMerchantWorkspace>;
    let auth!: ReturnType<typeof useMerchantAuth>;
    function Probe() {
      ws = useMerchantWorkspace();
      auth = useMerchantAuth();
      return (
        <div>
          <span data-testid="ws">{ws.status}</span>
          <span data-testid="auth">{auth.status}</span>
        </div>
      );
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
    expect(ws.status).toBe("ready");

    // Start slow switch, then logout -> late switch MUST NOT restore workspace
    let pendingSwitch!: Promise<unknown>;
    await act(async () => {
      pendingSwitch = ws.selectWorkspace(LOOMCRAFT_ID);
      await auth.logout();
      slowSwitch.resolve({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] });
      await pendingSwitch;
    });
    expect(auth.status).toBe("anonymous");
    expect(ws.activeTenantId).toBeNull();

    // Failed discovery -> unavailable state (never falls back to another tenant)
    const failingClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => {
        throw new MerchantApiError({
          kind: "SERVICE_UNAVAILABLE",
          status: 503,
          code: "AUTH_INFRASTRUCTURE_UNAVAILABLE",
          title: "Unavailable",
          detail: "Workspace directory temporarily unavailable.",
        });
      }),
    });
    renderWithProviders(failingClient, "/orders");
    await waitFor(() => {
      expect(
        screen.getByRole("heading", { level: 1, name: /workspaces unavailable/i }),
      ).toBeInTheDocument();
    });
  });

  it("A81: transitions to access_revoked when target membership disappears during switch", async () => {
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi
        .fn()
        .mockResolvedValueOnce({ workspaces: [KITROOM_WS, LOOMCRAFT_WS] })
        .mockResolvedValueOnce({ workspaces: [KITROOM_WS] }),
    });

    let ws!: ReturnType<typeof useMerchantWorkspace>;
    function Probe() {
      ws = useMerchantWorkspace();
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
    let result!: Awaited<ReturnType<typeof ws.selectWorkspace>>;
    await act(async () => {
      result = await ws.selectWorkspace(LOOMCRAFT_ID);
    });
    expect(result.ok).toBe(false);
    expect(result.reason).toBe("REVOKED");
    expect(ws.status).toBe("access_revoked");
    expect(ws.activeTenantId).toBeNull();
  });
});
