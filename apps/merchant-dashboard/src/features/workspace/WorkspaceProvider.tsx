import { type ReactNode, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { useLocation, useNavigate } from "react-router";
import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import { useMerchantRuntime } from "../../app/providers/MerchantRuntimeContext";
import { MERCHANT_PUBLIC_ROUTES } from "../../app/routing/routes";
import {
  getMerchantErrorMessage,
  isMerchantApiError,
  type MerchantApiError,
} from "../../lib/api/errors";
import { MERCHANT_TENANT_QUERY_PREFIX } from "../../lib/query/query-keys";
import { useMerchantAuth } from "../auth/MerchantAuthContext";
import { MerchantWorkspaceContext, type MerchantWorkspaceContextValue } from "./WorkspaceContext";
import { resolveSafeWorkspaceRoute } from "./workspace-routing";
import type {
  MerchantWorkspaceState,
  WorkspaceRequestScope,
  WorkspaceSwitchResult,
} from "./workspace-types";

const INITIAL_WORKSPACE_STATE: MerchantWorkspaceState = {
  status: "initializing",
  workspaces: [],
  activeWorkspace: null,
  activeTenantId: null,
  workspaceEpoch: 0,
  tenantStatusHint: null,
  switchError: null,
  accessError: null,
  isRefreshing: false,
  pendingMutationCount: 0,
};

function findAuthorizedWorkspace(
  workspaces: readonly MerchantWorkspaceSummary[],
  tenantId: string | null,
): MerchantWorkspaceSummary | null {
  if (!tenantId) {
    return null;
  }
  return workspaces.find((ws) => ws.tenantId === tenantId) ?? null;
}

export function WorkspaceProvider({ children }: { readonly children: ReactNode }) {
  const { apiClient, setActiveTenantId, subscribeApiError } = useMerchantRuntime();
  const { status: authStatus, authEpoch, getCurrentAuthEpoch, refreshSession } = useMerchantAuth();
  const queryClient = useQueryClient();
  const location = useLocation();
  const navigate = useNavigate();

  const [state, setState] = useState<MerchantWorkspaceState>(INITIAL_WORKSPACE_STATE);
  const workspaceEpochRef = useRef(0);
  const activeTenantIdRef = useRef<string | null>(null);
  const pendingMutationsRef = useRef<Map<number, number>>(new Map());
  const discoverInFlightRef = useRef<Promise<void> | null>(null);

  const commitActiveTenant = useCallback(
    (tenantId: string | null) => {
      activeTenantIdRef.current = tenantId;
      setActiveTenantId(tenantId);
    },
    [setActiveTenantId],
  );

  const purgeTenantCaches = useCallback(async () => {
    await queryClient.cancelQueries({ queryKey: MERCHANT_TENANT_QUERY_PREFIX });
    queryClient.removeQueries({ queryKey: MERCHANT_TENANT_QUERY_PREFIX });
    queryClient.getMutationCache().clear();
  }, [queryClient]);

  const resetForUnauthenticated = useCallback(() => {
    workspaceEpochRef.current += 1;
    pendingMutationsRef.current.clear();
    commitActiveTenant(null);
    void purgeTenantCaches();
    setState({
      ...INITIAL_WORKSPACE_STATE,
      status: "initializing",
      workspaceEpoch: workspaceEpochRef.current,
    });
  }, [commitActiveTenant, purgeTenantCaches]);

  const handleDiscoveryError = useCallback(
    (error: unknown, capturedAuthEpoch: number, capturedWsEpoch: number) => {
      if (
        capturedAuthEpoch !== getCurrentAuthEpoch() ||
        capturedWsEpoch !== workspaceEpochRef.current
      ) {
        return;
      }
      if (isMerchantApiError(error) && error.kind === "ABORTED") {
        return;
      }
      if (
        isMerchantApiError(error) &&
        (error.kind === "UNAUTHENTICATED" ||
          error.kind === "MFA_ENROLL_REQUIRED" ||
          error.kind === "MFA_VERIFICATION_REQUIRED")
      ) {
        void refreshSession();
        return;
      }
      commitActiveTenant(null);
      setState((prev) => ({
        ...prev,
        status: "unavailable",
        activeWorkspace: null,
        activeTenantId: null,
        accessError: isMerchantApiError(error) ? error : null,
        switchError: getMerchantErrorMessage(error),
        isRefreshing: false,
      }));
    },
    [commitActiveTenant, getCurrentAuthEpoch, refreshSession],
  );

  const runInitialDiscovery = useCallback(async () => {
    if (discoverInFlightRef.current) {
      return discoverInFlightRef.current;
    }

    const capturedAuthEpoch = getCurrentAuthEpoch();
    const capturedWsEpoch = workspaceEpochRef.current + 1;
    workspaceEpochRef.current = capturedWsEpoch;

    setState((prev) => ({
      ...prev,
      status: "initializing",
      workspaceEpoch: capturedWsEpoch,
      accessError: null,
      switchError: null,
      isRefreshing: true,
    }));

    const promise = (async () => {
      try {
        const res = await apiClient.listAuthorizedWorkspaces();
        if (
          capturedAuthEpoch !== getCurrentAuthEpoch() ||
          capturedWsEpoch !== workspaceEpochRef.current
        ) {
          return;
        }
        const list = res.workspaces ?? [];
        if (list.length === 0) {
          commitActiveTenant(null);
          await purgeTenantCaches();
          if (
            capturedAuthEpoch !== getCurrentAuthEpoch() ||
            capturedWsEpoch !== workspaceEpochRef.current
          ) {
            return;
          }
          setState({
            ...INITIAL_WORKSPACE_STATE,
            status: "no_accessible_workspaces",
            workspaces: [],
            workspaceEpoch: capturedWsEpoch,
          });
          return;
        }

        if (list.length === 1) {
          const single = list[0]!;
          const tenantId = single.tenantId ?? null;
          if (!tenantId) {
            commitActiveTenant(null);
            setState({
              ...INITIAL_WORKSPACE_STATE,
              status: "no_accessible_workspaces",
              workspaces: [],
              workspaceEpoch: capturedWsEpoch,
            });
            return;
          }
          commitActiveTenant(tenantId);
          setState({
            ...INITIAL_WORKSPACE_STATE,
            status: "ready",
            workspaces: list,
            activeWorkspace: single,
            activeTenantId: tenantId,
            workspaceEpoch: capturedWsEpoch,
            tenantStatusHint: "ACTIVE",
          });
          return;
        }

        // Multiple workspaces: do not guess an arbitrary tenant
        const currentMatch = findAuthorizedWorkspace(list, activeTenantIdRef.current);
        if (currentMatch && currentMatch.tenantId) {
          commitActiveTenant(currentMatch.tenantId);
          setState({
            ...INITIAL_WORKSPACE_STATE,
            status: "ready",
            workspaces: list,
            activeWorkspace: currentMatch,
            activeTenantId: currentMatch.tenantId,
            workspaceEpoch: capturedWsEpoch,
            tenantStatusHint: "ACTIVE",
          });
          return;
        }

        commitActiveTenant(null);
        setState({
          ...INITIAL_WORKSPACE_STATE,
          status: "selection_required",
          workspaces: list,
          workspaceEpoch: capturedWsEpoch,
        });
      } catch (error) {
        handleDiscoveryError(error, capturedAuthEpoch, capturedWsEpoch);
      } finally {
        discoverInFlightRef.current = null;
      }
    })();

    discoverInFlightRef.current = promise;
    return promise;
  }, [apiClient, commitActiveTenant, getCurrentAuthEpoch, handleDiscoveryError, purgeTenantCaches]);

  // Synchronize workspace lifecycle with auth state
  useEffect(() => {
    if (authStatus === "authenticated") {
      void runInitialDiscovery();
      return;
    }
    resetForUnauthenticated();
  }, [authStatus, authEpoch, resetForUnauthenticated, runInitialDiscovery]);

  // Listen for runtime workspace/tenant errors (membership revoked or tenant suspended)
  useEffect(() => {
    return subscribeApiError((error, path) => {
      if (authStatus !== "authenticated") {
        return;
      }
      if (error.kind === "MEMBERSHIP_REQUIRED" && path.startsWith("/merchant/")) {
        const nextEpoch = workspaceEpochRef.current + 1;
        workspaceEpochRef.current = nextEpoch;
        commitActiveTenant(null);
        void purgeTenantCaches();
        setState((prev) => ({
          ...prev,
          status: "access_revoked",
          activeWorkspace: null,
          activeTenantId: null,
          workspaceEpoch: nextEpoch,
          accessError: error,
          switchError: "Your membership in the active workspace is no longer active.",
        }));
      } else if (error.kind === "TENANT_SUSPENDED" && path.startsWith("/merchant/")) {
        setState((prev) => ({
          ...prev,
          tenantStatusHint: "SUSPENDED",
          switchError: error.detail || "This workspace is currently suspended.",
        }));
      }
    });
  }, [authStatus, commitActiveTenant, purgeTenantCaches, subscribeApiError]);

  const selectWorkspace = useCallback<MerchantWorkspaceContextValue["selectWorkspace"]>(
    async (targetTenantId: string): Promise<WorkspaceSwitchResult> => {
      if (authStatus !== "authenticated") {
        return { ok: false, reason: "UNAUTHENTICATED" };
      }

      const trimmedId = targetTenantId.trim();
      const targetExistsLocally = state.workspaces.some((ws) => ws.tenantId === trimmedId);
      if (!trimmedId || !targetExistsLocally) {
        return { ok: false, reason: "NOT_AUTHORIZED" };
      }

      if (state.status === "ready" && activeTenantIdRef.current === trimmedId) {
        return { ok: true };
      }

      const capturedAuthEpoch = getCurrentAuthEpoch();
      const switchEpoch = workspaceEpochRef.current + 1;
      workspaceEpochRef.current = switchEpoch;
      const shouldSanitizeDuringSwitch =
        state.status === "access_revoked" ||
        (activeTenantIdRef.current !== null && activeTenantIdRef.current !== trimmedId);

      // Fence prior workspace immediately so zero old-tenant UI renders under the new selection,
      // and strip tenant-scoped route segments/params before the target tenant mounts on cross-tenant switches.
      commitActiveTenant(null);
      setState((prev) => ({
        ...prev,
        status: "switching",
        activeWorkspace: null,
        activeTenantId: null,
        workspaceEpoch: switchEpoch,
        switchError: null,
        accessError: null,
        tenantStatusHint: null,
      }));
      const safePathDuringSwitch = resolveSafeWorkspaceRoute(location.pathname, location.search);
      const currentFullDuringSwitch = `${location.pathname}${location.search}`;
      if (
        shouldSanitizeDuringSwitch &&
        !location.pathname.startsWith("/auth/") &&
        safePathDuringSwitch !== currentFullDuringSwitch
      ) {
        navigate(safePathDuringSwitch, { replace: true });
      }

      await purgeTenantCaches();
      if (
        capturedAuthEpoch !== getCurrentAuthEpoch() ||
        switchEpoch !== workspaceEpochRef.current
      ) {
        return { ok: false, reason: "STALE_SWITCH" };
      }

      try {
        const refreshed = await apiClient.listAuthorizedWorkspaces();
        if (
          capturedAuthEpoch !== getCurrentAuthEpoch() ||
          switchEpoch !== workspaceEpochRef.current
        ) {
          return { ok: false, reason: "STALE_SWITCH" };
        }

        const liveWorkspaces = refreshed.workspaces ?? [];
        const verifiedTarget = findAuthorizedWorkspace(liveWorkspaces, trimmedId);

        if (!verifiedTarget || !verifiedTarget.tenantId) {
          commitActiveTenant(null);
          setState({
            ...INITIAL_WORKSPACE_STATE,
            status: liveWorkspaces.length === 0 ? "no_accessible_workspaces" : "access_revoked",
            workspaces: liveWorkspaces,
            workspaceEpoch: switchEpoch,
            switchError: "Access to the requested workspace is no longer active.",
          });
          return { ok: false, reason: "REVOKED" };
        }

        commitActiveTenant(verifiedTarget.tenantId);
        setState({
          ...INITIAL_WORKSPACE_STATE,
          status: "ready",
          workspaces: liveWorkspaces,
          activeWorkspace: verifiedTarget,
          activeTenantId: verifiedTarget.tenantId,
          workspaceEpoch: switchEpoch,
          tenantStatusHint: "ACTIVE",
        });

        const safePath = resolveSafeWorkspaceRoute(location.pathname, location.search);
        const currentFull = `${location.pathname}${location.search}`;
        if (location.pathname.startsWith("/auth/") || safePath !== currentFull) {
          navigate(location.pathname.startsWith("/auth/") ? "/" : safePath, { replace: true });
        }
        return { ok: true };
      } catch (error) {
        if (
          capturedAuthEpoch !== getCurrentAuthEpoch() ||
          switchEpoch !== workspaceEpochRef.current
        ) {
          return { ok: false, reason: "STALE_SWITCH" };
        }
        const apiErr: MerchantApiError | undefined = isMerchantApiError(error) ? error : undefined;
        if (
          apiErr &&
          (apiErr.kind === "UNAUTHENTICATED" ||
            apiErr.kind === "MFA_ENROLL_REQUIRED" ||
            apiErr.kind === "MFA_VERIFICATION_REQUIRED")
        ) {
          void refreshSession();
          return { ok: false, reason: "UNAUTHENTICATED", error: apiErr };
        }
        commitActiveTenant(null);
        setState((prev) => ({
          ...prev,
          status: "unavailable",
          activeWorkspace: null,
          activeTenantId: null,
          accessError: apiErr ?? null,
          switchError: getMerchantErrorMessage(error),
        }));
        if (location.pathname === MERCHANT_PUBLIC_ROUTES.login) {
          return { ok: false, reason: "UNAVAILABLE", error: apiErr };
        }
        return { ok: false, reason: "UNAVAILABLE", error: apiErr };
      }
    },
    [
      apiClient,
      authStatus,
      commitActiveTenant,
      getCurrentAuthEpoch,
      location.pathname,
      location.search,
      navigate,
      purgeTenantCaches,
      refreshSession,
      state.status,
      state.workspaces,
    ],
  );

  const refreshWorkspaces = useCallback(async () => {
    if (authStatus !== "authenticated") {
      return;
    }
    const capturedAuthEpoch = getCurrentAuthEpoch();
    const refreshEpoch = workspaceEpochRef.current + 1;
    workspaceEpochRef.current = refreshEpoch;
    setState((prev) => ({ ...prev, isRefreshing: true, switchError: null, accessError: null }));

    try {
      const res = await apiClient.listAuthorizedWorkspaces();
      if (
        capturedAuthEpoch !== getCurrentAuthEpoch() ||
        refreshEpoch !== workspaceEpochRef.current
      ) {
        return;
      }
      const list = res.workspaces ?? [];
      if (list.length === 0) {
        commitActiveTenant(null);
        await purgeTenantCaches();
        setState({
          ...INITIAL_WORKSPACE_STATE,
          status: "no_accessible_workspaces",
          workspaces: [],
          workspaceEpoch: refreshEpoch,
        });
        return;
      }

      const previousTenantId = activeTenantIdRef.current;
      if (previousTenantId) {
        const stillValid = findAuthorizedWorkspace(list, previousTenantId);
        if (stillValid && stillValid.tenantId) {
          commitActiveTenant(stillValid.tenantId);
          setState((prev) => ({
            ...prev,
            status: "ready",
            workspaces: list,
            activeWorkspace: stillValid,
            activeTenantId: stillValid.tenantId ?? null,
            workspaceEpoch: refreshEpoch,
            isRefreshing: false,
            accessError: null,
          }));
          return;
        }
        commitActiveTenant(null);
        await purgeTenantCaches();
        setState({
          ...INITIAL_WORKSPACE_STATE,
          status: "access_revoked",
          workspaces: list,
          workspaceEpoch: refreshEpoch,
          switchError: "Your access to the previous workspace was revoked.",
        });
        return;
      }

      if (list.length === 1 && list[0]?.tenantId) {
        commitActiveTenant(list[0].tenantId);
        setState({
          ...INITIAL_WORKSPACE_STATE,
          status: "ready",
          workspaces: list,
          activeWorkspace: list[0],
          activeTenantId: list[0].tenantId,
          workspaceEpoch: refreshEpoch,
          tenantStatusHint: "ACTIVE",
        });
        return;
      }

      commitActiveTenant(null);
      setState({
        ...INITIAL_WORKSPACE_STATE,
        status: "selection_required",
        workspaces: list,
        workspaceEpoch: refreshEpoch,
      });
    } catch (error) {
      handleDiscoveryError(error, capturedAuthEpoch, refreshEpoch);
    }
  }, [
    apiClient,
    authStatus,
    commitActiveTenant,
    getCurrentAuthEpoch,
    handleDiscoveryError,
    purgeTenantCaches,
  ]);

  const clearSwitchError = useCallback(() => {
    setState((prev) => ({ ...prev, switchError: null }));
  }, []);

  const captureRequestScope = useCallback<MerchantWorkspaceContextValue["captureRequestScope"]>(
    () => ({
      authEpoch: getCurrentAuthEpoch(),
      workspaceEpoch: workspaceEpochRef.current,
      tenantId: activeTenantIdRef.current,
    }),
    [getCurrentAuthEpoch],
  );

  const isScopeCurrent = useCallback<MerchantWorkspaceContextValue["isScopeCurrent"]>(
    (scope: WorkspaceRequestScope) =>
      scope.authEpoch === getCurrentAuthEpoch() &&
      scope.workspaceEpoch === workspaceEpochRef.current &&
      scope.tenantId === activeTenantIdRef.current,
    [getCurrentAuthEpoch],
  );

  const beginPendingMutation = useCallback<
    MerchantWorkspaceContextValue["beginPendingMutation"]
  >(() => {
    const epoch = workspaceEpochRef.current;
    pendingMutationsRef.current.set(epoch, (pendingMutationsRef.current.get(epoch) ?? 0) + 1);
    setState((prev) => ({
      ...prev,
      pendingMutationCount: pendingMutationsRef.current.get(workspaceEpochRef.current) ?? 0,
    }));
    let ended = false;
    return () => {
      if (ended) return;
      ended = true;
      const currentCount = pendingMutationsRef.current.get(epoch) ?? 0;
      if (currentCount <= 1) {
        pendingMutationsRef.current.delete(epoch);
      } else {
        pendingMutationsRef.current.set(epoch, currentCount - 1);
      }
      setState((prev) => ({
        ...prev,
        pendingMutationCount: pendingMutationsRef.current.get(workspaceEpochRef.current) ?? 0,
      }));
    };
  }, []);

  const value = useMemo<MerchantWorkspaceContextValue>(
    () => ({
      ...state,
      selectWorkspace,
      refreshWorkspaces,
      clearSwitchError,
      captureRequestScope,
      isScopeCurrent,
      beginPendingMutation,
    }),
    [
      state,
      selectWorkspace,
      refreshWorkspaces,
      clearSwitchError,
      captureRequestScope,
      isScopeCurrent,
      beginPendingMutation,
    ],
  );

  return (
    <MerchantWorkspaceContext.Provider value={value}>{children}</MerchantWorkspaceContext.Provider>
  );
}
