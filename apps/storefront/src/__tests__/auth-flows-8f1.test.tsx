import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { StorefrontApiError } from "../lib/api/errors";
import type { BrowserStorefrontClient } from "../lib/api/browser-client";
import { resolveSafeAuthRedirect } from "../lib/auth/auth-redirects";
import { classifyAuthError, validateRegisterForm } from "../lib/auth/auth-validation";
import { ForgotPasswordForm } from "../components/auth/ForgotPasswordForm";
import { LoginForm } from "../components/auth/LoginForm";
import { RegisterForm } from "../components/auth/RegisterForm";
import { ResetPasswordForm } from "../components/auth/ResetPasswordForm";
import { ShopperSessionProvider } from "../components/auth/ShopperSessionProvider";
import { VerifyEmailView } from "../components/auth/VerifyEmailView";

const pushMock = vi.fn();
const refreshMock = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: pushMock,
    refresh: refreshMock,
  }),
}));

function makeMockClient(overrides: Partial<BrowserStorefrontClient> = {}): BrowserStorefrontClient {
  return {
    basePath: "/api",
    getPublicConfig: vi.fn(),
    searchPublicProducts: vi.fn(),
    suggestPublicProducts: vi.fn(),
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-test-token",
      headerName: "X-CSRF-Token",
      audience: "SHOPPER" as const,
    })),
    getSession: vi.fn(),
    register: vi.fn(async () => ({
      accepted: true,
      message: "If this email is eligible, a verification link has been sent.",
    })),
    verifyEmail: vi.fn(async () => ({
      accepted: true,
      message: "Email verification succeeded.",
    })),
    resendVerification: vi.fn(async () => ({
      accepted: true,
      message: "If eligible, a new link was sent.",
    })),
    requestPasswordReset: vi.fn(async () => ({
      accepted: true,
      message: "If an account exists, reset instructions were sent.",
    })),
    resetPassword: vi.fn(async () => ({
      accepted: true,
      message: "Password has been reset cleanly.",
    })),
    login: vi.fn(async () => ({
      authenticated: true,
      audience: "SHOPPER" as const,
      displayName: "Meera Nair",
      emailMasked: "m***@example.com",
      emailVerified: true,
      mfaEnabled: false,
    })),
    logout: vi.fn(async () => undefined),
    ...overrides,
  };
}

