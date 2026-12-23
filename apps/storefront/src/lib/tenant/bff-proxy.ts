import crypto from "node:crypto";
import { isJsonMediaType, normalizeProblemDetails, normalizeTransportFailure } from "../api/errors";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import {
  buildApprovedShopperCookieHeader,
  buildClearShopperSessionSetCookies,
  extractSanitizedSetCookies,
  hasShopperSessionCookie,
} from "../security/cookies";
import {
  buildExpectedStorefrontOrigin,
  extractCsrfHeaderToken,
  resolveRequestScheme,
  validateStorefrontMutationOrigin,
} from "../security/csrf";
import {
  extractValidatedIdempotencyKeyHeader,
  extractValidatedIfMatchHeader,
  sanitizeUpstreamEtag,
  stripSpoofedInternalHeaders,
} from "../security/headers";
import { signInternalTenantHost } from "../security/hmac";
import { resolveIncomingStorefrontHost } from "./host-resolution";
import { validatePublicBffRoute } from "./proxy-policy";

assertServerRuntime("apps/storefront/src/lib/tenant/bff-proxy");

export interface BffProxyDependencies {
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
}

const ALLOWED_MEDIA_CONTENT_TYPES = new Set(["image/jpeg", "image/png"]);
const ALLOWED_PLACE_ORDER_BODY_KEYS = new Set([
  "quoteId",
  "contactEmail",
  "contactPhone",
  "paymentMethod",
]);
const ALLOWED_INITIATE_PAYMENT_BODY_KEYS = new Set(["checkoutChannel"]);
const ALLOWED_VERIFY_PAYMENT_BODY_KEYS = new Set([
  "attemptId",
  "razorpayOrderId",
  "razorpayPaymentId",
  "razorpaySignature",
]);
const ALLOWED_AUTH_BODY_KEYS_BY_PATH: Readonly<Record<string, ReadonlySet<string>>> = {
  "/api/v1/auth/login": new Set(["email", "password"]),
  "/api/v1/auth/register": new Set(["email", "password", "displayName"]),
  "/api/v1/auth/verify-email": new Set(["token"]),
  "/api/v1/auth/verify-email/resend": new Set(["email"]),
  "/api/v1/auth/password/reset-request": new Set(["email"]),
  "/api/v1/auth/password/reset": new Set(["token", "newPassword"]),
};
const ALLOWED_UPDATE_PROFILE_BODY_KEYS = new Set([
  "displayName",
  "phone",
  "clearPhone",
  "marketingConsent",
]);
const ALLOWED_CREATE_ADDRESS_BODY_KEYS = new Set([
  "recipientName",
  "phone",
  "line1",
  "line2",
  "city",
  "stateCode",
  "postalCode",
  "country",
  "defaultFlag",
]);
const ALLOWED_UPDATE_ADDRESS_BODY_KEYS = new Set([
  "recipientName",
  "phone",
  "line1",
  "line2",
  "clearLine2",
  "city",
  "stateCode",
  "postalCode",
  "country",
  "defaultFlag",
]);
const ALLOWED_TRACKING_CHALLENGE_BODY_KEYS = new Set(["orderNumber", "email"]);
const ALLOWED_TRACKING_VERIFY_BODY_KEYS = new Set(["orderNumber", "email", "code"]);
const ALLOWED_CANCEL_ORDER_BODY_KEYS = new Set(["reason", "items"]);
const ALLOWED_CREATE_RETURN_BODY_KEYS = new Set(["reason", "requestedResolution", "items"]);
const ALLOWED_INITIATE_EVIDENCE_BODY_KEYS = new Set(["contentType", "sizeBytes"]);
const ALLOWED_CREATE_EXCHANGE_BODY_KEYS = new Set([
  "returnItemId",
  "targetVariantId",
  "quantity",
  "addonSelections",
]);
const ALLOWED_SUBMIT_PRIVACY_BODY_KEYS = new Set(["type", "operationKey", "correctionNote"]);
const ACCOUNT_IDEMPOTENT_POST_RE =
  /^\/api\/v1\/account\/(?:orders\/[0-9a-f-]{36}\/cancellation-requests|returns\/orders\/[0-9a-f-]{36}|returns\/[0-9a-f-]{36}\/exchange)$/i;
const ACCOUNT_EVIDENCE_UPLOAD_RE =
  /^\/api\/v1\/account\/returns\/[0-9a-f-]{36}\/evidence\/uploads$/i;
const ACCOUNT_RETURN_CREATE_RE = /^\/api\/v1\/account\/returns\/orders\/[0-9a-f-]{36}$/i;
const ACCOUNT_EXCHANGE_CREATE_RE = /^\/api\/v1\/account\/returns\/[0-9a-f-]{36}\/exchange$/i;
const ACCOUNT_CANCEL_CREATE_RE =
  /^\/api\/v1\/account\/orders\/[0-9a-f-]{36}\/cancellation-requests$/i;

