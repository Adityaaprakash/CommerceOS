/**
 * OpenAPI TypeScript client boundary.
 * Generated endpoint types and contracts are re-exported from `./generated`.
 */

import type {
  MerchantSettingsResponse,
  MerchantWorkspaceSummary,
  PaymentConnectionView,
  ProductResponse,
  ShippingConnectionView,
  ShippingZoneResponse,
  SizeGuideResponse,
  StaffInvitationSummary,
  StaffMemberSummary,
  SupportGrantSummary,
  TaxRuleResponse,
} from "./generated";

export type {
  AcceptInvitationResult,
  AcceptStaffInvitationRequest,
  AddCartItemRequest,
  AddonSelectionInput,
  ContrastCheckResult,
  AnalyticsDailyPoint,
  AnalyticsFreshness,
  AnalyticsKpiSummary,
  ApplyCartCouponRequest,
  AssignShiprocketAwbRequest,
  BillingInvoiceDownloadResponse,
  BillingInvoiceView,
  CancellationLineRequest,
  CancellationLineView,
  CancellationResponse,
  CartCouponEvaluationSummary,
  CartItemResponse,
  CartMergeSummary,
  CartMergeWarning,
  CartResponse,
  CartSelectionView,
  CartWarningView,
  CheckoutQuoteAddonView,
  CheckoutQuoteAddressView,
  CheckoutQuoteCouponView,
  CheckoutQuoteGstSummaryView,
  CheckoutQuoteLineTaxView,
  CheckoutQuoteLineView,
  CheckoutQuoteResponse,
  ClientOptions as OpenApiClientOptions,
  ConfigurePaymentConnectionRequest,
  ConfigureShippingConnectionRequest,
  CouponPageResponse,
  CouponResponse,
  CouponUsageSummaryResponse,
  CourierOption,
  CreateCheckoutQuoteRequest,
  CreateCouponRequest,
  CreateCancellationRequest,
  CreateCustomerAddressRequest,
  CreateDraftPageRequest,
  CreateExchangeRequest,
  CreateInvitationResult,
  CreateMerchantExportRequest,
  CreateReturnRequest,
  EligibleTestVariantView,
  GetOrderStatusData,
  GuestAddressInput,
  CreateProductRequest,
  CreateShipmentItemRequest,
  CreateShipmentRequest,
  CreateShippingZoneRequest,
  CreateShiprocketShipmentRequest,
  CreateSizeGuideRequest,
  CreateStaffInvitationRequest,
  CreateStockAdjustmentRequest,
  CreateSupportGrantRequest,
  CreateTaxRuleRequest,
  CsrfTokenResponse,
  CustomerAddressListResponse,
  CustomerAddressResponse,
  CustomerProfileResponse,
  DisconnectCustomDomainRequest,
  DisconnectDomainResponse,
  DispatchShipmentRequest,
  DomainVerificationResponse,
  EmailActionRequest,
  ExchangeResponse,
  GenericAcceptedResponse,
  InitiateOrderRefundRequest,
  InitiatePaymentRequest,
  InitiateRefundLineRequest,
  InitiateReturnEvidenceRequest,
  InitiateSubscriptionChangeRequest,
  InspectReturnRequest,
  IssuedPreviewTokenResponse,
  IssuePreviewTokenRequest,
  InventoryAdjustmentResponse,
  InventoryItemResponse,
  InventoryPageResponse,
  LastTestOrderView,
  LoginRequest,
  ManualFallbackRequest,
  MeasurementColumnDto,
  MeasurementRowDto,
  MerchantAnalyticsResponse,
  MerchantAuditEntryView,
  MerchantAuditPageResponse,
  MerchantCodCollectionPageResponse,
  MerchantCodCollectionView,
  MerchantCustomerDetailResponse,
  MerchantCustomerPageResponse,
  MerchantCustomerSummaryResponse,
  MerchantExportDownloadResponse,
  MerchantExportFiltersView,
  MerchantExportJobResponse,
  MerchantExportPageResponse,
  MerchantOnboardingReadinessResponse,
  MerchantOrderAddonView,
  MerchantOrderAddressView,
  MerchantOrderContactView,
  MerchantOrderDetailResponse,
  MerchantOrderHistoryView,
  MerchantOrderLineView,
  MerchantOrderPageResponse,
  MerchantOrderPolicyView,
  MerchantOrderSummaryView,
  MerchantPageDetailResponse,
  MerchantPageListResponse,
  MerchantPageRevisionView,
  MerchantPageSectionInput,
  MerchantPageSectionView,
  MerchantPageSummaryView,
  MerchantPaymentTransactionView,
  MerchantRefundDetailResponse,
  MerchantRefundItemView,
  MerchantRefundListResponse,
  MerchantRefundSummaryView,
  MerchantSettingsResponse,
  MerchantSubscriptionResponse,
  MerchantThemeMediaListResponse,
  MerchantThemeRevisionView,
  MerchantThemeStateResponse,
  MerchantWorkspaceSummary,
  MfaEnrollConfirmResponse,
  MfaEnrollResponse,
  MfaRecoveryRequest,
  MfaStepUpResponse,
  OrderCreditNoteListResponse,
  OrderInvoiceItemResponse,
  OrderInvoiceListResponse,
  OrderInvoiceResponse,
  OrderPaymentSummaryResponse,
  OrderPlacementResponse,
  OrderRefundItemCapacityView,
  OrderRefundSummaryResponse,
  OrderShipmentsResponse,
  OrderSummaryAddonView,
  OrderSummaryLineView,
  OnboardingChecklistItem,
  OriginalInvoiceBalanceSummary,
  PasswordResetRequest,
  PaymentAttemptResponse,
  PaymentConnectionListResponse,
  PaymentConnectionTestResponse,
  PaymentConnectionView,
  PaymentVerificationResponse,
  PersonalDataExportResponse,
  PlaceOrderData,
  PlaceOrderRequest,
  PlanCatalogItemView,
  PlanEntitlementView,
  PrivacyRequestPageResponse,
  PrivacyRequestResponse,
  ProcessPrivacyRequest,
  ProductPageResponse,
  ProductResponse,
  ProductSummaryResponse,
  QuotaUsageMetricView,
  SavePageDraftRequest,
  PromotionRuleDto,
  PublishedMediaAssetSummary,
  PublishStorefrontRequest,
  ReconcileCodCollectionRequest,
  RecordCodCollectionRequest,
  RecordShipmentExceptionRequest,
  RecordShipmentRtoRequest,
  ReceiveReturnRequest,
  RecoveryCodesResponse,
  RefundCreditNoteLinkSummary,
  RefundCreditNoteReconciliationResponse,
  RegisterCustomDomainRequest,
  RegisteredCustomDomainResponse,
  RegisterRequest,
  ResolvedSizeGuideDto,
  ReturnEvidenceDownloadResponse,
  SaveThemeDraftRequest,
  ThemeDraftValidationResponse,
  ReturnEvidenceUploadResponse,
  ReturnEvidenceView,
  ReturnLineRequest,
  ReturnLineView,
  ReturnResponse,
  ReviewCancellationRequest,
  ReviewReturnRequest,
  RevokeSupportGrantRequest,
  RollbackPageRequest,
  RollbackThemeRequest,
  RunTestCheckoutRequest,
  SelfServiceProvisionRequest,
  SelfServiceProvisionResponse,
  SelfServiceSignupAcceptedResponse,
  SelfServiceSignupRequest,
  ServiceabilityResponse,
  SessionResponse,
  ShipmentItemResponse,
  ShipmentResponse,
  ShipmentTrackingEventDto,
  ShipmentTrackingHistoryResponse,
  ShippingConnectionListResponse,
  ShippingConnectionTestResponse,
  ShippingConnectionView,
  ShippingZonePageResponse,
  ShippingZoneResponse,
  ShiprocketServiceabilityResponse,
  ShopperOrderAddonView,
  ShopperOrderAddressView,
  ShopperOrderDetailResponse,
  ShopperOrderItemPreview,
  ShopperOrderLineView,
  ShopperOrderPageResponse,
  ShopperOrderPaymentSummaryResponse,
  ShopperOrderStatusEventView,
  ShopperOrderSummaryView,
  ShopperRefundView,
  ShopperShipmentItemView,
  ShopperShipmentResponse,
  ShopperTrackingEventView,
  SizeGuideMeasurementsDto,
  SizeGuideOverrideDto,
  SizeGuidePageResponse,
  SizeGuideResponse,
  StaffInvitationListResponse,
  StaffInvitationSummary,
  StaffListResponse,
  StaffMemberSummary,
  StockLocationListResponse,
  StockLocationResponse,
  SubmitPrivacyRequest,
  SubscriptionOperationResponse,
  SubscriptionOperationSummaryView,
  SubscriptionRecoveryResponse,
  SubscriptionTermsSnapshotView,
  SupportGrantListResponse,
  SupportGrantSummary,
  StockMovementPageResponse,
  StockMovementResponse,
  StorefrontPublicationResponse,
  TaxRulePageResponse,
  TaxRuleResponse,
  TenantDomainListResponse,
  TenantDomainResponse,
  TestCheckoutResultResponse,
  TotpCodeRequest,
  TrackingChallengeRequest,
  TrackingChallengeResponse,
  TrackingVerifyRequest,
  TrialSubscriptionView,
  UpdateInventoryThresholdRequest,
  UpdateMerchantSettingsRequest,
  UpdateProductRequest,
  UpdateShippingZoneRequest,
  UpdateSizeGuideRequest,
  UpdateStaffRoleRequest,
  UpdateTaxRuleRequest,
  VerifyEmailRequest,
  VerifyPaymentRequest,
  WorkspaceListResponse,
} from "./generated";

