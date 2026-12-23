import { type ReactNode, useCallback, useMemo } from "react";
import { QueryClientProvider, type QueryClient } from "@tanstack/react-query";
import { AppErrorBoundary } from "../../components/feedback/ErrorBoundary";
import { createCsrfManager } from "../../features/auth/csrf-manager";
import { MerchantAuthProvider } from "../../features/auth/MerchantAuthProvider";
import { StepUpProvider } from "../../features/mfa/StepUpProvider";
import { WorkspaceProvider } from "../../features/workspace/WorkspaceProvider";
import { createMerchantApiClient, type MerchantApiClient } from "../../lib/api/merchant-client";
import { loadMerchantRuntimeConfig, type MerchantRuntimeConfig } from "../../lib/config/env";
import { createMerchantQueryClient } from "../../lib/query/query-client";
import { MerchantRuntimeContext, type MerchantApiErrorHandler } from "./MerchantRuntimeContext";

interface ApiErrorBus {
  subscribe(handler: MerchantApiErrorHandler): () => void;
  notify: MerchantApiErrorHandler;
}

function createApiErrorBus(): ApiErrorBus {
  const listeners = new Set<MerchantApiErrorHandler>();
  return {
    subscribe(handler) {
      listeners.add(handler);
      return () => {
        listeners.delete(handler);
      };
    },
    notify(error, path, method) {
      listeners.forEach((listener) => {
        listener(error, path, method);
      });
    },
  };
}

interface ActiveTenantStore {
  get(): string | null;
  set(tenantId: string | null): void;
}

function createActiveTenantStore(): ActiveTenantStore {
  let activeTenantId: string | null = null;
  return {
    get: () => activeTenantId,
    set: (tenantId) => {
      activeTenantId = tenantId && tenantId.trim().length > 0 ? tenantId.trim() : null;
    },
  };
}

export interface AppProvidersProps {
  readonly children: ReactNode;
  readonly config?: MerchantRuntimeConfig;
  readonly queryClient?: QueryClient;
  readonly apiClient?: MerchantApiClient;
}

export function AppProviders({
  children,
  config: configOverride,
  queryClient: queryClientOverride,
  apiClient: apiClientOverride,
}: AppProvidersProps) {
  const errorBus = useMemo(() => createApiErrorBus(), []);
  const csrfManager = useMemo(() => createCsrfManager(), []);
  const tenantStore = useMemo(() => createActiveTenantStore(), []);
  const config = useMemo(() => configOverride ?? loadMerchantRuntimeConfig(), [configOverride]);
  const queryClient = useMemo(
    () => queryClientOverride ?? createMerchantQueryClient(),
    [queryClientOverride],
  );
  const apiClient = useMemo(
    () =>
      apiClientOverride ??
      createMerchantApiClient({
        baseUrl: config.apiBaseUrl,
        getCsrfToken: () => csrfManager.getToken(),
        setCsrfToken: (token) => csrfManager.setToken(token),
        getActiveTenantId: () => tenantStore.get(),
        onApiError: (error, path, method) => {
          errorBus.notify(error, path, method);
        },
      }),
    [apiClientOverride, config.apiBaseUrl, csrfManager, errorBus, tenantStore],
  );

  const subscribeApiError = useCallback(
    (handler: MerchantApiErrorHandler) => errorBus.subscribe(handler),
    [errorBus],
  );

  const setActiveTenantId = useCallback(
    (tenantId: string | null) => {
      tenantStore.set(tenantId);
    },
    [tenantStore],
  );

  const getActiveTenantId = useCallback(() => tenantStore.get(), [tenantStore]);

  const runtimeValue = useMemo(
    () => ({
      config,
      apiClient,
      csrfManager,
      subscribeApiError,
      setActiveTenantId,
      getActiveTenantId,
    }),
    [config, apiClient, csrfManager, subscribeApiError, setActiveTenantId, getActiveTenantId],
  );

  return (
    <AppErrorBoundary>
      <MerchantRuntimeContext.Provider value={runtimeValue}>
        <QueryClientProvider client={queryClient}>
          <MerchantAuthProvider>
            <WorkspaceProvider>
              <StepUpProvider>{children}</StepUpProvider>
            </WorkspaceProvider>
          </MerchantAuthProvider>
        </QueryClientProvider>
      </MerchantRuntimeContext.Provider>
    </AppErrorBoundary>
  );
}
