import { createContext, useContext } from "react";
import type { MerchantApiError } from "../../lib/api/errors";
import type { MerchantApiClient } from "../../lib/api/merchant-client";
import type { MerchantRuntimeConfig } from "../../lib/config/env";
import type { CsrfManager } from "../../features/auth/csrf-manager";

export type MerchantApiErrorHandler = (
  error: MerchantApiError,
  path: string,
  method: string,
) => void;

export interface MerchantRuntimeContextValue {
  readonly config: MerchantRuntimeConfig;
  readonly apiClient: MerchantApiClient;
  readonly csrfManager: CsrfManager;
  readonly setApiErrorHandler: (handler: MerchantApiErrorHandler | null) => void;
}

export const MerchantRuntimeContext = createContext<MerchantRuntimeContextValue | null>(null);

export function useMerchantRuntime(): MerchantRuntimeContextValue {
  const ctx = useContext(MerchantRuntimeContext);
  if (!ctx) {
    throw new Error("useMerchantRuntime must be used within AppProviders.");
  }
  return ctx;
}
