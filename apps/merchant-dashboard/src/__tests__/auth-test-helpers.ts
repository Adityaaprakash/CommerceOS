import { vi } from "vitest";
import type { SessionResponse, WorkspaceListResponse } from "@commerceos/api-client";
import type { MerchantApiClient } from "../lib/api/merchant-client";

export const AUTHENTICATED_SESSION_FIXTURE: SessionResponse = {
  authenticated: true,
  audience: "MERCHANT",
  userId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  displayName: "Kitroom Ops",
  emailMasked: "o***@kitroom.example",
  emailVerified: true,
  authState: "AUTHENTICATED",
  mfaEnabled: true,
  csrfToken: "csrf-session-token-fixture",
};

export const WORKSPACE_LIST_FIXTURE: WorkspaceListResponse = {
  workspaces: [
    {
      tenantId: "11111111-1111-4111-8111-111111111111",
      name: "Kitroom",
      slug: "kitroom",
      systemRole: "OWNER",
      effectivePermissions: ["ORDER_VIEW", "CATALOG_READ", "CATALOG_WRITE"],
      extraPermissions: [],
      mfaMandatory: true,
    },
  ],
};

export function createMockMerchantApiClient(
  overrides?: Partial<MerchantApiClient>,
): MerchantApiClient {
  return {
    baseUrl: "/api/v1",
    request: vi.fn(),
    getCsrfToken: vi.fn(async () => ({
      csrfToken: "csrf-preauth-fixture",
      headerName: "X-CSRF-Token",
      audience: "MERCHANT" as const,
    })),
    getSession: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
    login: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
    logout: vi.fn(async () => undefined),
    verifyEmail: vi.fn(async () => ({ accepted: true, message: "Verified." })),
    resendVerification: vi.fn(async () => ({
      accepted: true,
      message: "If eligible, a verification email has been sent.",
    })),
    requestPasswordReset: vi.fn(async () => ({
      accepted: true,
      message: "If eligible, a password reset link has been sent.",
    })),
    resetPassword: vi.fn(async () => ({ accepted: true, message: "Password updated." })),
    verifyMfaChallenge: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
    recoverMfa: vi.fn(async () => AUTHENTICATED_SESSION_FIXTURE),
    enrollMfa: vi.fn(),
    confirmMfaEnrollment: vi.fn(),
    stepUpMfa: vi.fn(),
    listAuthorizedWorkspaces: vi.fn(async () => WORKSPACE_LIST_FIXTURE),
    submitSelfServiceSignup: vi.fn(async () => ({
      accepted: true,
      status: "VERIFICATION_PENDING",
      message: "If signup is eligible, check your email for verification instructions.",
    })),
    provisionSelfServiceWorkspace: vi.fn(async () => ({
      tenantId: "22222222-2222-4222-8222-222222222222",
      slug: "new-store",
      primaryHost: "new-store.commerceos.test",
      status: "ACTIVE" as const,
      storefrontPublished: false,
      ownerRole: "OWNER",
      mfaEnrollmentRequired: true,
      idempotentReplay: false,
    })),
    listMerchantProducts: vi.fn(async () => ({ items: [], hasMore: false })),
    ...overrides,
  };
}
