import {
  buildStorefrontProductsQuery,
  createApiClientConfig,
  createPublicStorefrontRequestInit,
  type PublicProductPage,
  type StorefrontConfigResponse,
  type StorefrontProductSearchParams,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import { normalizeProblemDetails, StorefrontApiError } from "./errors";

export interface BrowserStorefrontClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserStorefrontClient {
  readonly basePath: string;
  getPublicConfig(): Promise<StorefrontConfigResponse>;
  searchPublicProducts(params?: StorefrontProductSearchParams): Promise<PublicProductPage>;
}

const DEFAULT_BROWSER_TIMEOUT_MS = 8000;

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser storefront client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

/**
 * Browser-safe same-origin BFF client for anonymous public storefront reads.
 * Never holds tenant overrides, secrets, or automatic mutation retries.
 */
export function createBrowserStorefrontClient(
  options: BrowserStorefrontClientOptions = {},
): BrowserStorefrontClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(
    Math.max(options.timeoutMs ?? DEFAULT_BROWSER_TIMEOUT_MS, 250),
    30_000,
  );
  const fetchFn = options.fetchImpl ?? fetch;

  async function requestPublicGet<T>(relativePath: string): Promise<T> {
    const safePath = normalizeSameOriginPath(relativePath);
    const url = `${config.baseUrl}${safePath}`;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);

    try {
      const response = await fetchFn(url, {
        ...createPublicStorefrontRequestInit(),
        signal: controller.signal,
      });

      const contentType = response.headers.get("content-type") ?? "";
      const payload = contentType.includes("application/json")
        ? ((await response.json().catch(() => null)) as unknown)
        : null;

      if (!response.ok) {
        throw normalizeProblemDetails(response.status, payload);
      }
      return payload as T;
    } catch (error) {
      if (error instanceof StorefrontApiError) {
        throw error;
      }
      if (error instanceof DOMException && error.name === "AbortError") {
        throw new StorefrontApiError({
          status: 504,
          code: "REQUEST_TIMEOUT",
          title: "Request timed out",
          detail: "The storefront request timed out. Please try again.",
          violations: [],
          retryable: true,
        });
      }
      throw new StorefrontApiError({
        status: 503,
        code: "NETWORK_UNAVAILABLE",
        title: "Network unavailable",
        detail: "Unable to reach the storefront service.",
        violations: [],
        retryable: true,
      });
    } finally {
      clearTimeout(timer);
    }
  }

  return {
    basePath: config.baseUrl,
    getPublicConfig(): Promise<StorefrontConfigResponse> {
      return requestPublicGet<StorefrontConfigResponse>("/storefront/config");
    },
    searchPublicProducts(params: StorefrontProductSearchParams = {}): Promise<PublicProductPage> {
      const query = buildStorefrontProductsQuery(params);
      const suffix = query ? `/storefront/products?${query}` : "/storefront/products";
      return requestPublicGet<PublicProductPage>(suffix);
    },
  };
}