export type SystemRole = NonNullable<MerchantWorkspaceSummary["systemRole"]>;
export type WorkspacePermission = NonNullable<
  MerchantWorkspaceSummary["effectivePermissions"]
>[number];
export type GrantableExtraPermission = "REFUND_INITIATE" | "FINANCE_EXPORT" | "THEME_PUBLISH";
export type SupportScope = NonNullable<SupportGrantSummary["scopes"]>[number];
export type ProductStatus = NonNullable<ProductResponse["status"]>;
export type ProductTaxClass = NonNullable<ProductResponse["taxClass"]>;
export type MeasurementUnit = NonNullable<SizeGuideResponse["unitDefault"]>;
export type GstRegistrationType = NonNullable<MerchantSettingsResponse["gstRegistrationType"]>;
export type TaxRuleStatus = NonNullable<TaxRuleResponse["status"]>;
export type PaymentProvider = NonNullable<PaymentConnectionView["provider"]>;
export type PaymentMode = NonNullable<PaymentConnectionView["mode"]>;
export type PaymentConnectionStatus = NonNullable<PaymentConnectionView["status"]>;
export type PaymentConnectionValidationStatus = NonNullable<
  PaymentConnectionView["validationStatus"]
>;
export type ShippingRateMethod = NonNullable<ShippingZoneResponse["method"]>;
export type ShippingProvider = NonNullable<ShippingConnectionView["provider"]>;
export type ShippingMode = NonNullable<ShippingConnectionView["mode"]>;
export type ShippingConnectionStatus = NonNullable<ShippingConnectionView["status"]>;
export type ShippingConnectionValidationStatus = NonNullable<
  ShippingConnectionView["validationStatus"]
