// @vitest-environment node

import crypto from "node:crypto";
import { describe, expect, it } from "vitest";
import {
  buildCanonicalHostMacPayload,
  HEADER_INTERNAL_HOST,
  HEADER_INTERNAL_SIGNATURE,
  HEADER_INTERNAL_TIMESTAMP,
  signInternalTenantHost,
  verifyInternalTenantHostSignature,
} from "../lib/security/hmac";

const TEST_SECRET_BYTES = Buffer.from("0123456789abcdef0123456789abcdef", "utf8");
const TEST_SECRET_B64 = TEST_SECRET_BYTES.toString("base64");

describe("Internal tenant host HMAC signing (8A.3)", () => {
  it("constructs exact canonical payload matching backend InternalHostSignatureVerifier", () => {
    const payload = buildCanonicalHostMacPayload(
      "GET",
      "/api/v1/storefront/config",
      "1700000000",
      "kitroom.commerceos.local",
    );
    expect(payload).toBe(
      "STOREFRONT_HOST\nGET\n/api/v1/storefront/config\n1700000000\nkitroom.commerceos.local",
    );
  });

  it("matches independent HMAC-SHA256 hex digest vector and emits required companion headers", () => {
    const fixedNowMs = 1700000000_000;
    const signed = signInternalTenantHost({
      base64Secret: TEST_SECRET_B64,
      method: "get",
      requestUriPath: "/api/v1/storefront/config",
      host: "KITROOM.commerceos.local:3000",
      nowMs: fixedNowMs,
    });

    const expectedHex = crypto
      .createHmac("sha256", TEST_SECRET_BYTES)
      .update(
        "STOREFRONT_HOST\nGET\n/api/v1/storefront/config\n1700000000\nkitroom.commerceos.local",
      )
      .digest("hex");

    expect(signed.normalizedHost).toBe("kitroom.commerceos.local");
    expect(signed.timestamp).toBe("1700000000");
    expect(signed.signature).toBe(expectedHex);
    expect(signed.signature).toMatch(/^[0-9a-f]{64}$/);
    expect(signed.headers).toEqual({
      [HEADER_INTERNAL_HOST]: "kitroom.commerceos.local",
      [HEADER_INTERNAL_TIMESTAMP]: "1700000000",
      [HEADER_INTERNAL_SIGNATURE]: expectedHex,
    });

    expect(
      verifyInternalTenantHostSignature({
        base64Secret: TEST_SECRET_B64,
        method: "GET",
        requestUriPath: "/api/v1/storefront/config",
        rawHost: "kitroom.commerceos.local",
        rawTimestamp: "1700000000",
        rawSignature: expectedHex,
        nowMs: fixedNowMs + 30_000,
      }),
    ).toBe(true);
  });

  it("changes signature when method, path, timestamp, or host changes", () => {
    const base = signInternalTenantHost({
      base64Secret: TEST_SECRET_B64,
      method: "GET",
      requestUriPath: "/api/v1/storefront/config",
      host: "kitroom.commerceos.local",
      nowMs: 1700000000_000,
    });

    const otherHost = signInternalTenantHost({
      base64Secret: TEST_SECRET_B64,
      method: "GET",
      requestUriPath: "/api/v1/storefront/config",
      host: "loomcraft.commerceos.local",
      nowMs: 1700000000_000,
    });

    const otherPath = signInternalTenantHost({
      base64Secret: TEST_SECRET_B64,
      method: "GET",
      requestUriPath: "/api/v1/storefront/products",
      host: "kitroom.commerceos.local",
      nowMs: 1700000000_000,
    });

    const otherTime = signInternalTenantHost({
      base64Secret: TEST_SECRET_B64,
      method: "GET",
      requestUriPath: "/api/v1/storefront/config",
      host: "kitroom.commerceos.local",
      nowMs: 1700000001_000,
    });

    expect(base.signature).not.toBe(otherHost.signature);
    expect(base.signature).not.toBe(otherPath.signature);
    expect(base.signature).not.toBe(otherTime.signature);
  });

  it("rejects expired or future-skewed signatures and invalid hosts/secrets", () => {
    const fixedNowMs = 1700000000_000;
    const signed = signInternalTenantHost({
      base64Secret: TEST_SECRET_B64,
      method: "GET",
      requestUriPath: "/api/v1/storefront/config",
      host: "kitroom.commerceos.local",
      nowMs: fixedNowMs,
    });

    // Expired beyond 120s TTL
    expect(
      verifyInternalTenantHostSignature({
        base64Secret: TEST_SECRET_B64,
        method: "GET",
        requestUriPath: "/api/v1/storefront/config",
        rawHost: signed.normalizedHost,
        rawTimestamp: signed.timestamp,
        rawSignature: signed.signature,
        nowMs: fixedNowMs + 125_000,
      }),
    ).toBe(false);

    // Future skew beyond 30s
    expect(
      verifyInternalTenantHostSignature({
        base64Secret: TEST_SECRET_B64,
        method: "GET",
        requestUriPath: "/api/v1/storefront/config",
        rawHost: signed.normalizedHost,
        rawTimestamp: signed.timestamp,
        rawSignature: signed.signature,
        nowMs: fixedNowMs - 35_000,
      }),
    ).toBe(false);

    // Rejects query string in requestUriPath or invalid hosts
    expect(() =>
      signInternalTenantHost({
        base64Secret: TEST_SECRET_B64,
        method: "GET",
        requestUriPath: "/api/v1/storefront/products?q=home",
        host: "kitroom.commerceos.local",
      }),
    ).toThrow(/pathname/i);

    expect(() =>
      signInternalTenantHost({
        base64Secret: TEST_SECRET_B64,
        method: "GET",
        requestUriPath: "/api/v1/storefront/config",
        host: "127.0.0.1",
      }),
    ).toThrow(/IP literals/i);

    expect(() =>
      signInternalTenantHost({
        base64Secret: Buffer.alloc(16, 1).toString("base64"),
        method: "GET",
        requestUriPath: "/api/v1/storefront/config",
        host: "kitroom.commerceos.local",
      }),
    ).toThrow(/minimum key length/i);
  });
});