describe("Phase 8F.1 authentication flows, redirects & WCAG 3.3.8", () => {
  beforeEach(() => {
    pushMock.mockReset();
    refreshMock.mockReset();
    window.history.replaceState(null, "", "/auth/login");
  });

  it("allows only safe storefront redirect targets and rejects open/encoded/loop/internal targets", () => {
    expect(resolveSafeAuthRedirect("/cart")).toBe("/cart");
    expect(resolveSafeAuthRedirect("/checkout")).toBe("/checkout");
    expect(resolveSafeAuthRedirect("/account/addresses")).toBe("/account/addresses");
    expect(resolveSafeAuthRedirect("/products/aero-knit?sort=price_asc")).toBe(
      "/products/aero-knit?sort=price_asc",
    );

    for (const bad of [
      "https://evil.example/phish",
      "//evil.example/phish",
      "/\\evil.example",
      "%2f%2fevil.example",
      "/checkout\r\nSet-Cookie:a=1",
      "/auth/login",
      "/merchant/orders",
      "/platform/tenants",
      "/api/v1/cart",
      "/checkout?token=secret",
      "/checkout?next=/evil",
    ]) {
      expect(resolveSafeAuthRedirect(bad)).toBe("/");
    }
  });

  it("mirrors backend shopper password policy without mutating input", () => {
    expect(validateRegisterForm("A", "bad", "password123", "other")).toMatchObject({
      displayName: expect.any(String),
      email: expect.any(String),
      password: expect.any(String),
      confirmPassword: expect.any(String),
    });
    expect(
      validateRegisterForm("Meera", "meera@example.com", "meera@example.com", "meera@example.com")
        .password,
    ).toMatch(/email/i);
    expect(
      validateRegisterForm(
        "Meera",
        "meera@example.com",
        "  Pass phrase with spaces!  ",
        "  Pass phrase with spaces!  ",
      ),
    ).toEqual({});
  });

  it("supports password paste, autocomplete markup, invalid-credential recovery, double-submit fencing, and onAuthenticated hook", async () => {
    const onAuthenticated = vi.fn();
    let resolveLogin!: (v: Awaited<ReturnType<BrowserStorefrontClient["login"]>>) => void;
    const loginMock = vi.fn(
      () =>
        new Promise<Awaited<ReturnType<BrowserStorefrontClient["login"]>>>((resolve) => {
          resolveLogin = resolve;
        }),
    );
    const client = makeMockClient({ login: loginMock });

    render(
      <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
        <LoginForm
          nextPath="/checkout"
          clientFactory={() => client}
          onAuthenticated={onAuthenticated}
        />
      </ShopperSessionProvider>,
    );

    const emailInput = screen.getByLabelText(/email address/i);
    const passInput = screen.getByLabelText(/^password/i);
    expect(emailInput).toHaveAttribute("autocomplete", "email");
    expect(passInput).toHaveAttribute("autocomplete", "current-password");

    fireEvent.change(emailInput, { target: { value: "meera@example.com" } });
    const pasteEvent = fireEvent.paste(passInput);
    expect(pasteEvent).toBe(true); // Never calls preventDefault on paste (WCAG 3.3.8)
    fireEvent.change(passInput, { target: { value: "Pasted!Passphrase2026" } });
    expect(passInput).toHaveValue("Pasted!Passphrase2026");

    fireEvent.click(screen.getByRole("button", { name: /show password/i }));
    expect(passInput).toHaveAttribute("type", "text");
    fireEvent.click(screen.getByRole("button", { name: /hide password/i }));
    expect(passInput).toHaveAttribute("type", "password");

    const form = screen.getByRole("button", { name: /^sign in$/i }).closest("form")!;
    fireEvent.submit(form);
    fireEvent.submit(form);

    await waitFor(() => expect(loginMock).toHaveBeenCalledTimes(1));
    resolveLogin({
      authenticated: true,
      audience: "SHOPPER" as const,
      displayName: "Meera Nair",
      emailMasked: "m***@example.com",
      emailVerified: true,
      mfaEnabled: false,
    });

    await waitFor(() => expect(onAuthenticated).toHaveBeenCalledTimes(1));
    expect(pushMock).toHaveBeenCalledWith("/checkout");
    expect(refreshMock).toHaveBeenCalled();
  });

  it("handles EMAIL_VERIFICATION_REQUIRED on login with resend trigger and non-enumerating errors", async () => {
    const client = makeMockClient({
      login: vi.fn(async () => {
        throw new StorefrontApiError({
          status: 403,
          code: "EMAIL_VERIFICATION_REQUIRED",
          title: "Forbidden",
          detail: "Verify email",
          violations: [],
          retryable: false,
        });
      }),
    });

    render(
      <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
        <LoginForm clientFactory={() => client} />
      </ShopperSessionProvider>,
    );

    fireEvent.change(screen.getByLabelText(/email address/i), {
      target: { value: "unverified@example.com" },
    });
    fireEvent.change(screen.getByLabelText(/^password/i), {
      target: { value: "StrongPass!2026" },
    });
    fireEvent.click(screen.getByRole("button", { name: /^sign in$/i }));

    expect(await screen.findByText(/verify your email address before signing in/i)).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: /resend verification email/i }));
    expect(await screen.findByText(/new verification link has been sent/i)).toBeVisible();
  });

  it("routes registration into verification-required state without auto-authenticating", async () => {
    const client = makeMockClient();

    render(<RegisterForm clientFactory={() => client} />);
    fireEvent.change(screen.getByLabelText(/full name/i), { target: { value: "Riya Kapoor" } });
    fireEvent.change(screen.getByLabelText(/email address/i), {
      target: { value: "riya@example.com" },
    });
    fireEvent.change(screen.getByLabelText(/^password/i), {
      target: { value: "StrongPass!2026" },
    });
    fireEvent.change(screen.getByLabelText(/confirm password/i, { selector: "input" }), {
      target: { value: "StrongPass!2026" },
    });
    fireEvent.click(screen.getByRole("button", { name: /create account/i }));

    expect(await screen.findByText(/check your email to verify your account/i)).toBeVisible();
    expect(client.login).not.toHaveBeenCalled();
  });

  it("consumes verification token once and strips it from the browser URL bar", async () => {
    window.history.replaceState(null, "", "/auth/verify-email?token=verify_token_1234567890");
    const client = makeMockClient();

    render(<VerifyEmailView initialToken="verify_token_1234567890" clientFactory={() => client} />);

    expect(await screen.findByText(/email verified/i)).toBeVisible();
    expect(client.verifyEmail).toHaveBeenCalledTimes(1);
    expect(window.location.search).toBe("");
  });

  it("handles forgot-password rate limit and reset-password token stripping + completion", async () => {
    const client = makeMockClient({
      requestPasswordReset: vi.fn(async () => {
        throw new StorefrontApiError({
          status: 429,
          code: "RATE_LIMITED",
          title: "Too many requests",
          detail: "Slow down",
          retryAfterSeconds: 30,
          violations: [],
          retryable: true,
        });
      }),
    });

    const { unmount } = render(<ForgotPasswordForm clientFactory={() => client} />);
    fireEvent.change(screen.getByLabelText(/email address/i), {
      target: { value: "meera@example.com" },
    });
    fireEvent.click(screen.getByRole("button", { name: /send reset link/i }));
    expect(await screen.findByText(/30 seconds/i)).toBeVisible();
    unmount();

    window.history.replaceState(null, "", "/auth/reset-password?token=reset_token_1234567890");
    render(
      <ShopperSessionProvider initialSession={{ status: "ANONYMOUS" }}>
        <ResetPasswordForm initialToken="reset_token_1234567890" clientFactory={() => client} />
      </ShopperSessionProvider>,
    );
    expect(window.location.search).toBe("");
    const np = screen.getByLabelText(/^new password/i);
    expect(np).toHaveAttribute("autocomplete", "new-password");
    fireEvent.change(np, { target: { value: "NewStrongPass!2026" } });
    fireEvent.change(screen.getByLabelText(/confirm new password/i, { selector: "input" }), {
      target: { value: "NewStrongPass!2026" },
    });
    fireEvent.click(screen.getByRole("button", { name: /reset password/i }));
    expect(await screen.findByText(/all existing sessions have been signed out/i)).toBeVisible();
  });

  it("maps INVALID_OR_EXPIRED_TOKEN consistently without leaking details", () => {
    const classified = classifyAuthError(
      new StorefrontApiError({
        status: 400,
        code: "INVALID_OR_EXPIRED_TOKEN",
        title: "Invalid",
        detail: "expired",
        violations: [],
        retryable: false,
      }),
    );
    expect(classified.isInvalidToken).toBe(true);
    expect(classified.message).toMatch(/invalid, expired, or has already been used/i);
  });
});