>;
export type MembershipStatus = NonNullable<StaffMemberSummary["status"]>;
export type InvitationStatus = NonNullable<StaffInvitationSummary["status"]>;

export const CSRF_HEADER_NAME = "X-CSRF-Token" as const;
export const TENANT_HEADER_NAME = "X-Tenant-Id" as const;
export const IF_MATCH_HEADER_NAME = "If-Match" as const;
export const IDEMPOTENCY_KEY_HEADER_NAME = "Idempotency-Key" as const;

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

export interface CredentialedRequestOptions {
  readonly method: "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";
  readonly csrfToken?: string;
  readonly tenantId?: string;
  readonly ifMatchVersion?: number | string;
  readonly idempotencyKey?: string;
  readonly body?: unknown;
  readonly headers?: Readonly<Record<string, string>>;
}

/**
 * Builds browser fetch options for HttpOnly cookie authentication with explicit per-request
 * {@code X-Tenant-Id}, {@code If-Match}, {@code Idempotency-Key}, and in-memory CSRF synchronizer header attachment.
 */
export function createCredentialedRequestInit(options: CredentialedRequestOptions): RequestInit {
  const headers: Record<string, string> = {
    ...(options.headers ?? {}),
  };
  if (options.tenantId !== undefined) {
    const trimmedTenantId = options.tenantId.trim();
    if (trimmedTenantId.length === 0) {
      throw new Error("tenantId must not be blank when supplied");
    }
    headers[TENANT_HEADER_NAME] = trimmedTenantId;
  }
  if (options.ifMatchVersion !== undefined) {
    headers[IF_MATCH_HEADER_NAME] =
      typeof options.ifMatchVersion === "number"
        ? `"${options.ifMatchVersion}"`
        : options.ifMatchVersion.trim();
  }
  if (options.idempotencyKey !== undefined) {
    const trimmedKey = options.idempotencyKey.trim();
    if (trimmedKey.length === 0 || trimmedKey.length > 128 || /[^\x21-\x7E]/.test(trimmedKey)) {
      throw new Error(
        "idempotencyKey must be 1..128 printable ASCII characters without spaces when supplied",
      );
    }
    headers[IDEMPOTENCY_KEY_HEADER_NAME] = trimmedKey;
  }
  if (options.body !== undefined && headers["Content-Type"] === undefined) {
    headers["Content-Type"] = "application/json";
  }
  const isSafe = options.method === "GET" || options.method === "HEAD";
  if (!isSafe && options.csrfToken) {
    headers[CSRF_HEADER_NAME] = options.csrfToken;
  }
  return {
    method: options.method,
    credentials: "include",
    cache: "no-store",
    headers,
    ...(options.body !== undefined ? { body: JSON.stringify(options.body) } : {}),
  };
}