function resolveAllowedAccountBodyKeys(backendPath: string, method: string): ReadonlySet<string> {
  if (backendPath === "/api/v1/account/profile") {
    return ALLOWED_UPDATE_PROFILE_BODY_KEYS;
  }
  if (backendPath === "/api/v1/account/privacy-requests") {
    return ALLOWED_SUBMIT_PRIVACY_BODY_KEYS;
  }
  if (ACCOUNT_CANCEL_CREATE_RE.test(backendPath)) {
    return ALLOWED_CANCEL_ORDER_BODY_KEYS;
  }
  if (ACCOUNT_RETURN_CREATE_RE.test(backendPath)) {
    return ALLOWED_CREATE_RETURN_BODY_KEYS;
  }
  if (ACCOUNT_EVIDENCE_UPLOAD_RE.test(backendPath)) {
    return ALLOWED_INITIATE_EVIDENCE_BODY_KEYS;
  }
  if (ACCOUNT_EXCHANGE_CREATE_RE.test(backendPath)) {
    return ALLOWED_CREATE_EXCHANGE_BODY_KEYS;
  }
  return method === "POST" ? ALLOWED_CREATE_ADDRESS_BODY_KEYS : ALLOWED_UPDATE_ADDRESS_BODY_KEYS;
}
const ALLOWED_CALLBACK_STATUS_VALUES = new Set(["captured", "authorized", "failed"]);
const HEX64_SIGNATURE_RE = /^[0-9a-f]{64}$/i;
const STRICT_UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const SAFE_ORDER_STATUS_LOCATION_RE =
  /^\/api\/v1\/checkout\/orders\/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\/status$/i;

function sanitizePaymentCallbackRedirectLocation(
  rawLocation: string | null,
  expectedOrigin: string,
): string | null {
  if (!rawLocation || rawLocation.trim().length === 0) {
    return null;
  }
  const trimmed = rawLocation.trim();
  if (/[\r\n]/.test(trimmed) || trimmed.startsWith("//")) {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.origin !== expectedOrigin || parsed.username || parsed.password || parsed.hash) {
    return null;
  }
  if (parsed.pathname !== "/checkout/confirmation") {
    return null;
  }

  const cleanParams = new URLSearchParams();
  const orderId = parsed.searchParams.get("orderId")?.trim().toLowerCase() ?? "";
  const attemptId = parsed.searchParams.get("attemptId")?.trim().toLowerCase() ?? "";
  const paymentStatus = parsed.searchParams.get("paymentStatus")?.trim().toLowerCase() ?? "";

  if (
    !STRICT_UUID_RE.test(orderId) ||
    !STRICT_UUID_RE.test(attemptId) ||
    !ALLOWED_CALLBACK_STATUS_VALUES.has(paymentStatus)
  ) {
    return null;
  }

  for (const [key] of parsed.searchParams.entries()) {
    if (key !== "orderId" && key !== "attemptId" && key !== "paymentStatus") {
      return null;
    }
  }

  cleanParams.set("orderId", orderId);
  cleanParams.set("attemptId", attemptId);
  cleanParams.set("paymentStatus", paymentStatus);

  return `${expectedOrigin}/checkout/confirmation?${cleanParams.toString()}`;
}

function baseNoStoreHeaders(): Headers {
  const headers = new Headers();
  headers.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
  headers.set("Cache-Control", "no-store, private, max-age=0");
  headers.set("Pragma", "no-cache");
  headers.set("Vary", "Host, Cookie");
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Referrer-Policy", "strict-origin-when-cross-origin");
  headers.set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()");
  headers.set("X-Frame-Options", "DENY");
  headers.set("Cross-Origin-Resource-Policy", "same-origin");
  headers.set("X-Robots-Tag", "noindex, nofollow");
  return headers;
}

function jsonErrorResponse(
  status: number,
  code: string,
  detail: string,
  extraHeaders?: { readonly setCookies?: readonly string[]; readonly retryAfter?: number },
): Response {
  const headers = baseNoStoreHeaders();
  headers.set("Content-Type", "application/json");
  if (extraHeaders?.retryAfter !== undefined) {
    headers.set("Retry-After", String(extraHeaders.retryAfter));
  }
  if (extraHeaders?.setCookies) {
    for (const cookie of extraHeaders.setCookies) {
      headers.append("Set-Cookie", cookie);
    }
  }
  return new Response(
    JSON.stringify({
      status,
      code,
      detail,
    }),
    { status, headers },
  );
}

async function readBoundedTextBody(
  request: Request,
  maxBytes: number,
): Promise<
  { readonly ok: true; readonly body: string } | { readonly ok: false; readonly response: Response }
