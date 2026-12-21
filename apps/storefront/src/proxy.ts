import { NextResponse, type NextRequest } from "next/server";
import {
  applyStorefrontPageSecurityHeaders,
  buildStorefrontCsp,
  generateCspNonce,
  isHttpsRequest,
} from "./lib/security/csp";

export function proxy(request: NextRequest) {
  const nonce = generateCspNonce();
  const isDev = process.env.NODE_ENV === "development";
  const isHttps = isHttpsRequest(request.headers, request.nextUrl.protocol);

  const pathname = request.nextUrl.pathname;
  const allowRazorpayCheckout = pathname === "/checkout" || pathname.startsWith("/checkout/");
  const isSensitiveAuthTokenRoute =
    pathname === "/auth/verify-email" ||
    pathname === "/auth/reset-password" ||
    pathname === "/auth/password/reset";

  const csp = buildStorefrontCsp({ nonce, isDev, isHttps, allowRazorpayCheckout });

  const requestHeaders = new Headers(request.headers);
  requestHeaders.set("x-nonce", nonce);
  requestHeaders.set("Content-Security-Policy", csp);

  const response = NextResponse.next({
    request: {
      headers: requestHeaders,
    },
  });

  applyStorefrontPageSecurityHeaders(response.headers, {
    nonce,
    isDev,
    isHttps,
    allowRazorpayCheckout,
    isNoIndex: true,
    referrerPolicy: isSensitiveAuthTokenRoute ? "no-referrer" : "strict-origin-when-cross-origin",
  });

  return response;
}

export const config = {
  matcher: ["/((?!api|_next/static|_next/image|favicon.ico).*)"],
};
