import { type NextRequest } from "next/server";
import { loadServerStorefrontEnv } from "../../lib/config/env.server";
import { resolveTrustedCanonicalOrigin } from "../../lib/seo/canonical";
import {
  enumerateTenantSitemapEntries,
  MAX_URLS_PER_SITEMAP,
  renderSitemapIndexXml,
  renderSitemapUrlsetXml,
} from "../../lib/seo/sitemap";
import { resolveStorefrontBootstrap } from "../../lib/tenant/bootstrap";

export const dynamic = "force-dynamic";

function buildSitemapHeaders(options: {
  readonly cacheable: boolean;
  readonly allowPublicIndexing: boolean;
}): Headers {
  const headers = new Headers();
  headers.set("Content-Type", "application/xml; charset=utf-8");
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
  headers.set("Vary", "Host");
  if (options.cacheable && options.allowPublicIndexing) {
    headers.set("Cache-Control", "public, max-age=60, must-revalidate");
  } else {
    headers.set("Cache-Control", "no-store, max-age=0");
    headers.set("Pragma", "no-cache");
  }
  if (!options.allowPublicIndexing) {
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

  if (bootstrap.status === "UNAVAILABLE") {
    return new Response("Not Found\n", {
      status: 404,
      headers: buildSitemapHeaders({ cacheable: false, allowPublicIndexing: false }),
    });
  }

  if (bootstrap.status === "UPSTREAM_ERROR") {
    return new Response("Service Temporarily Unavailable\n", {
      status: 503,
      headers: buildSitemapHeaders({ cacheable: false, allowPublicIndexing: false }),
    });
  }

  const trustedOrigin = resolveTrustedCanonicalOrigin({
    bootstrap,
    env,
    requestHeaders: request.headers,
  });

  const enumeration = await enumerateTenantSitemapEntries({
    trustedOrigin,
    config: bootstrap.config,
    requestHeaders: request.headers,
    env,
  });

  if (!enumeration.ok) {
    const status = enumeration.status === "UNAVAILABLE" ? 404 : 503;
    return new Response(status === 404 ? "Not Found\n" : "Service Temporarily Unavailable\n", {
      status,
      headers: buildSitemapHeaders({ cacheable: false, allowPublicIndexing: false }),
    });
  }

  const allowPublicIndexing = Boolean(env.allowPublicIndexing);
  const entries = enumeration.entries;
  const rawPart = request.nextUrl.searchParams.get("part");

  if (entries.length > MAX_URLS_PER_SITEMAP) {
    const shardCount = Math.ceil(entries.length / MAX_URLS_PER_SITEMAP);
    if (!rawPart) {
      const indexLastmod = entries[0]?.lastmod ?? null;
      return new Response(renderSitemapIndexXml(trustedOrigin, shardCount, indexLastmod), {
        status: 200,
        headers: buildSitemapHeaders({
          cacheable: true,
          allowPublicIndexing,
        }),
      });
    }

    if (!/^[1-9][0-9]*$/.test(rawPart)) {
      return new Response("Not Found\n", {
        status: 404,
        headers: buildSitemapHeaders({ cacheable: false, allowPublicIndexing: false }),
      });
    }
    const partNum = Number.parseInt(rawPart, 10);
    if (partNum < 1 || partNum > shardCount) {
      return new Response("Not Found\n", {
        status: 404,
        headers: buildSitemapHeaders({ cacheable: false, allowPublicIndexing: false }),
      });
    }
    const start = (partNum - 1) * MAX_URLS_PER_SITEMAP;
    const shardEntries = entries.slice(start, start + MAX_URLS_PER_SITEMAP);
    return new Response(renderSitemapUrlsetXml(shardEntries), {
      status: 200,
      headers: buildSitemapHeaders({
        cacheable: true,
        allowPublicIndexing,
      }),
    });
  }

  if (rawPart !== null) {
    return new Response("Not Found\n", {
      status: 404,
      headers: buildSitemapHeaders({ cacheable: false, allowPublicIndexing: false }),
    });
  }

  return new Response(renderSitemapUrlsetXml(entries), {
    status: 200,
    headers: buildSitemapHeaders({
      cacheable: true,
      allowPublicIndexing,
    }),
  });
}
