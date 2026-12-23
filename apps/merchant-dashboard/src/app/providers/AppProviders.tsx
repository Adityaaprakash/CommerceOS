import { type ReactNode, useMemo } from "react";
import { QueryClientProvider, type QueryClient } from "@tanstack/react-query";
import { AppErrorBoundary } from "../../components/feedback/ErrorBoundary";
import { createMerchantApiClient, type MerchantApiClient } from "../../lib/api/merchant-client";
import { loadMerchantRuntimeConfig, type MerchantRuntimeConfig } from "../../lib/config/env";
import { createMerchantQueryClient } from "../../lib/query/query-client";
import { MerchantRuntimeContext } from "./MerchantRuntimeContext";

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
  const config = useMemo(() => configOverride ?? loadMerchantRuntimeConfig(), [configOverride]);
  const queryClient = useMemo(
    () => queryClientOverride ?? createMerchantQueryClient(),
    [queryClientOverride],
  );
  const apiClient = useMemo(
    () => apiClientOverride ?? createMerchantApiClient({ baseUrl: config.apiBaseUrl }),
    [apiClientOverride, config.apiBaseUrl],
  );

  const runtimeValue = useMemo(() => ({ config, apiClient }), [config, apiClient]);

  return (
    <AppErrorBoundary>
      <MerchantRuntimeContext.Provider value={runtimeValue}>
        <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
      </MerchantRuntimeContext.Provider>
    </AppErrorBoundary>
  );
}
