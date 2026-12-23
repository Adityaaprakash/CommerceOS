import { createContext, useContext } from "react";
import type { MerchantApiClient } from "../../lib/api/merchant-client";
import type { MerchantRuntimeConfig } from "../../lib/config/env";

export interface MerchantRuntimeContextValue {
  readonly config: MerchantRuntimeConfig;
  readonly apiClient: MerchantApiClient;
}

export const MerchantRuntimeContext = createContext<MerchantRuntimeContextValue | null>(null);

export function useMerchantRuntime(): MerchantRuntimeContextValue {
  const ctx = useContext(MerchantRuntimeContext);
  if (!ctx) {
    throw new Error("useMerchantRuntime must be used within AppProviders.");
  }
  return ctx;
}
