import { assertServerRuntime } from "../config/env.server";

assertServerRuntime("apps/storefront/src/lib/tenant/proxy-policy");

export type ProxyPolicyRejectionStatus = 400 | 403 | 404 | 405;

export type ProxyRouteRejection = {
  readonly ok: false;
  readonly status: ProxyPolicyRejectionStatus;
  readonly code: string;
  readonly detail: string;
};

export type ProxyRouteCategory =
  | "storefrontRead"
  | "storefrontServiceability"
  | "storefrontPreview"
  | "authRead"
  | "authMutation"
  | "cartRead"
  | "cartMutation"
  | "checkoutQuoteMutation"
  | "checkoutOrderMutation"
  | "checkoutOrderRead"
  | "paymentInitiationMutation"
  | "paymentVerificationMutation"
  | "paymentCallbackRedirect"
  | "shopperAccountRead"
  | "shopperAccountMutation"
  | "guestTrackingRead"
  | "guestTrackingMutation";

export type ProxyHttpMethod = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

export type ProxyRouteValidationResult =
  | {
      readonly ok: true;
      readonly method: ProxyHttpMethod;
      readonly category: ProxyRouteCategory;
      readonly backendPath: string;
      readonly backendQuery: string;
      readonly targetUrl: string;
      readonly responseMode: "json" | "media";
      readonly maxBodyBytes: number;
    }
  | ProxyRouteRejection;

const SLUG_RE = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const PRODUCTS_QUERY_KEYS = new Set([
  "q",
  "category",
  "collection",
  "attr",
  "minPrice",
  "maxPrice",
  "sort",
  "cursor",
  "limit",
  "availability",
  "inStock",
]);
const PAGINATED_QUERY_KEYS = new Set(["cursor", "limit"]);
const INVOICE_QUERY_KEYS = new Set(["shipmentId"]);
const SUGGEST_QUERY_KEYS = new Set(["q", "limit"]);
const SERVICEABILITY_QUERY_KEYS = new Set(["postalCode"]);
const EMPTY_QUERY_KEYS = new Set<string>();

const FORBIDDEN_PREFIXES = [
  "v1/merchant",
  "v1/platform",
  "v1/internal",
  "v1/webhooks",
  "actuator",
  "internal",
];

function reject(
  status: ProxyPolicyRejectionStatus,
  code: string,
  detail: string,
): ProxyRouteRejection {
  return { ok: false, status, code, detail };
}

function hasUnsafeSegmentCharacters(rawSegment: string): boolean {
  if (!rawSegment || rawSegment.length > 200) {
    return true;
  }
  const lower = rawSegment.toLowerCase();
  if (
    lower.includes("..") ||
    lower.includes("\\") ||
    lower.includes("/") ||
    lower.includes("%2e") ||
    lower.includes("%2f") ||
    lower.includes("%5c") ||
    lower.includes("://") ||
    lower.includes("#") ||
    lower.includes("@") ||
    lower.includes("?")
  ) {
    return true;
  }
  try {
    const decoded = decodeURIComponent(rawSegment);
    if (
      decoded.includes("..") ||
      decoded.includes("\\") ||
      decoded.includes("/") ||
      decoded.includes("#") ||
      decoded.includes("?")
    ) {
      return true;
    }
  } catch {
    return true;
  }
  return false;
}

function validateAllowedQuery(
  searchParams: URLSearchParams,
  allowedKeys: ReadonlySet<string>,
): { readonly ok: true; readonly queryString: string } | ProxyRouteRejection {
  const sanitized = new URLSearchParams();
  for (const [key, value] of searchParams.entries()) {
    if (key.toLowerCase() === "tenantid" || key.toLowerCase() === "tenant_id") {
      return reject(403, "TENANT_OVERRIDE_REJECTED", "Tenant override parameters are forbidden.");
    }
    if (!allowedKeys.has(key)) {
      return reject(400, "UNSUPPORTED_QUERY_PARAMETER", `Unsupported query parameter: ${key}`);
    }
    if (value.length > 512) {
      return reject(400, "QUERY_PARAMETER_TOO_LONG", "Query parameter exceeds length limit.");
    }
    sanitized.append(key, value);
  }
  return { ok: true, queryString: sanitized.toString() };
}

