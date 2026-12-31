import type {
  DisconnectCustomDomainRequest,
  DisconnectDomainResponse,
  DomainVerificationResponse,
  RegisterCustomDomainRequest,
  RegisteredCustomDomainResponse,
  TenantDomainListResponse,
  TenantDomainResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function listTenantDomains(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<TenantDomainListResponse> {
  return apiClient.request<TenantDomainListResponse>("/merchant/domains", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function getTenantDomain(
  apiClient: MerchantApiClient,
  domainId: string,
  signal?: AbortSignal,
): Promise<TenantDomainResponse> {
  return apiClient.request<TenantDomainResponse>(
    `/merchant/domains/${encodeURIComponent(domainId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function registerCustomDomain(
  apiClient: MerchantApiClient,
  payload: RegisterCustomDomainRequest,
  signal?: AbortSignal,
): Promise<RegisteredCustomDomainResponse> {
  return apiClient.request<RegisteredCustomDomainResponse>("/merchant/domains", {
    method: "POST",
    body: payload,
    includeTenantHeader: true,
    signal,
  });
}

export function rotateDomainChallenge(
  apiClient: MerchantApiClient,
  domainId: string,
  ifMatchVersion: number,
  signal?: AbortSignal,
): Promise<RegisteredCustomDomainResponse> {
  return apiClient.request<RegisteredCustomDomainResponse>(
    `/merchant/domains/${encodeURIComponent(domainId)}/challenge/rotate`,
    {
      method: "POST",
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}

export function verifyDomainDns(
  apiClient: MerchantApiClient,
  domainId: string,
  ifMatchVersion: number,
  signal?: AbortSignal,
): Promise<DomainVerificationResponse> {
  return apiClient.request<DomainVerificationResponse>(
    `/merchant/domains/${encodeURIComponent(domainId)}/verify`,
    {
      method: "POST",
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}

export function disconnectCustomDomain(
  apiClient: MerchantApiClient,
  domainId: string,
  ifMatchVersion: number,
  payload: DisconnectCustomDomainRequest = {},
  signal?: AbortSignal,
): Promise<DisconnectDomainResponse> {
  return apiClient.request<DisconnectDomainResponse>(
    `/merchant/domains/${encodeURIComponent(domainId)}/disconnect`,
    {
      method: "POST",
      body: payload,
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}
