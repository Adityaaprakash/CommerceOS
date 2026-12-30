import { NextResponse, type NextRequest } from "next/server";
import {
  applyStorefrontPageSecurityHeaders,
  buildStorefrontCsp,
  generateCspNonce,
  isHttpsRequest,
} from "./lib/security/csp";
import {
  resolveMiddlewareRobotsTag,
  resolvePublicIndexingAllowedFromEnv,
} from "./lib/seo/indexing-policy";

export function proxy(request: NextRequest) {
  const nonce = generateCspNonce();
  const isDev = process.env.NODE_ENV === "development";
  const isHttps = isHttpsRequest(request.headers, request.nextUrl.protocol);
  const allowPublicIndexing = resolvePublicIndexingAllowedFromEnv(process.env);

  const pathname = request.nextUrl.pathname;
  const allowRazorpayCheckout = pathname === "/checkout" || pathname.startsWith("/checkout/");
  const isSensitiveAuthTokenRoute =
    pathname === "/auth/verify-email" ||
    pathname === "/auth/reset-password" ||
    pathname === "/auth/password/reset" ||
    pathname === "/preview" ||
    pathname.startsWith("/preview/");

  const csp = buildStorefrontCsp({ nonce, isDev, isHttps, allowRazorpayCheckout });

  const requestHeaders = new Headers(request.headers);
  requestHeaders.set("x-nonce", nonce);
  requestHeaders.set("Content-Security-Policy", csp);

  const response = NextResponse.next({
    request: {
      headers: requestHeaders,
    },
  });

  const robotsTag = resolveMiddlewareRobotsTag({
    pathname,
    searchParams: request.nextUrl.searchParams,
    allowPublicIndexing,
  });

  applyStorefrontPageSecurityHeaders(response.headers, {
    nonce,
    isDev,
    isHttps,
    allowRazorpayCheckout,
    robotsTag,
    referrerPolicy: isSensitiveAuthTokenRoute ? "no-referrer" : "strict-origin-when-cross-origin",
  });

  return response;
}

export const config = {
  matcher: ["/((?!api|_next/static|_next/image|favicon.ico|sitemap\\.xml|robots\\.txt).*)"],
};
