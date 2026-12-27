import { QueryClient } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type {
  MerchantWorkspaceSummary,
  PaymentConnectionListResponse,
  PaymentConnectionTestResponse,
  PaymentConnectionView,
} from "@commerceos/api-client";
import { AppProviders } from "../app/providers/AppProviders";
import { AppRouter } from "../app/routing/AppRouter";
import {
  containsMaskedPlaceholder,
  validatePaymentConnectionForm,
} from "../features/payments/validation/payments-validation";
import { MerchantApiError } from "../lib/api/errors";
import { createMockMerchantApiClient } from "./auth-test-helpers";

const OWNER_KITROOM: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "OWNER",
  effectivePermissions: [
    "INTEGRATIONS_MANAGE",
    "STORE_SETTINGS_MANAGE",
    "TAX_MANAGE",
    "INVENTORY_MANAGE",
    "ORDER_VIEW",
    "FINANCE_EXPORT",
  ],
  extraPermissions: [],
  mfaMandatory: true,
};

const FINANCE_ONLY: MerchantWorkspaceSummary = {
  tenantId: "tenant-kitroom",
  slug: "kitroom",
  name: "Kitroom",
  systemRole: "FINANCE",
  effectivePermissions: ["ORDER_VIEW", "FINANCE_EXPORT", "REFUND_INITIATE"],
  extraPermissions: [],
  mfaMandatory: false,
};

function makeConn(overrides?: Partial<PaymentConnectionView>): PaymentConnectionView {
  return {
    id: "pconn-1111",
    connectionRef: "pconn_abc123456789",
    provider: "RAZORPAY",
    mode: "TEST",
    externalAccountId: "acc_kitroom_test",
    keyIdMasked: "rzp_test_****1234",
    webhookSecretConfigured: true,
    encryptionKeyId: "kek-local-v1",
    credentialVersion: 1,
    status: "ACTIVE",
    validationStatus: "UNVERIFIED",
    lastValidatedAt: undefined,
    lastValidationError: undefined,
    version: 1,
    createdAt: "2026-12-27T05:00:00Z",
    updatedAt: "2026-12-27T05:00:00Z",
    ...overrides,
  };
}

function renderPayments(apiClient: ReturnType<typeof createMockMerchantApiClient>) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={["/payments"]}>
      <AppProviders queryClient={queryClient} apiClient={apiClient}>
        <AppRouter />
      </AppProviders>
    </MemoryRouter>,
  );
}

