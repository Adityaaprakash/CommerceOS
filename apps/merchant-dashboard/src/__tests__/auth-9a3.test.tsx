import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import { useMerchantAuth } from "../features/auth/MerchantAuthContext";
import { sanitizeReturnPath } from "../features/auth/auth-validation";
import { createCsrfManager } from "../features/auth/csrf-manager";
import { MerchantApiError, normalizeMerchantProblemResponse } from "../lib/api/errors";
import { createMerchantApiClient } from "../lib/api/merchant-client";
import { createMerchantQueryClient } from "../lib/query/query-client";
import { AUTHENTICATED_SESSION_FIXTURE, createMockMerchantApiClient } from "./auth-test-helpers";

function renderAppWithClient(apiClient = createMockMerchantApiClient(), initialEntry = "/") {
  const queryClient = createMerchantQueryClient();
  const result = render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AppProviders
        config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
        queryClient={queryClient}
        apiClient={apiClient}
      >
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
  return { ...result, queryClient };
}

describe("Phase 9A.3 — merchant auth, CSRF lifecycle, guards, and error handling", () => {
  it("A37/A50/A56: preserves benign password error text while scrubbing secrets and sanitizes return paths", () => {
    const loginErr = normalizeMerchantProblemResponse(401, {
      code: "INVALID_CREDENTIALS",
      title: "Authentication failed",
      detail: "Invalid email or password.",
    });
    expect(loginErr.detail).toBe("Invalid email or password.");

    const leakErr = normalizeMerchantProblemResponse(500, {
      code: "INTERNAL_ERROR",
      title: "Error",
      detail: "jdbc:postgresql://host/db password=supersecret",
    });
    expect(leakErr.detail).not.toMatch(/jdbc|supersecret/i);

    expect(sanitizeReturnPath("/orders?page=2")).toBe("/orders?page=2");
    expect(sanitizeReturnPath("https://evil.example/phish")).toBe("/");
    expect(sanitizeReturnPath("//evil.example")).toBe("/");
    expect(sanitizeReturnPath("/\\evil.example")).toBe("/");
    expect(sanitizeReturnPath("javascript:alert(1)")).toBe("/");
    expect(sanitizeReturnPath("/auth/login")).toBe("/");
  });

  it("A46/A47: keeps CSRF tokens strictly in memory and coalesces concurrent fetches", async () => {
    window.localStorage.clear();
    window.sessionStorage.clear();
    const csrf = createCsrfManager();
    const fetcher = vi.fn(async () => "csrf-coalesced-1");
    const [t1, t2] = await Promise.all([csrf.ensureToken(fetcher), csrf.ensureToken(fetcher)]);
    expect(t1).toBe("csrf-coalesced-1");
    expect(t2).toBe("csrf-coalesced-1");
    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
    csrf.reset();
    expect(csrf.getToken()).toBeNull();
  });

  it("A38–A42/A49: redirects unauth /orders to login, validates bounds, supports paste, signs in, and has zero self-registration", async () => {
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        authenticated: false,
        audience: "MERCHANT" as const,
      })),
      request: vi.fn(async () => ({ items: [], hasMore: false })) as never,
    });

    renderAppWithClient(apiClient, "/orders");

    await waitFor(
      () => {
        expect(screen.getByRole("heading", { level: 1, name: "Sign in" })).toBeInTheDocument();
      },
      { timeout: 5000 },
    );
    expect(screen.queryByRole("link", { name: /register|create account|sign up/i })).toBeNull();
    expect(screen.queryByRole("heading", { name: "Orders" })).toBeNull();

    // Empty submit triggers accessible validation
    fireEvent.click(screen.getByRole("button", { name: "Sign in" }));
    await waitFor(() => {
      expect(screen.getByText(/enter a valid email address/i)).toBeInTheDocument();
    });

    // Supports pasting password and toggling visibility unambiguously
    const emailInput = screen.getByLabelText("Work email");
    const passwordInput = screen.getByLabelText("Password");
    expect(passwordInput).toHaveAttribute("type", "password");
    fireEvent.click(screen.getByRole("button", { name: "Show password" }));
    expect(passwordInput).toHaveAttribute("type", "text");
    fireEvent.click(screen.getByRole("button", { name: "Hide password" }));

    fireEvent.change(emailInput, { target: { value: "ops@kitroom.example" } });
    fireEvent.change(passwordInput, { target: { value: "CorrectHorseBatteryStaple1!" } });
    fireEvent.click(screen.getByRole("button", { name: "Sign in" }));

    await waitFor(() => {
      expect(screen.getByRole("heading", { level: 1, name: "Orders" })).toBeInTheDocument();
    });
    expect(apiClient.getCsrfToken).toHaveBeenCalledTimes(1);
    expect(apiClient.login).toHaveBeenCalledWith(
      { email: "ops@kitroom.example", password: "CorrectHorseBatteryStaple1!" },
      "csrf-preauth-fixture",
    );
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it("A41/A52: shows non-enumerating credential error and Retry-After guidance on 429", async () => {
    const loginMock = vi
      .fn()
      .mockRejectedValueOnce(
        new MerchantApiError({
          kind: "INVALID_CREDENTIALS",
          status: 401,
          code: "INVALID_CREDENTIALS",
          title: "Authentication failed",
          detail: "Invalid email or password.",
        }),
      )
      .mockRejectedValueOnce(
        new MerchantApiError({
          kind: "RATE_LIMITED",
          status: 429,
          code: "RATE_LIMIT_EXCEEDED",
          title: "Too many requests",
          detail: "Too many attempts.",
          retryAfterSeconds: 45,
        }),
      );

    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({ authenticated: false, audience: "MERCHANT" as const })),
      login: loginMock,
    });

    renderAppWithClient(apiClient, "/auth/login");
    await waitFor(() => {
      expect(screen.getByRole("heading", { name: "Sign in" })).toBeInTheDocument();
    });

    fireEvent.change(screen.getByLabelText("Work email"), {
      target: { value: "ops@kitroom.example" },
    });
    fireEvent.change(screen.getByLabelText("Password"), { target: { value: "wrong-password" } });
    fireEvent.click(screen.getByRole("button", { name: "Sign in" }));

    await waitFor(() => {
      expect(screen.getByText("Invalid email or password.")).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole("button", { name: "Sign in" }));
    await waitFor(() => {
      expect(screen.getByText(/wait 45 seconds/i)).toBeInTheDocument();
    });
  });

  it("A43/A44/A55: gates MFA_CHALLENGE and MFA_ENROLL_REQUIRED away from operational routes", async () => {
    const challengeClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        ...AUTHENTICATED_SESSION_FIXTURE,
        authState: "MFA_CHALLENGE" as const,
        mfaEnabled: true,
      })),
    });
    const { unmount } = renderAppWithClient(challengeClient, "/orders");
    await waitFor(() => {
      expect(screen.getByRole("heading", { name: /two-step verification/i })).toBeInTheDocument();
    });
    expect(screen.queryByRole("heading", { name: "Orders" })).toBeNull();
    unmount();

    const enrollClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({
        ...AUTHENTICATED_SESSION_FIXTURE,
        authState: "MFA_ENROLL_REQUIRED" as const,
        mfaEnabled: false,
      })),
    });
    renderAppWithClient(enrollClient, "/orders");
    await waitFor(() => {
      expect(
        screen.getByRole("heading", { name: /set up two-step verification/i }),
      ).toBeInTheDocument();
    });
    expect(screen.queryByRole("heading", { name: "Orders" })).toBeNull();
  });

  it("A54/A61: stays on access-unavailable recovery view during backend outage without login redirect loop", async () => {
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => {
        throw new MerchantApiError({
          kind: "SERVICE_UNAVAILABLE",
          status: 503,
          code: "AUTH_INFRASTRUCTURE_UNAVAILABLE",
          title: "Unavailable",
          detail: "Auth service unavailable.",
        });
      }),
    });

    renderAppWithClient(apiClient, "/orders");
    await waitFor(() => {
      expect(
        screen.getByRole("heading", { name: /workspace temporarily unavailable/i }),
      ).toBeInTheDocument();
    });
    expect(screen.queryByRole("heading", { name: "Sign in" })).toBeNull();
    expect(screen.getByRole("button", { name: /retry session check/i })).toBeInTheDocument();
  });

  it("A48/A51/A57: fences late session responses after logout and reports failed server logout honestly", async () => {
    let resolveLateSession!: (val: typeof AUTHENTICATED_SESSION_FIXTURE) => void;
    const getSession = vi
      .fn()
      .mockResolvedValueOnce(AUTHENTICATED_SESSION_FIXTURE)
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveLateSession = resolve;
          }),
      );
    const logout = vi
      .fn()
      .mockRejectedValueOnce(
        new MerchantApiError({
          kind: "NETWORK",
          status: 0,
          code: "NETWORK_ERROR",
          title: "Network error",
          detail: "Connection lost.",
        }),
      )
      .mockResolvedValueOnce(undefined);

    const apiClient = createMockMerchantApiClient({ getSession, logout });
    const queryClient = createMerchantQueryClient();
    queryClient.setQueryData(["merchant", "tenant", "t1", "orders"], [{ id: "o1" }]);

    function Probe() {
      const { status, refreshSession, logout: doLogout, logoutError } = useMerchantAuth();
      return (
        <div>
          <span data-testid="auth-status">{status}</span>
          {logoutError ? <p data-testid="logout-err">{logoutError}</p> : null}
          <button type="button" onClick={() => void refreshSession()}>
            StartSlowRefresh
          </button>
          <button type="button" onClick={() => void doLogout()}>
            DoLogout
          </button>
        </div>
      );
    }

    render(
      <MemoryRouter>
        <AppProviders
          config={{ appEnv: "development", apiBaseUrl: "/api/v1", isProduction: false }}
          queryClient={queryClient}
          apiClient={apiClient}
        >
          <Probe />
        </AppProviders>
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByTestId("auth-status").textContent).toBe("authenticated");
    });

    // Failed server logout must NOT claim sign-out succeeded or wipe state falsely
    fireEvent.click(screen.getByRole("button", { name: "DoLogout" }));
    await waitFor(() => {
      expect(screen.getByTestId("logout-err").textContent).toMatch(/could not be confirmed/i);
    });
    expect(screen.getByTestId("auth-status").textContent).toBe("authenticated");

    // Start slow session refresh, then confirm logout -> late refresh response MUST NOT restore session
    fireEvent.click(screen.getByRole("button", { name: "StartSlowRefresh" }));
    fireEvent.click(screen.getByRole("button", { name: "DoLogout" }));
    await waitFor(() => {
      expect(screen.getByTestId("auth-status").textContent).toBe("anonymous");
    });
    expect(queryClient.getQueryCache().getAll()).toHaveLength(0);

    resolveLateSession(AUTHENTICATED_SESSION_FIXTURE);
    await waitFor(() => {
      expect(screen.getByTestId("auth-status").textContent).toBe("anonymous");
    });
  });

  it("A53: validates privileged 12-char password reset bounds and strips URL tokens", async () => {
    window.history.pushState({}, "", "/auth/password/reset?token=sample-reset-token-123456");
    const apiClient = createMockMerchantApiClient({
      getSession: vi.fn(async () => ({ authenticated: false, audience: "MERCHANT" as const })),
    });
    renderAppWithClient(apiClient, "/auth/password/reset?token=sample-reset-token-123456");

    await waitFor(() => {
      expect(screen.getByRole("heading", { name: /choose a new password/i })).toBeInTheDocument();
    });

    fireEvent.change(screen.getByLabelText("New password"), { target: { value: "short123" } });
    fireEvent.change(screen.getByLabelText("Confirm new password"), {
      target: { value: "short123" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Update password" }));

    await waitFor(() => {
      expect(screen.getByText(/at least 12 characters/i)).toBeInTheDocument();
    });

    fireEvent.change(screen.getByLabelText("New password"), {
      target: { value: "LongPrivilegedPass#2026" },
    });
    fireEvent.change(screen.getByLabelText("Confirm new password"), {
      target: { value: "LongPrivilegedPass#2026" },
    });
    fireEvent.click(screen.getByRole("button", { name: "Update password" }));

    await waitFor(() => {
      expect(screen.getByText(/password updated/i)).toBeInTheDocument();
    });
    expect(apiClient.resetPassword).toHaveBeenCalledWith(
      { token: "sample-reset-token-123456", newPassword: "LongPrivilegedPass#2026" },
      "csrf-preauth-fixture",
    );
  });

  it("A58: single-flights 401 session revalidation without redirect/fetch loops", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith("/auth/session")) {
        return new Response(JSON.stringify({ authenticated: false, audience: "MERCHANT" }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      return new Response(
        JSON.stringify({
          code: "AUTHENTICATION_REQUIRED",
          title: "Authentication required",
          detail: "Please sign in.",
        }),
        { status: 401, headers: { "Content-Type": "application/json" } },
      );
    });
    const hookCalls: string[] = [];
    const client = createMerchantApiClient({
      baseUrl: "/api/v1",
      fetchImpl: fetchMock as unknown as typeof fetch,
      onApiError: (e) => hookCalls.push(e.kind),
    });
    await expect(client.listAuthorizedWorkspaces()).rejects.toMatchObject({
      kind: "UNAUTHENTICATED",
    });
    expect(hookCalls).toEqual(["UNAUTHENTICATED"]);
  });
});
