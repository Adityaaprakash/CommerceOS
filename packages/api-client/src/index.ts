/**
 * OpenAPI TypeScript client boundary.
 * Generated endpoint types and contracts are re-exported from `./generated`.
 */

export type { ClientOptions as OpenApiClientOptions } from "./generated";

export interface MinorMoney {
  readonly amountMinor: number;
  readonly currency: "INR";
}

export interface ProblemViolation {
  readonly pointer: string;
  readonly message: string;
}

export interface ProblemDetails {
  readonly type: string;
  readonly title: string;
  readonly status: number;
  readonly detail: string;
  readonly instance: string;
  readonly code: string;
  readonly traceId: string;
  readonly violations: readonly ProblemViolation[];
}

export interface ApiClientConfig {
  readonly baseUrl: string;
  readonly tenantId?: string;
}

export function createApiClientConfig(config: ApiClientConfig): ApiClientConfig {
  const normalizedBaseUrl = config.baseUrl.replace(/\/+$/, "");
  return config.tenantId
    ? { baseUrl: normalizedBaseUrl, tenantId: config.tenantId }
    : { baseUrl: normalizedBaseUrl };
}
