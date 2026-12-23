import { type ReactNode, useCallback, useMemo } from "react";
import { QueryClientProvider, type QueryClient } from "@tanstack/react-query";
import { AppErrorBoundary } from "../../components/feedback/ErrorBoundary";
import { createCsrfManager } from "../../features/auth/csrf-manager";
import { MerchantAuthProvider } from "../../features/auth/MerchantAuthProvider";
import { createMerchantApiClient, type MerchantApiClient } from "../../lib/api/merchant-client";
import { loadMerchantRuntimeConfig, type MerchantRuntimeConfig } from "../../lib/config/env";
import { createMerchantQueryClient } from "../../lib/query/query-client";
import { MerchantRuntimeContext, type MerchantApiErrorHandler } from "./MerchantRuntimeContext";

interface ApiErrorBus {
  setHandler(handler: MerchantApiErrorHandler | null): void;
  notify: MerchantApiErrorHandler;
}

function createApiErrorBus(): ApiErrorBus {
  let activeHandler: MerchantApiErrorHandler | null = null;
  return {
    setHandler(handler) {
      activeHandler = handler;
    },
    notify(error, path, method) {
      activeHandler?.(error, path, method);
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
        onApiError: (error, path, method) => {
          errorBus.notify(error, path, method);
        },
      }),
    [apiClientOverride, config.apiBaseUrl, csrfManager, errorBus],
  );

  const setApiErrorHandler = useCallback(
    (handler: MerchantApiErrorHandler | null) => {
      errorBus.setHandler(handler);
    },
    [errorBus],
  );

  const runtimeValue = useMemo(
    () => ({ config, apiClient, csrfManager, setApiErrorHandler }),
    [config, apiClient, csrfManager, setApiErrorHandler],
  );

  return (
    <AppErrorBoundary>
      <MerchantRuntimeContext.Provider value={runtimeValue}>
        <QueryClientProvider client={queryClient}>
          <MerchantAuthProvider>{children}</MerchantAuthProvider>
        </QueryClientProvider>
      </MerchantRuntimeContext.Provider>
    </AppErrorBoundary>
  );
}
