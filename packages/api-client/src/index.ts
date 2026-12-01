/**
 * OpenAPI TypeScript client boundary.
 * Generated endpoint types and contracts are re-exported from `./generated`.
 */

import type {
  MerchantWorkspaceSummary,
  ProductResponse,
  SizeGuideResponse,
  SupportGrantSummary,
} from "./generated";

export type {
  AcceptInvitationResult,
  AcceptStaffInvitationRequest,
  ClientOptions as OpenApiClientOptions,
  CreateInvitationResult,
  CreateProductRequest,
  CreateSizeGuideRequest,
  CreateStaffInvitationRequest,
  CreateSupportGrantRequest,
  CsrfTokenResponse,
  EmailActionRequest,
  GenericAcceptedResponse,
  LoginRequest,
  MeasurementColumnDto,
  MeasurementRowDto,
  MerchantWorkspaceSummary,
  MfaEnrollConfirmResponse,
  MfaEnrollResponse,
  MfaRecoveryRequest,
  MfaStepUpResponse,
  PasswordResetRequest,
  ProductPageResponse,
  ProductResponse,
  ProductSummaryResponse,
  RecoveryCodesResponse,
  RegisterRequest,
  ResolvedSizeGuideDto,
  RevokeSupportGrantRequest,
  SessionResponse,
  SizeGuideMeasurementsDto,
  SizeGuideOverrideDto,
  SizeGuidePageResponse,
  SizeGuideResponse,
  StaffInvitationListResponse,
  StaffInvitationSummary,
  StaffListResponse,
  StaffMemberSummary,
  SupportGrantListResponse,
  SupportGrantSummary,
  TotpCodeRequest,
  UpdateProductRequest,
  UpdateSizeGuideRequest,
  UpdateStaffRoleRequest,
  VerifyEmailRequest,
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

export const CSRF_HEADER_NAME = "X-CSRF-Token" as const;
export const TENANT_HEADER_NAME = "X-Tenant-Id" as const;
export const IF_MATCH_HEADER_NAME = "If-Match" as const;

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
  readonly body?: unknown;
  readonly headers?: Readonly<Record<string, string>>;
}

/**
 * Builds browser fetch options for HttpOnly cookie authentication with explicit per-request
 * {@code X-Tenant-Id}, {@code If-Match}, and in-memory CSRF synchronizer header attachment.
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
  AttributePageResponse,
  AttributeResponse,
  AttributeValueResponse,
  CreateAttributeRequest,
  CreateAttributeValueRequest,
  CreateVariantRequest,
  InitiateMediaUploadRequest,
  InitiateMediaUploadResponse,
  PackageDimensionsDto,
  ProductImageListResponse,
  ProductImageResponse,
  UpdateProductImageRequest,
  UpdateVariantRequest,
  UploadAuthorizationDto,
  VariantListResponse,
  VariantOptionResponse,
  VariantOptionSelectionRequest,
  VariantResponse,
} from "./generated";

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
