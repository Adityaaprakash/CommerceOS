import type { MerchantWorkspaceSummary, SessionResponse } from "@commerceos/api-client";
import type { MerchantApiError } from "../../lib/api/errors";

export type MerchantAuthStatus =
  | "initializing"
  | "anonymous"
  | "authenticated"
  | "challenge_required"
  | "mfa_enrollment_required"
  | "session_expired"
  | "access_unavailable";

export interface MerchantSessionIdentity {
  readonly userId: string | null;
  readonly displayName: string;
  readonly emailMasked: string | null;
  readonly emailVerified: boolean;
  readonly mfaEnabled: boolean;
  readonly mfaVerifiedAt: string | null;
  readonly stepUpExpiresAt: string | null;
  readonly idleExpiresAt: string | null;
  readonly absoluteExpiresAt: string | null;
  readonly authState: SessionResponse["authState"] | null;
}

export interface MerchantLogoutResult {
  readonly ok: boolean;
  readonly error?: MerchantApiError;
}

export interface MerchantAuthState {
  readonly status: MerchantAuthStatus;
  readonly identity: MerchantSessionIdentity | null;
  readonly workspaces: readonly MerchantWorkspaceSummary[];
  readonly workspaceLabel: string;
  readonly logoutError: string | null;
  readonly accessError: MerchantApiError | null;
  readonly isSigningOut: boolean;
}
