import type {
  MerchantOnboardingReadinessResponse,
  PublishStorefrontRequest,
  RunTestCheckoutRequest,
  StorefrontPublicationResponse,
  TestCheckoutResultResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function getOnboardingReadiness(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<MerchantOnboardingReadinessResponse> {
  return apiClient.request<MerchantOnboardingReadinessResponse>("/merchant/onboarding/readiness", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function runIsolatedTestCheckout(
  apiClient: MerchantApiClient,
  idempotencyKey: string,
  payload: RunTestCheckoutRequest,
  signal?: AbortSignal,
): Promise<TestCheckoutResultResponse> {
  return apiClient.request<TestCheckoutResultResponse>("/merchant/onboarding/test-checkout", {
    method: "POST",
    body: payload,
    idempotencyKey,
    includeTenantHeader: true,
    signal,
  });
}

export function publishStorefront(
  apiClient: MerchantApiClient,
  idempotencyKey: string,
  payload: PublishStorefrontRequest = {},
  signal?: AbortSignal,
): Promise<StorefrontPublicationResponse> {
  return apiClient.request<StorefrontPublicationResponse>("/merchant/onboarding/publish", {
    method: "POST",
    body: payload,
    idempotencyKey,
    includeTenantHeader: true,
    signal,
  });
}
