import { NextResponse, type NextRequest } from "next/server";
import { resolveSafeStorefrontTheme } from "@commerceos/ui";
import { buildSafeThemeCssSheet } from "../../lib/security/theme-stylesheet";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

export async function GET(request: NextRequest) {
  const bootstrap = await resolveStorefrontBootstrap({ headers: request.headers });
  const resolvedTheme = resolveSafeStorefrontTheme(
    bootstrap.status === "PUBLISHED" ? bootstrap.config.theme?.settings : undefined,
  );
  const css = buildSafeThemeCssSheet(resolvedTheme);

  return new NextResponse(css, {
    status: 200,
    headers: {
      "Content-Type": "text/css; charset=utf-8",
      "Cache-Control": "no-store, private, max-age=0",
      Pragma: "no-cache",
      Vary: "Host",
      "X-Content-Type-Options": "nosniff",
      "Cross-Origin-Resource-Policy": "same-origin",
    },
  });
}
