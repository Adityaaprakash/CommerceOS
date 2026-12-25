import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { App } from "../App";
import { createMockMerchantApiClient } from "./auth-test-helpers";
import { AppErrorBoundary } from "../components/feedback/ErrorBoundary";
import {
  MerchantApiError,
  normalizeMerchantProblemResponse,
  parseRetryAfterSeconds,
} from "../lib/api/errors";
import { createMerchantApiClient } from "../lib/api/merchant-client";
import { assertNoSecretEnvKeys, loadMerchantRuntimeConfig } from "../lib/config/env";
import { createMerchantQueryClient, shouldRetryMerchantQuery } from "../lib/query/query-client";
import { merchantQueryKeys } from "../lib/query/query-keys";

describe("Phase 9A.1 — merchant foundation, routing, env, API client, and QueryClient", () => {
  it("A10/A11: validates browser env safely and rejects secret-like or insecure prod URLs", () => {
    const prodRel = loadMerchantRuntimeConfig({
      MODE: "production",
      VITE_API_BASE_URL: "/api/v1",
    });
    expect(prodRel).toEqual({
      appEnv: "production",
      apiBaseUrl: "/api/v1",
      isProduction: true,
    });

    const prodHttps = loadMerchantRuntimeConfig({
      VITE_APP_ENV: "production",
      VITE_API_BASE_URL: "https://api.commerceos.example/api/v1/",
    });
    expect(prodHttps.apiBaseUrl).toBe("https://api.commerceos.example/api/v1");

    expect(() =>
      loadMerchantRuntimeConfig({
        VITE_APP_ENV: "production",
        VITE_API_BASE_URL: "http://localhost:8080/api/v1",
      }),
    ).toThrow(/HTTPS/i);

    expect(() =>
      loadMerchantRuntimeConfig({
        VITE_APP_ENV: "production",
        VITE_API_BASE_URL: "https://127.0.0.1:8080/api/v1",
      }),
    ).toThrow(/localhost|loopback/i);

    expect(() =>
      assertNoSecretEnvKeys({
        VITE_API_BASE_URL: "/api/v1",
        VITE_INTERNAL_HMAC_SECRET: "bad",
      }),
    ).toThrow(/Disallowed secret-like/i);
  });

  it("A05/A12/A15: wraps generated API client with credentials, no-store, AbortSignal, and zero token storage", async () => {
    let capturedCsrf: string | null = null;
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      expect(init?.credentials).toBe("include");
      expect(init?.cache).toBe("no-store");
      if (url.endsWith("/auth/csrf")) {
        return new Response(
          JSON.stringify({
            csrfToken: "csrf-mem-1",
            headerName: "X-CSRF-Token",
            audience: "MERCHANT",
          }),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }
      if (url.endsWith("/auth/workspaces")) {
        const hdrs = new Headers(init?.headers);
        expect(hdrs.get("X-Request-Id")).toBeTruthy();
        expect(hdrs.get("X-Tenant-Id")).toBeNull();
        return new Response(JSON.stringify({ workspaces: [] }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      return new Response(null, { status: 404 });
    });

    const client = createMerchantApiClient({
      baseUrl: "/api/v1",
      fetchImpl: fetchMock as unknown as typeof fetch,
      getCsrfToken: () => capturedCsrf,
      setCsrfToken: (t) => {
        capturedCsrf = t;
      },
      getActiveTenantId: () => "11111111-1111-4111-8111-111111111111",
    });

    const csrf = await client.getCsrfToken();
    expect(csrf.csrfToken).toBe("csrf-mem-1");
    expect(capturedCsrf).toBe("csrf-mem-1");
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    const ws = await client.listAuthorizedWorkspaces();
    expect(ws.workspaces).toEqual([]);

    const controller = new AbortController();
    controller.abort();
    const abortClient = createMerchantApiClient({
      baseUrl: "/api/v1",
      fetchImpl: async (_input, init) => {
        if (init?.signal?.aborted) {
          throw new DOMException("Aborted", "AbortError");
        }
        return new Response("{}", {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      },
    });
    await expect(abortClient.getSession(controller.signal)).rejects.toMatchObject({
      kind: "ABORTED",
    });
  });

  it("parses RFC 9457 ProblemDetails safely and sanitizes sensitive internals", () => {
    const err = normalizeMerchantProblemResponse(
      422,
      {
        code: "VALIDATION_FAILED",
        title: "Validation failed",
        detail: "jdbc:postgresql://secret/db password leak",
        traceId: "tr-123",
        violations: [{ pointer: "/email", message: "Email format is invalid." }],
      },
      "30",
    );
    expect(err).toBeInstanceOf(MerchantApiError);
    expect(err.kind).toBe("VALIDATION");
    expect(err.detail).not.toMatch(/jdbc|password/i);
    expect(err.fieldErrors.email).toBe("Email format is invalid.");
    expect(err.retryAfterSeconds).toBe(30);
    expect(parseRetryAfterSeconds("12")).toBe(12);
  });

  it("A13/A14: configures conservative QueryClient retries and tenant-isolated query keys", () => {
    const qc = createMerchantQueryClient();
    expect(qc.getDefaultOptions().mutations?.retry).toBe(false);
    expect(qc.getDefaultOptions().queries?.refetchOnWindowFocus).toBe(false);

    expect(
      shouldRetryMerchantQuery(
        0,
        new MerchantApiError({
          kind: "SERVICE_UNAVAILABLE",
          status: 503,
          code: "AUTH_INFRASTRUCTURE_UNAVAILABLE",
          title: "Unavailable",
          detail: "Retryable",
        }),
      ),
    ).toBe(true);
    expect(
      shouldRetryMerchantQuery(
        0,
        new MerchantApiError({
          kind: "UNAUTHENTICATED",
          status: 401,
          code: "AUTHENTICATION_REQUIRED",
          title: "Auth",
          detail: "No retry",
        }),
      ),
    ).toBe(false);
    expect(
      shouldRetryMerchantQuery(
        0,
        new MerchantApiError({
          kind: "CSRF_INVALID",
          status: 403,
          code: "CSRF_INVALID",
          title: "CSRF",
          detail: "No retry",
        }),
      ),
    ).toBe(false);
    expect(
      shouldRetryMerchantQuery(
        2,
        new MerchantApiError({
          kind: "NETWORK",
          status: 0,
          code: "NETWORK_ERROR",
          title: "Net",
          detail: "Stop after 2",
        }),
      ),
    ).toBe(false);

    const kA = merchantQueryKeys.tenant("tenant-a").orders();
    const kB = merchantQueryKeys.tenant("tenant-b").orders();
    expect(kA).toEqual(["merchant", "tenant", "tenant-a", "orders"]);
    expect(kB).toEqual(["merchant", "tenant", "tenant-b", "orders"]);
    expect(kA[2]).not.toBe(kB[2]);
  });

  it("A07/A08/A09: resolves public, orders workspace, access-denied, and not-found routes + error boundary", async () => {
    const authClient = createMockMerchantApiClient({
      request: vi.fn(async () => ({ items: [], hasMore: false })) as never,
    });
    const unauthClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({ authenticated: false, audience: "MERCHANT" as const })),
    });

    const { unmount: u1 } = render(
      <MemoryRouter initialEntries={["/auth/login"]}>
        <App apiClient={unauthClient} />
      </MemoryRouter>,
    );
    expect(await screen.findByRole("heading", { name: /^sign in$/i })).toBeInTheDocument();
    u1();

    const { unmount: u2 } = render(
      <MemoryRouter initialEntries={["/orders"]}>
        <App apiClient={authClient} />
      </MemoryRouter>,
    );
    expect(
      await screen.findByRole("heading", { name: "Orders" }, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(await screen.findByText("Order queue", {}, { timeout: 5000 })).toBeInTheDocument();
    u2();

    const { unmount: u3 } = render(
      <MemoryRouter initialEntries={["/access-denied"]}>
        <App apiClient={authClient} />
      </MemoryRouter>,
    );
    expect(await screen.findByRole("heading", { name: /access denied/i })).toBeInTheDocument();
    u3();

    const { unmount: u4 } = render(
      <MemoryRouter initialEntries={["/nonexistent-route"]}>
        <App apiClient={authClient} />
      </MemoryRouter>,
    );
    expect(await screen.findByRole("heading", { name: /page not found/i })).toBeInTheDocument();
    u4();

    const Boom = () => {
      throw new Error("Sensitive SQL crash");
    };
    const spy = vi.spyOn(console, "error").mockImplementation(() => {});
    render(
      <AppErrorBoundary>
        <Boom />
      </AppErrorBoundary>,
    );
    expect(screen.getByRole("heading", { name: /something went wrong/i })).toBeInTheDocument();
    expect(screen.queryByText(/SQL crash/i)).not.toBeInTheDocument();
    spy.mockRestore();
  });
});
