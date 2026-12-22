// @vitest-environment node

import fs from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";
import { getPublicStorefrontEnv } from "../lib/config/env.public";
import { loadServerStorefrontEnv } from "../lib/config/env.server";

const VALID_TEST_SECRET = Buffer.alloc(32, 0x42).toString("base64");

function collectTsFiles(dir: string): string[] {
  const results: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === "__tests__" || entry.name === "node_modules") {
        continue;
      }
      results.push(...collectTsFiles(full));
    } else if (entry.isFile() && /\.(ts|tsx)$/.test(entry.name)) {
      results.push(full);
    }
  }
  return results;
}

describe("Storefront environment and server-only boundaries (8A.1)", () => {
  it("loads only public safe values in getPublicStorefrontEnv", () => {
    const env = getPublicStorefrontEnv({
      NODE_ENV: "production",
      NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "/api/v1/",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: VALID_TEST_SECRET,
      STOREFRONT_BACKEND_ORIGIN: "https://internal-backend.local",
    });

    expect(env).toEqual({
      appEnv: "production",
      apiBasePath: "/api/v1",
    });
    expect(Object.keys(env)).toEqual(["appEnv", "apiBasePath"]);
  });

  it("rejects unsafe protocol or external URL in NEXT_PUBLIC_STOREFRONT_API_BASE_PATH", () => {
    expect(() =>
      getPublicStorefrontEnv({
        NODE_ENV: "development",
        NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "https://evil.example/api",
      }),
    ).toThrow(/safe relative path/i);

    expect(() =>
      getPublicStorefrontEnv({
        NODE_ENV: "development",
        NEXT_PUBLIC_STOREFRONT_API_BASE_PATH: "//evil.example/api",
      }),
    ).toThrow(/safe relative path/i);
  });

  it("requires backendOrigin and 32-byte Base64 HMAC secret in production", () => {
    expect(() =>
      loadServerStorefrontEnv({
        NODE_ENV: "production",
        COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: VALID_TEST_SECRET,
        COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.in",
      }),
    ).toThrow(/STOREFRONT_BACKEND_ORIGIN/);

    expect(() =>
      loadServerStorefrontEnv({
        NODE_ENV: "production",
        STOREFRONT_BACKEND_ORIGIN: "https://api.internal:8443",
        COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.in",
      }),
    ).toThrow(/COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET/);

    const shortSecret = Buffer.alloc(16, 0x11).toString("base64");
    expect(() =>
      loadServerStorefrontEnv({
        NODE_ENV: "production",
        STOREFRONT_BACKEND_ORIGIN: "https://api.internal:8443",
        COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: shortSecret,
        COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.in",
      }),
    ).toThrow(/at least 32 bytes/);
  });

  it("never echoes secret material in validation error messages", () => {
    const badSecret = "not-valid-secret-material-xyz";
    let caughtMessage = "";
    try {
      loadServerStorefrontEnv({
        NODE_ENV: "production",
        STOREFRONT_BACKEND_ORIGIN: "https://api.internal:8443",
        COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: badSecret,
        COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.in",
      });
    } catch (error) {
      caughtMessage = error instanceof Error ? error.message : String(error);
    }
    expect(caughtMessage).not.toBe("");
    expect(caughtMessage).not.toContain(badSecret);
  });

  it("rejects malformed backend origin URLs and out-of-bounds timeouts", () => {
    expect(() =>
      loadServerStorefrontEnv({
        NODE_ENV: "development",
        STOREFRONT_BACKEND_ORIGIN: "https://user:pass@backend.internal",
      }),
    ).toThrow(/credentials/i);

    expect(() =>
      loadServerStorefrontEnv({
        NODE_ENV: "development",
        STOREFRONT_BACKEND_ORIGIN: "https://backend.internal/extra-path",
      }),
    ).toThrow(/without path/i);

    expect(() =>
      loadServerStorefrontEnv({
        NODE_ENV: "development",
        STOREFRONT_API_TIMEOUT_MS: "50",
      }),
    ).toThrow(/between 100 and 30000/);
  });

  it("validates complete production server config cleanly", () => {
    const cfg = loadServerStorefrontEnv({
      NODE_ENV: "production",
      STOREFRONT_BACKEND_ORIGIN: "https://api.internal:8443",
      COMMERCEOS_TENANCY_INTERNAL_HMAC_SECRET: VALID_TEST_SECRET,
      COMMERCEOS_TENANCY_BASE_DOMAIN: "commerceos.in",
      STOREFRONT_TRUST_FORWARDED_HOST: "true",
      STOREFRONT_TRUSTED_PROXY_HOSTS: "10.0.0.1, caddy.internal",
      STOREFRONT_API_TIMEOUT_MS: "4500",
    });

    expect(cfg).toEqual({
      nodeEnv: "production",
      deploymentEnv: "production",
      allowPublicIndexing: true,
      backendOrigin: "https://api.internal:8443",
      internalHmacSecret: VALID_TEST_SECRET,
      baseDomain: "commerceos.in",
      trustForwardedHost: true,
      trustedProxyHosts: ["10.0.0.1", "caddy.internal"],
      requestTimeoutMs: 4500,
    });
  });

  it("ensures no client component or browser module imports server-only modules", () => {
    const srcRoot = path.resolve(import.meta.dirname, "..");
    const files = collectTsFiles(srcRoot);
    const forbiddenImports = ["env.server", "server-client", "lib/security", "lib/tenant"];

    for (const file of files) {
      const content = fs.readFileSync(file, "utf8");
      const isClientFile =
        /^["']use client["'];?/m.test(content) || file.endsWith("browser-client.ts");
      if (!isClientFile) {
        continue;
      }
      for (const forbidden of forbiddenImports) {
        expect(content, `${file} must not import ${forbidden}`).not.toContain(forbidden);
      }
    }
  });
});