afterEach(() => {
  vi.restoreAllMocks();
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("Phase 9G.2 payment connection validation helpers", () => {
  it("enforces mode-matched Razorpay Key ID prefixes, secret bounds, and rejects masked placeholders", () => {
    expect(containsMaskedPlaceholder("rzp_test_****1234")).toBe(true);
    expect(containsMaskedPlaceholder("REDACTED")).toBe(true);

    const testErrs = validatePaymentConnectionForm(
      {
        externalAccountId: "bad space",
        keyId: "rzp_live_1234567890",
        keySecret: "rzp_****_secret",
        webhookSecret: "short",
        acknowledgeLiveRisk: false,
      },
      "TEST",
    );
    expect(testErrs.externalAccountId).toBeTruthy();
    expect(testErrs.keyId).toMatch(/rzp_test_/);
    expect(testErrs.keySecret).toMatch(/masked placeholder/i);
    expect(testErrs.webhookSecret).toMatch(/12 to 128/);

    const liveErrs = validatePaymentConnectionForm(
      {
        externalAccountId: "acc_kitroom_live",
        keyId: "rzp_live_1234567890",
        keySecret: "synthetic_live_secret_12345",
        webhookSecret: "",
        acknowledgeLiveRisk: false,
      },
      "LIVE",
    );
    expect(liveErrs.acknowledgeLiveRisk).toBeTruthy();
  });
});

describe("Phase 9G.2 PaymentsPage workflows", () => {
  it("configures TEST connection with step-up MFA retry, clears secrets, tests connectivity, and handles 412 rotation conflict", async () => {
    let connections: PaymentConnectionView[] = [];
    let requireStepUpOnce = true;
    let failRotate412Once = true;

    const requestMock = vi.fn(
      async (path: string, opts?: { method?: string; body?: unknown; ifMatchVersion?: number }) => {
        if (path === "/merchant/integrations/payments" && opts?.method === "GET") {
          return { connections } satisfies PaymentConnectionListResponse;
        }
        if (path === "/merchant/integrations/payments/pconn-1111" && opts?.method === "GET") {
          return connections[0];
        }
        if (path === "/merchant/integrations/payments" && opts?.method === "PUT") {
          if (requireStepUpOnce) {
            requireStepUpOnce = false;
            throw new MerchantApiError({
              kind: "MFA_STEP_UP_REQUIRED",
              status: 403,
              code: "MFA_STEP_UP_REQUIRED",
              title: "Step-up MFA required",
              detail: "Fresh MFA required.",
            });
          }
          if (opts.ifMatchVersion !== undefined && failRotate412Once) {
            failRotate412Once = false;
            connections = [makeConn({ version: 2, credentialVersion: 2 })];
            throw new MerchantApiError({
              kind: "PRECONDITION_FAILED",
              status: 412,
              code: "PRECONDITION_FAILED",
              title: "Precondition failed",
              detail: "Payment connection ETag/version mismatch; reload and retry.",
            });
          }
          const created = makeConn({
            version: opts.ifMatchVersion ? 3 : 1,
            credentialVersion: opts.ifMatchVersion ? 3 : 1,
          });
          connections = [created];
          return created;
        }
        if (path === "/merchant/integrations/payments/test?mode=TEST" && opts?.method === "POST") {
          connections = [
            {
              ...connections[0]!,
              validationStatus: "VERIFIED",
              lastValidatedAt: "2026-12-27T05:10:00Z",
              version: 2,
            },
          ];
          return {
            id: "pconn-1111",
            connectionRef: "pconn_abc123456789",
            mode: "TEST",
            validationStatus: "VERIFIED",
            validatedAt: "2026-12-27T05:10:00Z",
            safeSummary: "Credentials verified.",
            version: 2,
          } satisfies PaymentConnectionTestResponse;
        }
        throw new Error(`Unexpected request: ${opts?.method} ${path}`);
      },
    );

    const stepUpMock = vi.fn(async () => ({
      mfaVerifiedAt: new Date().toISOString(),
      stepUpExpiresAt: new Date(Date.now() + 600_000).toISOString(),
    }));

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
      stepUpMfa: stepUpMock,
    });
    renderPayments(apiClient);

    expect(
      await screen.findByText(/REAL_RAZORPAY_TEST_VERIFICATION_PENDING/, undefined, {
        timeout: 5000,
      }),
    ).toBeInTheDocument();

    fireEvent.click(await screen.findByRole("button", { name: "Configure TEST" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText(/External Razorpay account ID/i), {
      target: { value: "acc_kitroom_test" },
    });
    fireEvent.change(within(dialog).getByLabelText(/Razorpay TEST Key ID/i), {
      target: { value: "rzp_test_9G2Key123456" },
    });
    const secretInput = within(dialog).getByLabelText(/Razorpay Key Secret/i);
    expect(secretInput).toHaveAttribute("type", "password");
    fireEvent.change(secretInput, { target: { value: "synthetic_secret_9g2_xyz" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save TEST credentials" }));

    // Step-up MFA dialog appears and replays request cleanly on valid TOTP.
    const mfaHeading = await screen.findByText(/Confirm your identity/i);
    const mfaDialog = mfaHeading.closest("[role='dialog']") as HTMLElement;
    fireEvent.change(within(mfaDialog).getByLabelText(/6-digit|verification code/i), {
      target: { value: "123456" },
    });
    fireEvent.click(within(mfaDialog).getByRole("button", { name: /Verify/i }));

    expect(await screen.findByText("Razorpay TEST connection configured")).toBeInTheDocument();
    expect(screen.getByText("rzp_test_****1234")).toBeInTheDocument();
    expect(screen.queryByText("synthetic_secret_9g2_xyz")).not.toBeInTheDocument();

    // Test connection succeeds.
    fireEvent.click(screen.getByRole("button", { name: /Test connection/i }));
    expect(await screen.findByText("Razorpay TEST credentials verified")).toBeInTheDocument();

    // Rotate hits 412 conflict -> reload latest clears secrets cleanly.
    fireEvent.click(screen.getByRole("button", { name: /Rotate credentials/i }));
    const rotDialog = await screen.findByRole("dialog");
    fireEvent.change(within(rotDialog).getByLabelText(/Razorpay TEST Key ID/i), {
      target: { value: "rzp_test_9G2Rot987654" },
    });
    fireEvent.change(within(rotDialog).getByLabelText(/Razorpay Key Secret/i), {
      target: { value: "synthetic_rotated_secret_99" },
    });
    fireEvent.click(within(rotDialog).getByRole("button", { name: "Rotate credentials" }));

    expect(await within(rotDialog).findByText("Connection version conflict")).toBeInTheDocument();
    fireEvent.click(within(rotDialog).getByRole("button", { name: /Reload latest/i }));
    await waitFor(() => {
      expect(within(rotDialog).getByLabelText(/Razorpay Key Secret/i)).toHaveValue("");
    });
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);
  });

  it("blocks disabling when unresolved attempts exist and clears secrets when cancelling step-up MFA", async () => {
    const conn = makeConn();
    const requestMock = vi.fn(async (path: string, opts?: { method?: string }) => {
      if (path === "/merchant/integrations/payments" && opts?.method === "GET") {
        return { connections: [conn] };
      }
      if (
        path === "/merchant/integrations/payments/pconn-1111/disable" &&
        opts?.method === "POST"
      ) {
        throw new MerchantApiError({
          kind: "CONFLICT",
          status: 409,
          code: "INVALID_TRANSITION",
          title: "Invalid transition",
          detail: "Cannot disable connection while unresolved payment attempts or refunds exist.",
        });
      }
      if (path === "/merchant/integrations/payments" && opts?.method === "PUT") {
        throw new MerchantApiError({
          kind: "MFA_STEP_UP_REQUIRED",
          status: 403,
          code: "MFA_STEP_UP_REQUIRED",
          title: "Step-up MFA required",
          detail: "Fresh MFA required.",
        });
      }
      throw new Error(`Unexpected request: ${opts?.method} ${path}`);
    });

    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [OWNER_KITROOM] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderPayments(apiClient);

    expect(
      await screen.findByText("rzp_test_****1234", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();

    // Disable blocked cleanly.
    fireEvent.click(screen.getByRole("button", { name: "Disable" }));
    const confirm = await screen.findByRole("dialog");
    fireEvent.click(within(confirm).getByRole("button", { name: "Disable connection" }));
    expect(
      await screen.findByText(/unresolved payment attempts or refunds exist/i),
    ).toBeInTheDocument();

    // Rotate -> MFA cancel clears secret input.
    fireEvent.click(screen.getByRole("button", { name: /Rotate credentials/i }));
    const dlg = await screen.findByRole("dialog");
    fireEvent.change(within(dlg).getByLabelText(/Razorpay TEST Key ID/i), {
      target: { value: "rzp_test_Cancel987654" },
    });
    fireEvent.change(within(dlg).getByLabelText(/Razorpay Key Secret/i), {
      target: { value: "cancel_secret_value_12345" },
    });
    fireEvent.click(within(dlg).getByRole("button", { name: "Rotate credentials" }));

    const mfaHeading = await screen.findByText(/Confirm your identity/i);
    const mfaDialog = mfaHeading.closest("[role='dialog']") as HTMLElement;
    fireEvent.click(within(mfaDialog).getByRole("button", { name: "Cancel" }));
    expect(await within(dlg).findByText(/Step-up verification cancelled/i)).toBeInTheDocument();
    expect(within(dlg).getByLabelText(/Razorpay Key Secret/i)).toHaveValue("");
  });

  it("shows scope boundary without calling integrations API for FINANCE role", async () => {
    const requestMock = vi.fn(async (path: string) => {
      throw new Error(`Should not fetch: ${path}`);
    });
    const apiClient = createMockMerchantApiClient({
      listAuthorizedWorkspaces: vi.fn(async () => ({ workspaces: [FINANCE_ONLY] })),
      request: requestMock as ReturnType<typeof createMockMerchantApiClient>["request"],
    });
    renderPayments(apiClient);

    expect(
      await screen.findByText("Gateway credentials restricted", undefined, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByText("Cash on Delivery (COD) configuration boundary")).toBeInTheDocument();
    expect(requestMock).not.toHaveBeenCalled();
  });
});
