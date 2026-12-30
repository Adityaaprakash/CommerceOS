import { NextResponse, type NextRequest } from "next/server";
import { resolveSafeStorefrontTheme } from "@commerceos/ui";
import {
  applyPreviewSecurityHeaders,
  extractPreviewTokenFromCookies,
  resolveStorefrontPreview,
} from "../../../lib/preview/preview-session";
import { buildSafeThemeCssSheet } from "../../../lib/security/theme-stylesheet";

export const dynamic = "force-dynamic";

export async function GET(request: NextRequest) {
  const token = extractPreviewTokenFromCookies(request.headers);
  const result = await resolveStorefrontPreview({
    headers: request.headers,
    token,
  });

  if (!result.ok) {
    const headers = new Headers({
      "Content-Type": "text/css; charset=utf-8",
      "Cross-Origin-Resource-Policy": "same-origin",
    });
    applyPreviewSecurityHeaders(headers);
    return new NextResponse("/* preview unavailable */\n", { status: result.status, headers });
  }

  const resolvedTheme = resolveSafeStorefrontTheme(result.snapshot.config.theme?.settings);
  const css = buildSafeThemeCssSheet(resolvedTheme);
  const headers = new Headers({
    "Content-Type": "text/css; charset=utf-8",
    "Cross-Origin-Resource-Policy": "same-origin",
  });
  applyPreviewSecurityHeaders(headers);

  return new NextResponse(css, { status: 200, headers });
}
