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

  const csp = buildStorefrontCsp({ nonce, isDev, isHttps });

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
    isNoIndex: true,
  });

  return response;
}

export const config = {
  matcher: ["/((?!api|_next/static|_next/image|favicon.ico).*)"],
};
