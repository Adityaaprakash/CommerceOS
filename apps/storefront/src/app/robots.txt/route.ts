import { type NextRequest } from "next/server";
import { loadServerStorefrontEnv } from "../../lib/config/env.server";
import { resolveTrustedCanonicalOrigin } from "../../lib/seo/canonical";
import { buildTenantRobotsTxt } from "../../lib/seo/sitemap";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

function buildRobotsHeaders(options: {
  readonly cacheable: boolean;
  readonly allowPublicIndexing: boolean;
}): Headers {
  const headers = new Headers();
  headers.set("Content-Type", "text/plain; charset=utf-8");
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
  headers.set("Vary", "Host");
  if (options.cacheable && options.allowPublicIndexing) {
    headers.set("Cache-Control", "public, max-age=60, must-revalidate");
  } else {
    headers.set("Cache-Control", "no-store, max-age=0");
    headers.set("Pragma", "no-cache");
    headers.set("X-Robots-Tag", "noindex, nofollow");
  }
  return headers;
}

export async function GET(request: NextRequest): Promise<Response> {
  const env = loadServerStorefrontEnv();
  const bootstrap = await resolveStorefrontBootstrap({
    headers: request.headers,
    env,
  });

  // Per RFC 9309 §2.3.1.4, HTTP 503 instructs crawlers to temporarily suspend crawling and retry,
  // whereas HTTP 404 would be interpreted as "allow all". For unavailable/unknown/spoofed hosts,
  // emit 200 "Disallow: /" without leaking any tenant hostname or sitemap URL.
  if (bootstrap.status === "UPSTREAM_ERROR") {
    return new Response("Service Temporarily Unavailable\n", {
      status: 503,
      headers: buildRobotsHeaders({ cacheable: false, allowPublicIndexing: false }),
    });
  }

  if (bootstrap.status === "UNAVAILABLE") {
    const body = buildTenantRobotsTxt({
      trustedOrigin: null,
      allowPublicIndexing: false,
      isPublishedTenant: false,
    });
    return new Response(body, {
      status: 200,
      headers: buildRobotsHeaders({ cacheable: false, allowPublicIndexing: false }),
    });
  }

  const trustedOrigin = resolveTrustedCanonicalOrigin({
    bootstrap,
    env,
    requestHeaders: request.headers,
  });

  const allowPublicIndexing = Boolean(env.allowPublicIndexing);
  const body = buildTenantRobotsTxt({
    trustedOrigin,
    allowPublicIndexing,
    isPublishedTenant: true,
  });

  return new Response(body, {
    status: 200,
    headers: buildRobotsHeaders({
      cacheable: allowPublicIndexing,
      allowPublicIndexing,
    }),
  });
}