export function hasWorkspacePermission(
  workspace: Pick<MerchantWorkspaceSummary, "effectivePermissions">,
  permission: WorkspacePermission,
): boolean {
  return Boolean(workspace.effectivePermissions?.includes(permission));
}

import type { UploadAuthorizationDto } from "./generated";

export type {
  AddonDefinitionResponse,
  AddonPageResponse,
  AddonValidationSchemaDto,
  AttributePageResponse,
  AttributeResponse,
  AttributeValueResponse,
  CategoryPageResponse,
  CategoryResponse,
  CollectionPageResponse,
  CollectionProductItemDto,
  CollectionResponse,
  CollectionSummaryResponse,
  CreateAddonRequest,
  CreateAttributeRequest,
  CreateAttributeValueRequest,
  CreateCategoryRequest,
  CreateCollectionRequest,
  CreateVariantRequest,
  InitiateMediaUploadRequest,
  InitiateMediaUploadResponse,
  PackageDimensionsDto,
  PageSeo,
  ProductAddonBindingRequest,
  ProductAddonBindingResponse,
  ProductAddonConstraintsDto,
  ProductAddonsResponse,
  ProductAttributeAssignmentDto,
  ProductAttributesResponse,
  ProductCategoriesResponse,
  ProductImageListResponse,
  ProductImageResponse,
  PublicAddonConstraints,
  PublicAttributeTag,
  PublicCategoryRef,
  PublicCollectionDetail,
  PublicCollectionPage,
  PublicCollectionSummary,
  PublicFilterableAttribute,
  PublicFilterableValue,
  PublicMediaSummary,
  PublicProductAddon,
  PublicProductCard,
  PublicProductDetail,
  PublicProductPage,
  PublicSearchSuggestion,
  PublicVariantDetail,
  ReplaceCollectionProductsRequest,
  ReplaceProductAddonsRequest,
  ReplaceProductAttributesRequest,
  ReplaceProductCategoriesRequest,
  StorefrontConfigResponse,
  StorefrontMerchantInfo,
  StorefrontPageHistoryResponse,
  StorefrontPageResponse,
  StorefrontPreviewSnapshotResponse,
  StorefrontPublishResultResponse,
  StorefrontSectionResponse,
  StorefrontThemeHistoryResponse,
  StorefrontThemeResponse,
  ThemeFooterConfig,
  ThemeNavItem,
  ThemeSettings,
  UpdateAddonRequest,
  UpdateAttributeRequest,
  UpdateAttributeValueRequest,
  UpdateCartItemQuantityRequest,
  UpdateCategoryRequest,
  UpdateCollectionRequest,
  UpdateCouponRequest,
  UpdateCustomerAddressRequest,
  UpdateCustomerProfileRequest,
  UpdateProductImageRequest,
  UpdateVariantRequest,
  UploadAuthorizationDto,
  VariantListResponse,
  VariantOptionResponse,
  VariantOptionSelectionRequest,
  VariantResponse,
} from "./generated";

