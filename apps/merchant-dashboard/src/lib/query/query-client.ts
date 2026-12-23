import { QueryClient } from "@tanstack/react-query";
import { isMerchantApiError } from "../api/errors";

export function shouldRetryMerchantQuery(failureCount: number, error: unknown): boolean {
  if (failureCount >= 2) {
    return false;
  }
  if (!isMerchantApiError(error)) {
    return false;
  }
  // Never blindly retry authentication, authorization, CSRF, validation, conflict, rate-limit, or aborted calls.
  return error.kind === "NETWORK" || error.kind === "SERVICE_UNAVAILABLE" || error.status >= 502;
}

/**
 * Creates a single application-level TanStack Query client with conservative retries,
 * disabled mutation retries, predictable operational caching, and zero browser storage persistence.
 */
export function createMerchantQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        staleTime: 30_000,
        gcTime: 5 * 60_000,
        refetchOnWindowFocus: false,
        refetchOnReconnect: true,
        retry: shouldRetryMerchantQuery,
      },
      mutations: {
        retry: false,
      },
    },
  });
}
