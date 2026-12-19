// @vitest-environment node

import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import { fetchStorefrontContentPage } from "../lib/storefront/pages";
import {
  KITROOM_CONFIG_FIXTURE,
  KITROOM_POLICY_CONFIG_FIXTURE,
  KITROOM_PRIVACY_PAGE_FIXTURE,
  LOOMCRAFT_CONFIG_FIXTURE,
  LOOMCRAFT_PRIVACY_PAGE_FIXTURE,
} from "./fixtures/storefront-fixtures";

const TEST_ENV: ServerStorefrontEnv = {
  nodeEnv: "test",
  backendOrigin: "http://127.0.0.1:18089",
  internalHmacSecret: Buffer.from("0123456789abcdef0123456789abcdef").toString("base64"),
  baseDomain: "commerceos.local",
  trustForwardedHost: false,
  trustedProxyHosts: [],
  requestTimeoutMs: 2500,
};

const mswServer = setupServer();

beforeAll(() => mswServer.listen());
afterEach(() => mswServer.resetHandlers());
afterAll(() => mswServer.close());

describe("Storefront 8B.4 SSR policy page loader & tenant isolation", () => {
  it("fetches published pages over HMAC-signed BFF and isolates same slug across tenants, missing/unpublished pages & outages", async () => {
    mswServer.use(
      http.get("http://127.0.0.1:18089/api/v1/storefront/pages/:slug", ({ request, params }) => {
        const tenantHost = request.headers.get("x-internal-tenant-host") ?? "";
        const sig = request.headers.get("x-internal-tenant-signature");
        if (!sig || !/^[0-9a-f]{64}$/.test(sig)) {
          return HttpResponse.json({ code: "UNAUTHORIZED" }, { status: 401 });
        }
        if (params.slug === "privacy-policy") {
          if (tenantHost.startsWith("kitroom.")) {
            return HttpResponse.json(KITROOM_PRIVACY_PAGE_FIXTURE);
          }
          if (tenantHost.startsWith("loomcraft.")) {
            return HttpResponse.json(LOOMCRAFT_PRIVACY_PAGE_FIXTURE);
          }
        }
        if (params.slug === "outage-page") {
          return HttpResponse.json({ code: "SERVICE_UNAVAILABLE" }, { status: 503 });
        }
        return HttpResponse.json({ code: "NOT_FOUND", message: "Not found" }, { status: 404 });
      }),
    );

    const [kitRes, loomRes] = await Promise.all([
      fetchStorefrontContentPage(
        { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
        "privacy-policy",
        KITROOM_POLICY_CONFIG_FIXTURE,
      ),
      fetchStorefrontContentPage(
        { headers: new Headers({ host: "loomcraft.commerceos.local" }), env: TEST_ENV },
        "privacy-policy",
        LOOMCRAFT_CONFIG_FIXTURE,
      ),
    ]);

    expect(kitRes.status).toBe("OK");
    expect(loomRes.status).toBe("OK");
    if (kitRes.status === "OK" && loomRes.status === "OK") {
      expect(kitRes.page.brandName).toBe("Kitroom Apparel");
      expect(loomRes.page.brandName).toBe("Loomcraft Goods");
      expect(JSON.stringify(kitRes.page.richText)).toContain("Kitroom Apparel Pvt. Ltd.");
      expect(JSON.stringify(loomRes.page.richText)).not.toContain("Kitroom");
      expect(JSON.stringify(loomRes.page.richText)).toContain("Loomcraft Home & Craft");
    }

    expect(
      await fetchStorefrontContentPage(
        { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
        "home",
        KITROOM_CONFIG_FIXTURE,
      ),
    ).toEqual({ status: "NOT_FOUND" });

    expect(
      await fetchStorefrontContentPage(
        { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
        "../secret",
        KITROOM_CONFIG_FIXTURE,
      ),
    ).toEqual({ status: "NOT_FOUND" });

    expect(
      await fetchStorefrontContentPage(
        { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
        "unpublished-draft",
        KITROOM_CONFIG_FIXTURE,
      ),
    ).toEqual({ status: "NOT_FOUND" });

    expect(
      await fetchStorefrontContentPage(
        { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
        "outage-page",
        KITROOM_CONFIG_FIXTURE,
      ),
    ).toEqual({ status: "ERROR", httpStatus: 503 });
  });
});
