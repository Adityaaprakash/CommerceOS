import { createContext, useContext } from "react";
import type { GenericAcceptedResponse } from "@commerceos/api-client";
import type { MerchantAuthState, MerchantLogoutResult } from "./auth-types";

export interface MerchantAuthContextValue extends MerchantAuthState {
  readonly authEpoch: number;
  getCurrentAuthEpoch(): number;
  refreshSession(): Promise<void>;
  login(email: string, password: string): Promise<MerchantAuthState["status"]>;
  verifyMfaChallenge(code: string): Promise<MerchantAuthState["status"]>;
  recoverMfa(recoveryCode: string): Promise<MerchantAuthState["status"]>;
  logout(): Promise<MerchantLogoutResult>;
  requestPasswordReset(email: string): Promise<GenericAcceptedResponse>;
  resetPassword(token: string, newPassword: string): Promise<GenericAcceptedResponse>;
  verifyEmail(token: string): Promise<GenericAcceptedResponse>;
  resendVerification(email: string): Promise<GenericAcceptedResponse>;
  clearLogoutError(): void;
}

export const MerchantAuthContext = createContext<MerchantAuthContextValue | null>(null);

export function useMerchantAuth(): MerchantAuthContextValue {
  const ctx = useContext(MerchantAuthContext);
  if (!ctx) {
    throw new Error("useMerchantAuth must be used within MerchantAuthProvider.");
  }
  return ctx;
}