/**
 * Validates incoming `/api/...` route segments, HTTP method, query parameters, and backend
 * destination URL strictly against the Stage 8A.4 allowlist:
 * - Public anonymous storefront GET routes
 * - Narrowly scoped shopper auth routes: GET /api/v1/auth/{csrf,session}, POST /api/v1/auth/{login,logout}
 */
export function validatePublicBffRoute(
  method: string,
  pathSegments: readonly string[],
  searchParams: URLSearchParams,
  backendOrigin: string,
): ProxyRouteValidationResult {
  assertServerRuntime("validatePublicBffRoute");

  const normalizedMethod = method.trim().toUpperCase();
  for (const segment of pathSegments) {
    if (hasUnsafeSegmentCharacters(segment)) {
      return reject(400, "INVALID_PROXY_PATH", "Invalid request path segment.");
    }
  }

  const joined = pathSegments.join("/");
  const lowerJoined = joined.toLowerCase();
  for (const forbidden of FORBIDDEN_PREFIXES) {
    if (lowerJoined === forbidden || lowerJoined.startsWith(`${forbidden}/`)) {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested API route family is not permitted.");
    }
  }

  if (pathSegments.length < 2 || pathSegments[0] !== "v1") {
    return reject(404, "PROXY_ROUTE_NOT_FOUND", "Unknown storefront API route.");
  }

  const namespace = pathSegments[1];
  const sub = pathSegments.slice(2);

  let expectedMethod: ProxyHttpMethod;
  let category: ProxyRouteCategory;
  let backendPath: string;
  let allowedQueryKeys = EMPTY_QUERY_KEYS;
  let responseMode: "json" | "media" = "json";
  let maxBodyBytes = 0;

  if (namespace === "cart") {
    if (sub.length === 0) {
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "cartRead";
        backendPath = "/api/v1/cart";
      } else if (normalizedMethod === "DELETE") {
        expectedMethod = "DELETE";
        category = "cartMutation";
        backendPath = "/api/v1/cart";
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 1 && sub[0] === "items") {
      expectedMethod = "POST";
      category = "cartMutation";
      backendPath = "/api/v1/cart/items";
      maxBodyBytes = 16_384;
    } else if (sub.length === 2 && sub[0] === "items") {
      const itemId = sub[1]!;
      if (!UUID_RE.test(itemId)) {
        return reject(400, "INVALID_CART_ITEM_ID", "Invalid cart item identifier.");
      }
      if (normalizedMethod === "PATCH") {
        expectedMethod = "PATCH";
        category = "cartMutation";
        backendPath = `/api/v1/cart/items/${itemId.toLowerCase()}`;
        maxBodyBytes = 4_096;
      } else if (normalizedMethod === "DELETE") {
        expectedMethod = "DELETE";
        category = "cartMutation";
        backendPath = `/api/v1/cart/items/${itemId.toLowerCase()}`;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 1 && sub[0] === "coupon") {
      if (normalizedMethod === "PUT") {
        expectedMethod = "PUT";
        category = "cartMutation";
        backendPath = "/api/v1/cart/coupon";
        maxBodyBytes = 1_024;
      } else if (normalizedMethod === "DELETE") {
        expectedMethod = "DELETE";
        category = "cartMutation";
        backendPath = "/api/v1/cart/coupon";
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 1 && sub[0] === "merge") {
      expectedMethod = "POST";
      category = "cartMutation";
      backendPath = "/api/v1/cart/merge";
      maxBodyBytes = 0;
    } else {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested cart route is not permitted.");
    }
  } else if (namespace === "checkout") {
    if (sub.length === 1 && sub[0] === "quote") {
      expectedMethod = "POST";
      category = "checkoutQuoteMutation";
      backendPath = "/api/v1/checkout/quote";
      maxBodyBytes = 16_384;
    } else if (sub.length === 1 && sub[0] === "orders") {
      expectedMethod = "POST";
      category = "checkoutOrderMutation";
      backendPath = "/api/v1/checkout/orders";
      maxBodyBytes = 4_096;
    } else if (sub.length === 3 && sub[0] === "orders" && sub[2] === "status") {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "GET";
      category = "checkoutOrderRead";
      backendPath = `/api/v1/checkout/orders/${orderId.toLowerCase()}/status`;
    } else if (sub.length === 3 && sub[0] === "orders" && sub[2] === "payment-attempts") {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "POST";
      category = "paymentInitiationMutation";
      backendPath = `/api/v1/checkout/orders/${orderId.toLowerCase()}/payment-attempts`;
      maxBodyBytes = 1_024;
    } else {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested checkout route is not permitted.");
    }
  } else if (namespace === "payments") {
    if (sub.length === 1 && sub[0] === "verify") {
      expectedMethod = "POST";
      category = "paymentVerificationMutation";
      backendPath = "/api/v1/payments/verify";
      maxBodyBytes = 4_096;
    } else if (sub.length === 2 && sub[0] === "callback") {
      const attemptId = sub[1]!;
      if (!UUID_RE.test(attemptId)) {
        return reject(400, "INVALID_PAYMENT_ATTEMPT_ID", "Invalid payment attempt identifier.");
      }
      expectedMethod = "POST";
      category = "paymentCallbackRedirect";
      backendPath = `/api/v1/payments/callback/${attemptId.toLowerCase()}`;
      maxBodyBytes = 16_384;
    } else {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested payment route is not permitted.");
    }
  } else if (namespace === "account") {
    if (sub.length === 1 && sub[0] === "profile") {
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = "/api/v1/account/profile";
      } else if (normalizedMethod === "PATCH") {
        expectedMethod = "PATCH";
        category = "shopperAccountMutation";
        backendPath = "/api/v1/account/profile";
        maxBodyBytes = 4_096;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 1 && sub[0] === "addresses") {
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = "/api/v1/account/addresses";
      } else if (normalizedMethod === "POST") {
        expectedMethod = "POST";
        category = "shopperAccountMutation";
        backendPath = "/api/v1/account/addresses";
        maxBodyBytes = 8_192;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 2 && sub[0] === "addresses") {
      const addressId = sub[1]!;
      if (!UUID_RE.test(addressId)) {
        return reject(400, "INVALID_ADDRESS_ID", "Invalid address identifier.");
      }
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = `/api/v1/account/addresses/${addressId.toLowerCase()}`;
      } else if (normalizedMethod === "PATCH") {
        expectedMethod = "PATCH";
        category = "shopperAccountMutation";
        backendPath = `/api/v1/account/addresses/${addressId.toLowerCase()}`;
        maxBodyBytes = 8_192;
      } else if (normalizedMethod === "DELETE") {
        expectedMethod = "DELETE";
        category = "shopperAccountMutation";
        backendPath = `/api/v1/account/addresses/${addressId.toLowerCase()}`;
        maxBodyBytes = 0;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 1 && sub[0] === "orders") {
      expectedMethod = "GET";
      category = "shopperAccountRead";
      backendPath = "/api/v1/account/orders";
      allowedQueryKeys = PAGINATED_QUERY_KEYS;
    } else if (sub.length === 2 && sub[0] === "orders") {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "GET";
      category = "shopperAccountRead";
      backendPath = `/api/v1/account/orders/${orderId.toLowerCase()}`;
    } else if (
      sub.length === 3 &&
      sub[0] === "orders" &&
      (sub[2] === "shipments" ||
        sub[2] === "payments" ||
        sub[2] === "invoice" ||
        sub[2] === "invoices" ||
        sub[2] === "credit-notes")
    ) {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "GET";
      category = "shopperAccountRead";
      backendPath = `/api/v1/account/orders/${orderId.toLowerCase()}/${sub[2]}`;
      if (sub[2] === "invoice") {
        allowedQueryKeys = INVOICE_QUERY_KEYS;
      }
    } else if (sub.length === 3 && sub[0] === "orders" && sub[2] === "cancellation-requests") {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = `/api/v1/account/orders/${orderId.toLowerCase()}/cancellation-requests`;
      } else if (normalizedMethod === "POST") {
        expectedMethod = "POST";
        category = "shopperAccountMutation";
        backendPath = `/api/v1/account/orders/${orderId.toLowerCase()}/cancellation-requests`;
        maxBodyBytes = 4_096;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 3 && sub[0] === "returns" && sub[1] === "orders") {
      const orderId = sub[2]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = `/api/v1/account/returns/orders/${orderId.toLowerCase()}`;
      } else if (normalizedMethod === "POST") {
        expectedMethod = "POST";
        category = "shopperAccountMutation";
        backendPath = `/api/v1/account/returns/orders/${orderId.toLowerCase()}`;
        maxBodyBytes = 4_096;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (
      sub.length === 4 &&
      sub[0] === "returns" &&
      sub[1] === "orders" &&
      sub[3] === "exchanges"
    ) {
      const orderId = sub[2]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "GET";
      category = "shopperAccountRead";
      backendPath = `/api/v1/account/returns/orders/${orderId.toLowerCase()}/exchanges`;
    } else if (
      sub.length === 3 &&
      sub[0] === "returns" &&
      (sub[2] === "cancel" || sub[2] === "exchange")
    ) {
      const requestId = sub[1]!;
      if (!UUID_RE.test(requestId)) {
        return reject(400, "INVALID_RETURN_ID", "Invalid return request identifier.");
      }
      expectedMethod = "POST";
      category = "shopperAccountMutation";
      backendPath = `/api/v1/account/returns/${requestId.toLowerCase()}/${sub[2]}`;
      maxBodyBytes = sub[2] === "cancel" ? 0 : 4_096;
    } else if (
      sub.length === 4 &&
      sub[0] === "returns" &&
      sub[2] === "evidence" &&
      sub[3] === "uploads"
    ) {
      const requestId = sub[1]!;
      if (!UUID_RE.test(requestId)) {
        return reject(400, "INVALID_RETURN_ID", "Invalid return request identifier.");
      }
      expectedMethod = "POST";
      category = "shopperAccountMutation";
      backendPath = `/api/v1/account/returns/${requestId.toLowerCase()}/evidence/uploads`;
      maxBodyBytes = 1_024;
    } else if (
      sub.length === 4 &&
      sub[0] === "returns" &&
      sub[1] === "evidence" &&
      (sub[3] === "complete" || sub[3] === "download")
    ) {
      const evidenceId = sub[2]!;
      if (!UUID_RE.test(evidenceId)) {
        return reject(400, "INVALID_EVIDENCE_ID", "Invalid evidence identifier.");
      }
      if (sub[3] === "complete") {
        expectedMethod = "POST";
        category = "shopperAccountMutation";
        backendPath = `/api/v1/account/returns/evidence/${evidenceId.toLowerCase()}/complete`;
        maxBodyBytes = 0;
      } else {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = `/api/v1/account/returns/evidence/${evidenceId.toLowerCase()}/download`;
      }
    } else if (sub.length === 1 && sub[0] === "privacy-requests") {
      if (normalizedMethod === "GET") {
        expectedMethod = "GET";
        category = "shopperAccountRead";
        backendPath = "/api/v1/account/privacy-requests";
        allowedQueryKeys = PAGINATED_QUERY_KEYS;
      } else if (normalizedMethod === "POST") {
        expectedMethod = "POST";
        category = "shopperAccountMutation";
        backendPath = "/api/v1/account/privacy-requests";
        maxBodyBytes = 2_048;
      } else {
        return reject(
          405,
          "METHOD_NOT_ALLOWED",
          `${normalizedMethod} is not permitted on this route.`,
        );
      }
    } else if (sub.length === 2 && sub[0] === "privacy-requests") {
      const requestId = sub[1]!;
      if (!UUID_RE.test(requestId)) {
        return reject(400, "INVALID_PRIVACY_REQUEST_ID", "Invalid privacy request identifier.");
      }
      expectedMethod = "GET";
      category = "shopperAccountRead";
      backendPath = `/api/v1/account/privacy-requests/${requestId.toLowerCase()}`;
    } else if (sub.length === 3 && sub[0] === "privacy-requests" && sub[2] === "export") {
      const requestId = sub[1]!;
      if (!UUID_RE.test(requestId)) {
        return reject(400, "INVALID_PRIVACY_REQUEST_ID", "Invalid privacy request identifier.");
      }
      expectedMethod = "GET";
      category = "shopperAccountRead";
      backendPath = `/api/v1/account/privacy-requests/${requestId.toLowerCase()}/export`;
    } else {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested account route is not permitted.");
    }
  } else if (namespace === "track") {
    if (sub.length === 1 && sub[0] === "challenges") {
      expectedMethod = "POST";
      category = "guestTrackingMutation";
      backendPath = "/api/v1/track/challenges";
      maxBodyBytes = 1_024;
    } else if (sub.length === 1 && sub[0] === "verify") {
      expectedMethod = "POST";
      category = "guestTrackingMutation";
      backendPath = "/api/v1/track/verify";
      maxBodyBytes = 1_024;
    } else if (sub.length === 2 && sub[0] === "orders") {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "GET";
      category = "guestTrackingRead";
      backendPath = `/api/v1/track/orders/${orderId.toLowerCase()}`;
    } else if (
      sub.length === 3 &&
      sub[0] === "orders" &&
      (sub[2] === "shipments" || sub[2] === "payments")
    ) {
      const orderId = sub[1]!;
      if (!UUID_RE.test(orderId)) {
        return reject(400, "INVALID_ORDER_ID", "Invalid order identifier.");
      }
      expectedMethod = "GET";
      category = "guestTrackingRead";
      backendPath = `/api/v1/track/orders/${orderId.toLowerCase()}/${sub[2]}`;
    } else {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested tracking route is not permitted.");
    }
  } else if (namespace === "auth") {
    if (sub.length === 0) {
      return reject(404, "PROXY_ROUTE_NOT_FOUND", "Unknown storefront API route.");
    }
    if (sub.length === 1 && sub[0] === "csrf") {
      expectedMethod = "GET";
      category = "authRead";
      backendPath = "/api/v1/auth/csrf";
    } else if (sub.length === 1 && sub[0] === "session") {
      expectedMethod = "GET";
      category = "authRead";
      backendPath = "/api/v1/auth/session";
    } else if (sub.length === 1 && sub[0] === "login") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/login";
      maxBodyBytes = 16_384;
    } else if (sub.length === 1 && sub[0] === "logout") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/logout";
      maxBodyBytes = 1024;
    } else if (sub.length === 1 && sub[0] === "register") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/register";
      maxBodyBytes = 4_096;
    } else if (sub.length === 1 && sub[0] === "verify-email") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/verify-email";
      maxBodyBytes = 2_048;
    } else if (sub.length === 2 && sub[0] === "verify-email" && sub[1] === "resend") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/verify-email/resend";
      maxBodyBytes = 2_048;
    } else if (sub.length === 2 && sub[0] === "password" && sub[1] === "reset-request") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/password/reset-request";
      maxBodyBytes = 2_048;
    } else if (sub.length === 2 && sub[0] === "password" && sub[1] === "reset") {
      expectedMethod = "POST";
      category = "authMutation";
      backendPath = "/api/v1/auth/password/reset";
      maxBodyBytes = 4_096;
    } else {
      return reject(403, "PROXY_ROUTE_FORBIDDEN", "Requested auth route is not permitted.");
    }
  } else if (namespace === "storefront") {
    if (sub.length === 0) {
      return reject(404, "PROXY_ROUTE_NOT_FOUND", "Unknown storefront API route.");
    }
    expectedMethod = "GET";
    category = "storefrontRead";
    if (sub.length === 1 && sub[0] === "config") {
      backendPath = "/api/v1/storefront/config";
    } else if (sub.length === 1 && sub[0] === "serviceability") {
      category = "storefrontServiceability";
      backendPath = "/api/v1/storefront/serviceability";
      allowedQueryKeys = SERVICEABILITY_QUERY_KEYS;
    } else if (sub.length === 2 && sub[0] === "pages") {
      const slug = sub[1]!.toLowerCase();
      if (slug.length < 2 || slug.length > 160 || !SLUG_RE.test(slug)) {
        return reject(400, "INVALID_PAGE_SLUG", "Invalid storefront page slug.");
      }
      backendPath = `/api/v1/storefront/pages/${slug}`;
    } else if (sub.length === 1 && sub[0] === "products") {
      backendPath = "/api/v1/storefront/products";
      allowedQueryKeys = PRODUCTS_QUERY_KEYS;
    } else if (sub.length === 2 && sub[0] === "products") {
      const slug = sub[1]!.toLowerCase();
      if (slug.length < 2 || slug.length > 160 || !SLUG_RE.test(slug)) {
        return reject(400, "INVALID_PRODUCT_SLUG", "Invalid product slug.");
      }
      backendPath = `/api/v1/storefront/products/${slug}`;
    } else if (
      sub.length === 4 &&
      sub[0] === "products" &&
      sub[2] === "configuration" &&
      sub[3] === "preview"
    ) {
      const slug = sub[1]!.toLowerCase();
      if (slug.length < 2 || slug.length > 160 || !SLUG_RE.test(slug)) {
        return reject(400, "INVALID_PRODUCT_SLUG", "Invalid product slug.");
      }
      expectedMethod = "POST";
      category = "storefrontPreview";
      backendPath = `/api/v1/storefront/products/${slug}/configuration/preview`;
      maxBodyBytes = 8_192;
    } else if (sub.length === 1 && sub[0] === "collections") {
      backendPath = "/api/v1/storefront/collections";
      allowedQueryKeys = PAGINATED_QUERY_KEYS;
    } else if (sub.length === 2 && sub[0] === "collections") {
      const slug = sub[1]!.toLowerCase();
      if (slug.length < 2 || slug.length > 160 || !SLUG_RE.test(slug)) {
        return reject(400, "INVALID_COLLECTION_SLUG", "Invalid collection slug.");
      }
      backendPath = `/api/v1/storefront/collections/${slug}`;
      allowedQueryKeys = PAGINATED_QUERY_KEYS;
    } else if (sub.length === 2 && sub[0] === "search" && sub[1] === "suggestions") {
      backendPath = "/api/v1/storefront/search/suggestions";
      allowedQueryKeys = SUGGEST_QUERY_KEYS;
    } else if (sub.length === 2 && sub[0] === "media") {
      const mediaId = sub[1]!;
      if (!UUID_RE.test(mediaId)) {
        return reject(400, "INVALID_MEDIA_ID", "Invalid media identifier.");
      }
      backendPath = `/api/v1/storefront/media/${mediaId.toLowerCase()}`;
      responseMode = "media";
    } else {
      return reject(404, "PROXY_ROUTE_NOT_FOUND", "Unknown storefront API route.");
    }
  } else {
    return reject(404, "PROXY_ROUTE_NOT_FOUND", "Unknown storefront API route.");
  }

  if (normalizedMethod !== expectedMethod) {
    return reject(405, "METHOD_NOT_ALLOWED", `${normalizedMethod} is not permitted on this route.`);
  }

  const queryCheck = validateAllowedQuery(searchParams, allowedQueryKeys);
  if (!queryCheck.ok) {
    return queryCheck;
  }

  const expectedOrigin = new URL(backendOrigin).origin;
  const suffix = queryCheck.queryString ? `${backendPath}?${queryCheck.queryString}` : backendPath;
  const resolved = new URL(suffix, expectedOrigin);
  if (resolved.origin !== expectedOrigin) {
    return reject(403, "UNSAFE_UPSTREAM_ORIGIN", "Unsafe upstream destination rejected.");
  }

  return {
    ok: true,
    method: expectedMethod,
    category,
    backendPath,
    backendQuery: queryCheck.queryString,
    targetUrl: resolved.toString(),
    responseMode,
    maxBodyBytes,
  };
}
