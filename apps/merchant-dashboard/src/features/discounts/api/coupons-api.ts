import type {
  CouponPageResponse,
  CouponResponse,
  CreateCouponRequest,
  UpdateCouponRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type CouponStatusValue = NonNullable<CouponResponse["status"]>;
export type CouponDiscountTypeValue = NonNullable<CouponResponse["discountType"]>;

export interface ListCouponsParams {
  readonly status?: CouponStatusValue;
  readonly discountType?: CouponDiscountTypeValue;
  readonly q?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listCoupons(
  apiClient: MerchantApiClient,
  params: ListCouponsParams = {},
  signal?: AbortSignal,
): Promise<CouponPageResponse> {
  const search = new URLSearchParams();
  if (params.status) search.set("status", params.status);
  if (params.discountType) search.set("discountType", params.discountType);
  if (params.q?.trim()) search.set("q", params.q.trim());
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<CouponPageResponse>(
    qs ? `/merchant/coupons?${qs}` : "/merchant/coupons",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getCoupon(
  apiClient: MerchantApiClient,
  couponId: string,
  signal?: AbortSignal,
): Promise<CouponResponse> {
  return apiClient.request<CouponResponse>(`/merchant/coupons/${encodeURIComponent(couponId)}`, {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function createCoupon(
  apiClient: MerchantApiClient,
  payload: CreateCouponRequest,
  signal?: AbortSignal,
): Promise<CouponResponse> {
  return apiClient.request<CouponResponse>("/merchant/coupons", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateCoupon(
  apiClient: MerchantApiClient,
  couponId: string,
  expectedVersion: number,
  payload: UpdateCouponRequest,
  signal?: AbortSignal,
): Promise<CouponResponse> {
  return apiClient.request<CouponResponse>(`/merchant/coupons/${encodeURIComponent(couponId)}`, {
    method: "PATCH",
    includeTenantHeader: true,
    ifMatchVersion: expectedVersion,
    body: payload,
    signal,
  });
}
