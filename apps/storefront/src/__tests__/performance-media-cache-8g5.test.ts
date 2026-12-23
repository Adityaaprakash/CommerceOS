// @vitest-environment node

import { afterEach, describe, expect, it, vi } from "vitest";
import { handleStorefrontBffRequest } from "../lib/tenant/bff-proxy";

const TEST_SECRET_BASE64 = Buffer.from("0123456789abcdef0123456789abcdef").toString("base64");

describe("Phase 8G.5 — public catalog media cache headers", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("sets private short-TTL Cache-Control and Vary: Host only for 200 OK public catalog media", async () => {
    const mediaId = "dc04c850-329c-3781-89a8-f7b9cec30d57";
    const fakeJpeg = new Uint8Array([0xff, 0xd8, 0xff, 0xe0]);
    const fakeFetch = vi.fn(async () => {
      return new Response(fakeJpeg, {
        status: 200,
        headers: { "Content-Type": "image/jpeg" },
      });
    });

    const mediaRes = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local:3000/api/v1/storefront/media/${mediaId}`, {
        method: "GET",
        headers: { host: "kitroom.commerceos.local:3000" },
      }),
      ["v1", "storefront", "media", mediaId],
      {
        env: {
          nodeEnv: "production",
          backendOrigin: "http://127.0.0.1:8080",
          internalHmacSecret: TEST_SECRET_BASE64,
          trustForwardedHost: false,
          trustedProxyHosts: [],
          baseDomain: "commerceos.local",
          requestTimeoutMs: 5000,
        },
        fetchImpl: fakeFetch as unknown as typeof fetch,
      },
    );

    expect(mediaRes.status).toBe(200);
    expect(mediaRes.headers.get("cache-control")).toBe("private, max-age=60");
    expect(mediaRes.headers.get("vary")).toBe("Host");
    expect(mediaRes.headers.get("pragma")).toBeNull();
    expect(mediaRes.headers.get("x-robots-tag")).toBeNull();
  });
});
