// @vitest-environment node

import { describe, expect, it, vi } from "vitest";
import { createBrowserStorefrontClient } from "../lib/api/browser-client";
import { createServerBackendClient } from "../lib/api/server-client";
import { StorefrontApiError } from "../lib/api/errors";

describe("Storefront API client boundaries (8A.1)", () => {
  it("isolates per-request context across concurrent server clients without leaking headers", async () => {
    const observedCalls: Array<{ url: string; headers: Headers; cache: RequestCache | undefined }> =
      [];

    const fakeFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      observedCalls.push({
        url: String(input),
        headers: new Headers(init?.headers),
        cache: init?.cache,
      });
      return new Response(JSON.stringify({ status: "UP" }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    });

    const clientA = createServerBackendClient({
      backendOrigin: "http://127.0.0.1:8080",
      requestId: "req-tenant-a",
      headers: {
        "x-custom-trace": "trace-a",
        "x-tenant-id": "spoof-a",
        "x-internal-tenant-host": "evil.example",
        cookie: "session=hijack",
      },
      fetchImpl: fakeFetch as unknown as typeof fetch,
    });

    const clientB = createServerBackendClient({
      backendOrigin: "http://127.0.0.1:8080",
      requestId: "req-tenant-b",
      headers: {
        "x-custom-trace": "trace-b",
      },
      fetchImpl: fakeFetch as unknown as typeof fetch,
    });

    await Promise.all([
      clientA.requestJson("/api/v1/storefront/config"),
      clientB.requestJson("/api/v1/storefront/pages/about"),
    ]);

    expect(observedCalls).toHaveLength(2);
    const callA = observedCalls.find((c) => c.headers.get("x-request-id") === "req-tenant-a")!;
    const callB = observedCalls.find((c) => c.headers.get("x-request-id") === "req-tenant-b")!;

    expect(callA.cache).toBe("no-store");
    expect(callB.cache).toBe("no-store");
    expect(callA.headers.get("x-custom-trace")).toBe("trace-a");
    expect(callB.headers.get("x-custom-trace")).toBe("trace-b");

    // Spoofable internal/auth headers must never be copied from caller context
    expect(callA.headers.get("x-tenant-id")).toBeNull();
    expect(callA.headers.get("x-internal-tenant-host")).toBeNull();
    expect(callA.headers.get("cookie")).toBeNull();
  });

  it("rejects absolute URLs, protocol-relative URLs, and path traversal in server-client", async () => {
    const client = createServerBackendClient({
      backendOrigin: "http://127.0.0.1:8080",
      fetchImpl: vi.fn() as unknown as typeof fetch,
    });

    await expect(client.requestJson("https://evil.example/steal")).rejects.toThrow(
      /safe relative path/i,
    );
    await expect(client.requestJson("//evil.example/steal")).rejects.toThrow(/safe relative path/i);
    await expect(client.requestJson("/api/v1/%2e%2e/internal/secrets")).rejects.toThrow(
      /traversal/i,
    );
  });

  it("does not retry non-idempotent mutations and normalizes ProblemDetails", async () => {
    const fakeFetch = vi.fn(async () => {
      return new Response(
        JSON.stringify({
          type: "about:blank",
          title: "Service Unavailable",
          status: 503,
          detail: "Temporary upstream failure",
          instance: "/api/v1/cart/items",
          code: "UPSTREAM_BUSY",
          traceId: "trace-503",
          violations: [],
        }),
        { status: 503, headers: { "content-type": "application/json" } },
      );
    });

    const client = createServerBackendClient({
      backendOrigin: "http://127.0.0.1:8080",
      fetchImpl: fakeFetch as unknown as typeof fetch,
    });

    let caught: unknown;
    try {
      await client.requestJson("/api/v1/cart/items", {
        method: "POST",
        body: JSON.stringify({ sku: "KIT-1" }),
      });
    } catch (error) {
      caught = error;
    }

    expect(fakeFetch).toHaveBeenCalledTimes(1);
    expect(caught).toBeInstanceOf(StorefrontApiError);
    const apiErr = caught as StorefrontApiError;
    expect(apiErr.status).toBe(503);
    expect(apiErr.code).toBe("UPSTREAM_BUSY");
    expect(apiErr.retryable).toBe(true);
  });

  it("executes browser public storefront queries with no-store and omitted credentials", async () => {
    const fakeFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(String(input)).toBe("/api/v1/storefront/products?q=home&sort=NEWEST");
      expect(init?.method).toBe("GET");
      expect(init?.credentials).toBe("omit");
      expect(init?.cache).toBe("no-store");
      return new Response(JSON.stringify({ items: [], nextCursor: null, hasNext: false }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    });

    const browserClient = createBrowserStorefrontClient({
      basePath: "/api/v1",
      fetchImpl: fakeFetch as unknown as typeof fetch,
    });

    const page = await browserClient.searchPublicProducts({ q: "home", sort: "NEWEST" });
    expect(page.items).toEqual([]);
  });
});