> {
  const contentLengthHeader = request.headers.get("content-length");
  if (contentLengthHeader && /^[0-9]+$/.test(contentLengthHeader.trim())) {
    const declared = Number.parseInt(contentLengthHeader.trim(), 10);
    if (declared > maxBytes) {
      return {
        ok: false,
        response: jsonErrorResponse(413, "PAYLOAD_TOO_LARGE", "Request body exceeds maximum size."),
      };
    }
  }

  const buffer = await request.arrayBuffer();
  if (buffer.byteLength > maxBytes) {
    return {
      ok: false,
      response: jsonErrorResponse(413, "PAYLOAD_TOO_LARGE", "Request body exceeds maximum size."),
    };
  }

  return { ok: true, body: new TextDecoder("utf-8").decode(buffer) };
}

/**
 * Handles browser-facing storefront & shopper-auth BFF requests with strict route/method
 * allowlisting, CSRF & Origin enforcement, approved shopper cookie forwarding, HMAC-signed
 * `X-Internal-Tenant-Host`, `cache: "no-store"`, and sanitized response/cookie propagation.
 */
export async function handleStorefrontBffRequest(
  request: Request,
  pathSegments: readonly string[],
  deps: BffProxyDependencies = {},
): Promise<Response> {
  assertServerRuntime("handleStorefrontBffRequest");

  const env = deps.env ?? loadServerStorefrontEnv();
  const reqUrl = new URL(request.url);
  const routeCheck = validatePublicBffRoute(
    request.method,
    pathSegments,
    reqUrl.searchParams,
    env.backendOrigin,
  );
  if (!routeCheck.ok) {
    return jsonErrorResponse(routeCheck.status, routeCheck.code, routeCheck.detail);
  }

  const hostResolution = resolveIncomingStorefrontHost({
    headers: request.headers,
    trustForwardedHost: env.trustForwardedHost,
    trustedProxyHosts: env.trustedProxyHosts,
    baseDomain: env.baseDomain,
  });
  if (!hostResolution.ok) {
    if (hostResolution.reason === "TENANT_OVERRIDE_REJECTED") {
      return jsonErrorResponse(
        403,
        "TENANT_OVERRIDE_REJECTED",
        "Client tenant overrides are forbidden on storefronts.",
      );
    }
    return jsonErrorResponse(404, "STOREFRONT_UNAVAILABLE", "Storefront is unavailable.");
  }

  if (!env.internalHmacSecret) {
    return jsonErrorResponse(
      503,
      "STOREFRONT_CONFIGURATION_UNAVAILABLE",
      "Storefront service configuration is incomplete.",
    );
  }

  const scheme = resolveRequestScheme(request.url, request.headers, env.trustForwardedHost);
  const expectedOrigin = buildExpectedStorefrontOrigin(
    scheme,
    hostResolution.host,
    hostResolution.port,
  );
  const hostWithPort = hostResolution.port
    ? `${hostResolution.host}:${hostResolution.port}`
    : hostResolution.host;

  let csrfHeaderToken: string | null = null;
  let validatedIfMatch: string | null = null;
  let validatedIdempotencyKey: string | null = null;
  let bodyText: string | undefined;

  if (routeCheck.category === "storefrontPreview") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    if (!contentType.includes("application/json")) {
      return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
    }
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    if (bodyRead.body.trim().length === 0) {
      return jsonErrorResponse(
        400,
        "INVALID_REQUEST_BODY",
        "Configuration preview payload is required.",
      );
    }
    bodyText = bodyRead.body;
  } else if (routeCheck.category === "cartMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    const ifMatchCheck = extractValidatedIfMatchHeader(request.headers);
    if (routeCheck.method === "PATCH") {
      if (!ifMatchCheck.present || !ifMatchCheck.valid) {
        return jsonErrorResponse(
          412,
          "PRECONDITION_FAILED",
          "Valid numeric If-Match ETag header is required.",
        );
      }
      validatedIfMatch = ifMatchCheck.value;
    } else if (routeCheck.method === "DELETE" && ifMatchCheck.present) {
      if (!ifMatchCheck.valid) {
        return jsonErrorResponse(
          412,
          "PRECONDITION_FAILED",
          "If-Match header must contain a valid numeric ETag version.",
        );
      }
      validatedIfMatch = ifMatchCheck.value;
    }

    if (routeCheck.maxBodyBytes > 0) {
      const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
      if (!contentType.includes("application/json")) {
        return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
      }
      const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
      if (!bodyRead.ok) {
        return bodyRead.response;
      }
      if (bodyRead.body.trim().length === 0) {
        return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Request payload is required.");
      }
      bodyText = bodyRead.body;
    }
  } else if (routeCheck.category === "checkoutOrderMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    const idempotencyCheck = extractValidatedIdempotencyKeyHeader(request.headers);
    if (!idempotencyCheck.present) {
      return jsonErrorResponse(422, "VALIDATION_FAILED", "Idempotency-Key header is required.");
    }
    if (!idempotencyCheck.valid || !idempotencyCheck.value) {
      return jsonErrorResponse(
        422,
        "VALIDATION_FAILED",
        "Idempotency-Key must be 1..128 printable ASCII characters without spaces.",
      );
    }
    validatedIdempotencyKey = idempotencyCheck.value;
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    if (!contentType.includes("application/json")) {
      return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
    }
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    if (bodyRead.body.trim().length === 0) {
      return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Order request payload is required.");
    }
    let parsedOrderBody: unknown;
    try {
      parsedOrderBody = JSON.parse(bodyRead.body) as unknown;
    } catch {
      return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Order request must be valid JSON.");
    }
    if (
      typeof parsedOrderBody !== "object" ||
      parsedOrderBody === null ||
      Array.isArray(parsedOrderBody)
    ) {
      return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Order request must be a JSON object.");
    }
    const orderRecord = parsedOrderBody as Record<string, unknown>;
    for (const key of Object.keys(orderRecord)) {
      if (!ALLOWED_PLACE_ORDER_BODY_KEYS.has(key)) {
        return jsonErrorResponse(
          400,
          "UNEXPECTED_REQUEST_FIELD",
          `Unexpected field in order placement request: ${key}`,
        );
      }
    }
    if (typeof orderRecord.quoteId !== "string" || !STRICT_UUID_RE.test(orderRecord.quoteId)) {
      return jsonErrorResponse(422, "VALIDATION_FAILED", "Valid quoteId UUID is required.");
    }
    if (
      orderRecord.paymentMethod !== undefined &&
      orderRecord.paymentMethod !== null &&
      orderRecord.paymentMethod !== "PREPAID" &&
      orderRecord.paymentMethod !== "COD"
    ) {
      return jsonErrorResponse(422, "VALIDATION_FAILED", "Unsupported payment method.");
    }
    bodyText = bodyRead.body;
  } else if (routeCheck.category === "paymentInitiationMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    const idempotencyCheck = extractValidatedIdempotencyKeyHeader(request.headers);
    if (!idempotencyCheck.present) {
      return jsonErrorResponse(422, "VALIDATION_FAILED", "Idempotency-Key header is required.");
    }
    if (!idempotencyCheck.valid || !idempotencyCheck.value) {
      return jsonErrorResponse(
        422,
        "VALIDATION_FAILED",
        "Idempotency-Key must be 1..128 printable ASCII characters without spaces.",
      );
    }
    validatedIdempotencyKey = idempotencyCheck.value;
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    if (bodyRead.body.trim().length > 0) {
      if (!contentType.includes("application/json")) {
        return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
      }
      let parsedInitBody: unknown;
      try {
        parsedInitBody = JSON.parse(bodyRead.body) as unknown;
      } catch {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Payment initiation body must be valid JSON.",
        );
      }
      if (
        typeof parsedInitBody !== "object" ||
        parsedInitBody === null ||
        Array.isArray(parsedInitBody)
      ) {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Payment initiation body must be a JSON object.",
        );
      }
      for (const key of Object.keys(parsedInitBody as Record<string, unknown>)) {
        if (!ALLOWED_INITIATE_PAYMENT_BODY_KEYS.has(key)) {
          return jsonErrorResponse(
            400,
            "UNEXPECTED_REQUEST_FIELD",
            `Unexpected field in payment initiation request: ${key}`,
          );
        }
      }
      bodyText = bodyRead.body;
    }
  } else if (routeCheck.category === "paymentVerificationMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    if (!contentType.includes("application/json")) {
      return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
    }
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    if (bodyRead.body.trim().length === 0) {
      return jsonErrorResponse(
        400,
        "INVALID_REQUEST_BODY",
        "Payment verification payload is required.",
      );
    }
    let parsedVerifyBody: unknown;
    try {
      parsedVerifyBody = JSON.parse(bodyRead.body) as unknown;
    } catch {
      return jsonErrorResponse(
        400,
        "INVALID_REQUEST_BODY",
        "Payment verification payload must be valid JSON.",
      );
    }
    if (
      typeof parsedVerifyBody !== "object" ||
      parsedVerifyBody === null ||
      Array.isArray(parsedVerifyBody)
    ) {
      return jsonErrorResponse(
        400,
        "INVALID_REQUEST_BODY",
        "Payment verification payload must be a JSON object.",
      );
    }
    const rec = parsedVerifyBody as Record<string, unknown>;
    for (const key of Object.keys(rec)) {
      if (!ALLOWED_VERIFY_PAYMENT_BODY_KEYS.has(key)) {
        return jsonErrorResponse(
          400,
          "UNEXPECTED_REQUEST_FIELD",
          `Unexpected field in payment verification request: ${key}`,
        );
      }
    }
    if (
      typeof rec.attemptId !== "string" ||
      !STRICT_UUID_RE.test(rec.attemptId) ||
      typeof rec.razorpayOrderId !== "string" ||
      rec.razorpayOrderId.trim().length === 0 ||
      rec.razorpayOrderId.trim().length > 128 ||
      typeof rec.razorpayPaymentId !== "string" ||
      rec.razorpayPaymentId.trim().length === 0 ||
      rec.razorpayPaymentId.trim().length > 128 ||
      typeof rec.razorpaySignature !== "string" ||
      !HEX64_SIGNATURE_RE.test(rec.razorpaySignature.trim())
    ) {
      return jsonErrorResponse(
        422,
        "VALIDATION_FAILED",
        "Valid attemptId, razorpayOrderId, razorpayPaymentId, and 64-char razorpaySignature are required.",
      );
    }
    bodyText = bodyRead.body;
  } else if (routeCheck.category === "paymentCallbackRedirect") {
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    if (!contentType.includes("application/x-www-form-urlencoded")) {
      return jsonErrorResponse(
        415,
        "UNSUPPORTED_MEDIA_TYPE",
        "Payment callback must use application/x-www-form-urlencoded.",
      );
    }
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    if (bodyRead.body.trim().length === 0) {
      return jsonErrorResponse(
        400,
        "INVALID_REQUEST_BODY",
        "Payment callback form body is required.",
      );
    }
    bodyText = bodyRead.body;
  } else if (routeCheck.category === "checkoutQuoteMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    if (!contentType.includes("application/json")) {
      return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
    }
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    if (bodyRead.body.trim().length === 0) {
      return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Request payload is required.");
    }
    bodyText = bodyRead.body;
  } else if (routeCheck.category === "shopperAccountMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    if (routeCheck.method === "PATCH") {
      const ifMatchCheck = extractValidatedIfMatchHeader(request.headers);
      if (!ifMatchCheck.present || !ifMatchCheck.valid) {
        return jsonErrorResponse(
          412,
          "PRECONDITION_FAILED",
          "Valid numeric If-Match ETag header is required.",
        );
      }
      validatedIfMatch = ifMatchCheck.value;
    }
    if (routeCheck.method === "POST" && ACCOUNT_IDEMPOTENT_POST_RE.test(routeCheck.backendPath)) {
      const idempotencyCheck = extractValidatedIdempotencyKeyHeader(request.headers);
      if (!idempotencyCheck.present) {
        return jsonErrorResponse(422, "VALIDATION_FAILED", "Idempotency-Key header is required.");
      }
      if (!idempotencyCheck.valid || !idempotencyCheck.value) {
        return jsonErrorResponse(
          422,
          "VALIDATION_FAILED",
          "Idempotency-Key must be 1..128 printable ASCII characters without spaces.",
        );
      }
      validatedIdempotencyKey = idempotencyCheck.value;
    }
    if (routeCheck.maxBodyBytes > 0) {
      const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
      if (!contentType.includes("application/json")) {
        return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
      }
      const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
      if (!bodyRead.ok) {
        return bodyRead.response;
      }
      if (bodyRead.body.trim().length === 0) {
        return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Request payload is required.");
      }
      let parsedAccountBody: unknown;
      try {
        parsedAccountBody = JSON.parse(bodyRead.body) as unknown;
      } catch {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Account request must be valid JSON.",
        );
      }
      if (
        typeof parsedAccountBody !== "object" ||
        parsedAccountBody === null ||
        Array.isArray(parsedAccountBody)
      ) {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Account request must be a JSON object.",
        );
      }
      const allowedKeys = resolveAllowedAccountBodyKeys(routeCheck.backendPath, routeCheck.method);
      for (const key of Object.keys(parsedAccountBody as Record<string, unknown>)) {
        if (!allowedKeys.has(key)) {
          return jsonErrorResponse(
            400,
            "UNEXPECTED_REQUEST_FIELD",
            `Unexpected field in account request: ${key}`,
          );
        }
      }
      bodyText = bodyRead.body;
    }
  } else if (routeCheck.category === "guestTrackingMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }
    const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
    if (!contentType.includes("application/json")) {
      return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
    }
    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    let parsedTrackBody: unknown;
    try {
      parsedTrackBody = JSON.parse(bodyRead.body) as unknown;
    } catch {
      return jsonErrorResponse(400, "INVALID_REQUEST_BODY", "Tracking request must be valid JSON.");
    }
    if (
      typeof parsedTrackBody !== "object" ||
      parsedTrackBody === null ||
      Array.isArray(parsedTrackBody)
    ) {
      return jsonErrorResponse(
        400,
        "INVALID_REQUEST_BODY",
        "Tracking request must be a JSON object.",
      );
    }
    const allowedTrackKeys =
      routeCheck.backendPath === "/api/v1/track/challenges"
        ? ALLOWED_TRACKING_CHALLENGE_BODY_KEYS
        : ALLOWED_TRACKING_VERIFY_BODY_KEYS;
    for (const key of Object.keys(parsedTrackBody as Record<string, unknown>)) {
      if (!allowedTrackKeys.has(key)) {
        return jsonErrorResponse(
          400,
          "UNEXPECTED_REQUEST_FIELD",
          `Unexpected field in tracking request: ${key}`,
        );
      }
    }
    bodyText = bodyRead.body;
  } else if (routeCheck.category === "authMutation") {
    const originCheck = validateStorefrontMutationOrigin(request.headers, expectedOrigin);
    if (!originCheck.ok) {
      return jsonErrorResponse(403, originCheck.code, originCheck.detail);
    }
    csrfHeaderToken = extractCsrfHeaderToken(request.headers);
    if (!csrfHeaderToken) {
      return jsonErrorResponse(403, "CSRF_INVALID", "Missing or invalid CSRF token.");
    }

    const bodyRead = await readBoundedTextBody(request, routeCheck.maxBodyBytes);
    if (!bodyRead.ok) {
      return bodyRead.response;
    }
    const allowedAuthKeys = ALLOWED_AUTH_BODY_KEYS_BY_PATH[routeCheck.backendPath];
    if (allowedAuthKeys) {
      if (bodyRead.body.trim().length === 0) {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Authentication request payload is required.",
        );
      }
      const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
      if (!contentType.includes("application/json")) {
        return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
      }
      let parsedAuthBody: unknown;
      try {
        parsedAuthBody = JSON.parse(bodyRead.body) as unknown;
      } catch {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Authentication request must be valid JSON.",
        );
      }
      if (
        typeof parsedAuthBody !== "object" ||
        parsedAuthBody === null ||
        Array.isArray(parsedAuthBody)
      ) {
        return jsonErrorResponse(
          400,
          "INVALID_REQUEST_BODY",
          "Authentication request must be a JSON object.",
        );
      }
      for (const key of Object.keys(parsedAuthBody as Record<string, unknown>)) {
        if (!allowedAuthKeys.has(key)) {
          return jsonErrorResponse(
            400,
            "UNEXPECTED_REQUEST_FIELD",
            `Unexpected field in authentication request: ${key}`,
          );
        }
      }
      bodyText = bodyRead.body;
    } else if (bodyRead.body.length > 0) {
      const contentType = (request.headers.get("content-type") ?? "").toLowerCase();
      if (!contentType.includes("application/json")) {
        return jsonErrorResponse(415, "UNSUPPORTED_MEDIA_TYPE", "JSON content type is required.");
      }
      bodyText = bodyRead.body;
    }
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: routeCheck.method,
    requestUriPath: routeCheck.backendPath,
    host: hostResolution.host,
    nowMs: deps.nowMs,
  });

  const outboundHeaders = stripSpoofedInternalHeaders(request.headers);
  if (!outboundHeaders.has("x-request-id")) {
    outboundHeaders.set("x-request-id", crypto.randomUUID());
  }
  for (const [key, value] of Object.entries(signed.headers)) {
    outboundHeaders.set(key, value);
  }
  // Preserve incoming port on X-Internal-Tenant-Host + scheme for backend Origin parity
  outboundHeaders.set("X-Internal-Tenant-Host", hostWithPort);
  outboundHeaders.set("X-Forwarded-Proto", scheme);

  const isAuthRoute = routeCheck.category === "authRead" || routeCheck.category === "authMutation";
  const isCartRoute = routeCheck.category === "cartRead" || routeCheck.category === "cartMutation";
  const isCheckoutOrAccountRoute =
    routeCheck.category === "checkoutQuoteMutation" ||
    routeCheck.category === "checkoutOrderMutation" ||
    routeCheck.category === "checkoutOrderRead" ||
    routeCheck.category === "paymentInitiationMutation" ||
    routeCheck.category === "paymentVerificationMutation" ||
    routeCheck.category === "paymentCallbackRedirect" ||
    routeCheck.category === "shopperAccountRead" ||
    routeCheck.category === "shopperAccountMutation" ||
    routeCheck.category === "guestTrackingRead" ||
    routeCheck.category === "guestTrackingMutation";
  const isCredentialedRoute = isAuthRoute || isCartRoute || isCheckoutOrAccountRoute;
  const rawIncomingCookie = request.headers.get("cookie");
  const hadSessionCookie = hasShopperSessionCookie(rawIncomingCookie);

  if (routeCheck.category === "storefrontPreview") {
    outboundHeaders.set("Origin", expectedOrigin);
    outboundHeaders.set("Content-Type", "application/json");
  } else if (routeCheck.category === "paymentCallbackRedirect") {
    const approvedCookieHeader = buildApprovedShopperCookieHeader(rawIncomingCookie);
    if (approvedCookieHeader) {
      outboundHeaders.set("Cookie", approvedCookieHeader);
    }
    outboundHeaders.set("Content-Type", "application/x-www-form-urlencoded");
  } else if (isCredentialedRoute) {
    const approvedCookieHeader = buildApprovedShopperCookieHeader(rawIncomingCookie);
    if (approvedCookieHeader) {
      outboundHeaders.set("Cookie", approvedCookieHeader);
    }
    if (
      routeCheck.category === "authMutation" ||
      routeCheck.category === "cartMutation" ||
      routeCheck.category === "checkoutQuoteMutation" ||
      routeCheck.category === "checkoutOrderMutation" ||
      routeCheck.category === "paymentInitiationMutation" ||
      routeCheck.category === "paymentVerificationMutation" ||
      routeCheck.category === "shopperAccountMutation" ||
      routeCheck.category === "guestTrackingMutation"
    ) {
      outboundHeaders.set("Origin", expectedOrigin);
      if (csrfHeaderToken) {
        outboundHeaders.set("X-CSRF-Token", csrfHeaderToken);
      }
      if (validatedIfMatch) {
        outboundHeaders.set("If-Match", validatedIfMatch);
      }
      if (validatedIdempotencyKey) {
        outboundHeaders.set("Idempotency-Key", validatedIdempotencyKey);
      }
      if (bodyText !== undefined) {
        outboundHeaders.set("Content-Type", "application/json");
      }
    }
  }

  const fetchFn = deps.fetchImpl ?? fetch;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), env.requestTimeoutMs);

  try {
    const upstream = await fetchFn(routeCheck.targetUrl, {
      method: routeCheck.method,
      headers: outboundHeaders,
      body: bodyText,
      cache: "no-store",
      redirect: "manual",
      signal: controller.signal,
    });

    const sanitizedSetCookies = isCredentialedRoute
      ? extractSanitizedSetCookies(upstream.headers, { forceSecure: scheme === "https" })
      : [];
    const isAccountRoute =
      routeCheck.category === "shopperAccountRead" ||
      routeCheck.category === "shopperAccountMutation";
    const safeEtag =
      isCartRoute || isAccountRoute ? sanitizeUpstreamEtag(upstream.headers.get("etag")) : null;

    if (routeCheck.category === "paymentCallbackRedirect" && upstream.status === 303) {
      const safeRedirectUrl = sanitizePaymentCallbackRedirectLocation(
        upstream.headers.get("location"),
        expectedOrigin,
      );
      if (!safeRedirectUrl) {
        return jsonErrorResponse(
          502,
          "UNSAFE_UPSTREAM_REDIRECT",
          "Payment callback redirect destination failed origin verification.",
        );
      }
      const resHeaders = baseNoStoreHeaders();
      resHeaders.set("Location", safeRedirectUrl);
      for (const cookie of sanitizedSetCookies) {
        resHeaders.append("Set-Cookie", cookie);
      }
      return new Response(null, { status: 303, headers: resHeaders });
    }

    if (upstream.status >= 300 && upstream.status < 400) {
      return jsonErrorResponse(
        502,
        "UPSTREAM_REDIRECT_REJECTED",
        "Upstream storefront response is invalid.",
      );
    }

    if (upstream.status === 204) {
      const resHeaders = baseNoStoreHeaders();
      for (const cookie of sanitizedSetCookies) {
        resHeaders.append("Set-Cookie", cookie);
      }
      return new Response(null, { status: 204, headers: resHeaders });
    }

    if (
      routeCheck.category === "storefrontPreview" ||
      routeCheck.category === "storefrontServiceability"
    ) {
      const upstreamType = upstream.headers.get("content-type");
      const rawBodyText = await upstream.text();
      let parsedJson: unknown = null;
      if (isJsonMediaType(upstreamType) && rawBodyText.length > 0) {
        try {
          parsedJson = JSON.parse(rawBodyText) as unknown;
        } catch {
          parsedJson = null;
        }
      }
      if (!upstream.ok) {
        const normalized = normalizeProblemDetails(upstream.status, parsedJson, upstream.headers);
        const resHeaders = baseNoStoreHeaders();
        resHeaders.set("Content-Type", "application/json");
        if (normalized.retryAfterSeconds !== undefined) {
          resHeaders.set("Retry-After", String(normalized.retryAfterSeconds));
        }
        const statusOut = upstream.status >= 500 ? 502 : normalized.status;
        return new Response(JSON.stringify(normalized.toSafeSummary()), {
          status: statusOut,
          headers: resHeaders,
        });
      }
      if (!isJsonMediaType(upstreamType) || parsedJson === null) {
        return jsonErrorResponse(
          502,
          "UNEXPECTED_UPSTREAM_RESPONSE",
          "Unexpected upstream response format.",
        );
      }
      const resHeaders = baseNoStoreHeaders();
      resHeaders.set("Content-Type", "application/json");
      return new Response(rawBodyText, { status: 200, headers: resHeaders });
    }

    if (routeCheck.category === "storefrontRead") {
      if (upstream.status === 403 || upstream.status === 404 || upstream.status === 422) {
        return jsonErrorResponse(
          404,
          "STOREFRONT_UNAVAILABLE",
          "Requested storefront resource is unavailable.",
        );
      }
      if (upstream.status >= 500) {
        return jsonErrorResponse(
          502,
          "UPSTREAM_ERROR",
          "Storefront service is temporarily unavailable.",
        );
      }
      if (!upstream.ok) {
        return jsonErrorResponse(
          upstream.status,
          "STOREFRONT_REQUEST_FAILED",
          "Unable to fulfill storefront request.",
        );
      }

      const resHeaders = baseNoStoreHeaders();
      if (routeCheck.responseMode === "media") {
        const upstreamType = (upstream.headers.get("content-type") ?? "")
          .split(";")[0]!
          .trim()
          .toLowerCase();
        if (!ALLOWED_MEDIA_CONTENT_TYPES.has(upstreamType)) {
          return jsonErrorResponse(
            502,
            "UNSAFE_MEDIA_CONTENT_TYPE",
            "Unsupported media content type.",
          );
        }
        resHeaders.set("Content-Type", upstreamType);
        resHeaders.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        // Public catalog media is immutable-by-UUID per tenant Host; keep it private (never shared CDN)
        // with a short 60s browser TTL to avoid duplicate fetches on PDP thumbnails and repeat navigation.
        resHeaders.set("Cache-Control", "private, max-age=60");
        resHeaders.delete("Pragma");
        resHeaders.set("Vary", "Host");
        resHeaders.delete("X-Robots-Tag");
        const bodyBytes = await upstream.arrayBuffer();
        return new Response(bodyBytes, { status: 200, headers: resHeaders });
      }

      const upstreamType = upstream.headers.get("content-type");
      if (!isJsonMediaType(upstreamType)) {
        return jsonErrorResponse(
          502,
          "UNEXPECTED_UPSTREAM_RESPONSE",
          "Unexpected upstream response format.",
        );
      }

      const text = await upstream.text();
      resHeaders.set("Content-Type", "application/json");
      return new Response(text, { status: 200, headers: resHeaders });
    }

    // Shopper Auth read/mutation response handling
    const upstreamType = upstream.headers.get("content-type");
    const rawBodyText = await upstream.text();
    let parsedJson: unknown = null;
    if (isJsonMediaType(upstreamType) && rawBodyText.length > 0) {
      try {
        parsedJson = JSON.parse(rawBodyText) as unknown;
      } catch {
        parsedJson = null;
      }
    }

    if (!upstream.ok) {
      const normalized = normalizeProblemDetails(upstream.status, parsedJson, upstream.headers);
      const resHeaders = baseNoStoreHeaders();
      resHeaders.set("Content-Type", "application/json");
      if (normalized.retryAfterSeconds !== undefined) {
        resHeaders.set("Retry-After", String(normalized.retryAfterSeconds));
      }
      for (const cookie of sanitizedSetCookies) {
        resHeaders.append("Set-Cookie", cookie);
      }
      const statusOut = upstream.status >= 500 ? 502 : normalized.status;
      return new Response(JSON.stringify(normalized.toSafeSummary()), {
        status: statusOut,
        headers: resHeaders,
      });
    }

    if (!isJsonMediaType(upstreamType) || parsedJson === null) {
      return jsonErrorResponse(
        502,
        "UNEXPECTED_UPSTREAM_RESPONSE",
        "Unexpected upstream response format.",
      );
    }

    const resHeaders = baseNoStoreHeaders();
    resHeaders.set("Content-Type", "application/json");
    if (safeEtag) {
      resHeaders.set("ETag", safeEtag);
    }
    if (routeCheck.category === "checkoutOrderMutation") {
      const upstreamLocation = upstream.headers.get("location")?.trim() ?? "";
      if (SAFE_ORDER_STATUS_LOCATION_RE.test(upstreamLocation)) {
        resHeaders.set("Location", upstreamLocation);
      }
    }
    for (const cookie of sanitizedSetCookies) {
      resHeaders.append("Set-Cookie", cookie);
    }

    const successStatus =
      upstream.status === 201 || upstream.status === 202 ? upstream.status : 200;

    // If GET /api/v1/auth/session received a stale/invalid session cookie and backend confirmed unauthenticated,
    // clear stale cookies on the browser response.
    if (
      routeCheck.backendPath === "/api/v1/auth/session" &&
      hadSessionCookie &&
      typeof (parsedJson as { authenticated?: unknown }).authenticated === "boolean" &&
      (parsedJson as { authenticated: boolean }).authenticated === false &&
      sanitizedSetCookies.length === 0
    ) {
      for (const clearCookie of buildClearShopperSessionSetCookies(scheme === "https")) {
        resHeaders.append("Set-Cookie", clearCookie);
      }
    }

    return new Response(rawBodyText, { status: successStatus, headers: resHeaders });
  } catch (error) {
    const normalized = normalizeTransportFailure(error);
    return jsonErrorResponse(normalized.status, normalized.code, normalized.detail);
  } finally {
    clearTimeout(timer);
  }
}