export type PublicCatalogSortMode = "NEWEST" | "RELEVANCE" | "PRICE_ASC" | "PRICE_DESC";

export interface StorefrontProductSearchParams {
  q?: string;
  category?: string;
  collection?: string;
  attr?: string[];
  minPrice?: number;
  maxPrice?: number;
  sort?: PublicCatalogSortMode;
  cursor?: string;
  limit?: number;
}

/**
 * Serializes validated public catalog search & filter parameters deterministically without
 * forwarding client-controlled tenant headers.
 */
export function buildStorefrontProductsQuery(params: StorefrontProductSearchParams): string {
  const qs = new URLSearchParams();
  if (params.q && params.q.trim().length > 0) qs.set("q", params.q.trim());
  if (params.category && params.category.trim().length > 0)
    qs.set("category", params.category.trim());
  if (params.collection && params.collection.trim().length > 0)
    qs.set("collection", params.collection.trim());
  if (params.attr) {
    for (const token of params.attr) {
      if (token.trim().length > 0) qs.append("attr", token.trim());
    }
  }
  if (params.minPrice !== undefined) qs.set("minPrice", String(params.minPrice));
  if (params.maxPrice !== undefined) qs.set("maxPrice", String(params.maxPrice));
  if (params.sort) qs.set("sort", params.sort);
  if (params.cursor) qs.set("cursor", params.cursor);
  if (params.limit !== undefined) qs.set("limit", String(params.limit));
  return qs.toString();
}

/**
 * Builds anonymous public storefront read request options without credentials or tenant spoofing headers.
 */
export function createPublicStorefrontRequestInit(): RequestInit {
  return {
    method: "GET",
    credentials: "omit",
    cache: "no-store",
  };
}

export interface PresignedUploadRequestInit {
  url: string;
  init: RequestInit;
}

/**
 * Builds a credential-free multipart/form-data S3 presigned POST request to direct
 * quarantine object storage. Never forwards cookies, Authorization, CSRF, or tenant headers.
 */
export function buildPresignedUploadRequest(
  authorization: UploadAuthorizationDto,
  file: Blob,
  fileName = "upload",
): PresignedUploadRequestInit {
  const url = authorization.url?.trim();
  if (!url) {
    throw new Error("Presigned upload authorization URL is required");
  }
  const method = (authorization.method ?? "POST").toUpperCase();
  if (method !== "POST") {
    throw new Error(`Unsupported presigned upload method: ${method}`);
  }
  if (authorization.maxBytes !== undefined && file.size > authorization.maxBytes) {
    throw new Error("Selected file exceeds authorized maxBytes ceiling");
  }

  const formData = new FormData();
  const fields = authorization.formFields ?? {};
  for (const [key, value] of Object.entries(fields)) {
    formData.append(key, value);
  }
  formData.append("file", file, fileName);

  const safeHeaders: Record<string, string> = {};
  const requiredHeaders = authorization.requiredHeaders ?? {};
  for (const [name, value] of Object.entries(requiredHeaders)) {
    const lower = name.toLowerCase();
    if (
      lower === "cookie" ||
      lower === "authorization" ||
      lower === "x-csrf-token" ||
      lower === "x-tenant-id"
    ) {
      continue;
    }
    safeHeaders[name] = value;
  }

  return {
    url,
    init: {
      method: "POST",
      credentials: "omit",
      cache: "no-store",
      headers: safeHeaders,
      body: formData,
    },
  };
}
