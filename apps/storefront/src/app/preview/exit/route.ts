import { NextResponse, type NextRequest } from "next/server";
import { isHttpsRequest } from "../../../lib/security/csp";
import {
  applyPreviewSecurityHeaders,
  PREVIEW_COOKIE_HTTP,
  PREVIEW_COOKIE_HTTPS,
} from "../../../lib/preview/preview-session";

export const dynamic = "force-dynamic";

export async function POST(request: NextRequest) {
  const isHttps = isHttpsRequest(request.headers, request.nextUrl.protocol);
  const rawHost = request.headers.get("host")?.trim() || request.nextUrl.host;
  const redirectOrigin = `${isHttps ? "https" : "http"}://${rawHost}`;
  const response = NextResponse.redirect(new URL("/preview?status=exited", redirectOrigin), 303);
  for (const name of [PREVIEW_COOKIE_HTTPS, PREVIEW_COOKIE_HTTP]) {
    response.cookies.set(name, "", {
      httpOnly: true,
      sameSite: "lax",
      secure: isHttps,
      path: "/",
      maxAge: 0,
    });
  }
  applyPreviewSecurityHeaders(response.headers);
  return response;
}
