import { NextResponse, type NextRequest } from "next/server";
import { isHttpsRequest } from "../../../lib/security/csp";
import {
  applyPreviewSecurityHeaders,
  previewCookieName,
  resolveStorefrontPreview,
} from "../../../lib/preview/preview-session";
import { normalizeContentSlug } from "../../../lib/storefront/presentation";

export const dynamic = "force-dynamic";

export async function GET(request: NextRequest) {
  const token = request.nextUrl.searchParams.get("token");
  const isHttps = isHttpsRequest(request.headers, request.nextUrl.protocol);
  const cookieName = previewCookieName(request.headers, request.nextUrl.protocol);
  const rawHost = request.headers.get("host")?.trim() || request.nextUrl.host;
  const redirectOrigin = `${isHttps ? "https" : "http"}://${rawHost}`;

  const result = await resolveStorefrontPreview({
    headers: request.headers,
    token,
  });

  if (!result.ok) {
    const failUrl = new URL("/preview", redirectOrigin);
    failUrl.searchParams.set("status", result.reason.toLowerCase());
    const response = NextResponse.redirect(failUrl, 303);
    response.cookies.set(cookieName, "", {
      httpOnly: true,
      sameSite: "lax",
      secure: isHttps,
      path: "/",
      maxAge: 0,
    });
    applyPreviewSecurityHeaders(response.headers);
    return response;
  }

  const targetSlug = normalizeContentSlug(result.snapshot.pageSlug);
  const destPath =
    result.snapshot.target === "PAGE" && targetSlug && targetSlug !== "home"
      ? `/preview/pages/${encodeURIComponent(targetSlug)}`
      : "/preview";

  const remainingSeconds = Math.max(
    1,
    Math.min(1800, Math.floor((Date.parse(result.snapshot.expiresAt) - Date.now()) / 1000)),
  );

  // Strip the signed token from the browser URL immediately via 303 redirect into HttpOnly cookie.
  const response = NextResponse.redirect(new URL(destPath, redirectOrigin), 303);
  response.cookies.set(cookieName, token!.trim(), {
    httpOnly: true,
    sameSite: "lax",
    secure: isHttps,
    path: "/",
    maxAge: remainingSeconds,
  });
  applyPreviewSecurityHeaders(response.headers);
  return response;
}
