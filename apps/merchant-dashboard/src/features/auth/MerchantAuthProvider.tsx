import { type ReactNode, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import type { MerchantWorkspaceSummary, SessionResponse } from "@commerceos/api-client";
import { useMerchantRuntime } from "../../app/providers/MerchantRuntimeContext";
import {
  getMerchantErrorMessage,
  isMerchantApiError,
  type MerchantApiError,
} from "../../lib/api/errors";
import { MerchantAuthContext, type MerchantAuthContextValue } from "./MerchantAuthContext";
import type {
  MerchantAuthState,
  MerchantAuthStatus,
  MerchantLogoutResult,
  MerchantSessionIdentity,
} from "./auth-types";

function mapSessionIdentity(session: SessionResponse): MerchantSessionIdentity {
  return {
    userId: session.userId ?? null,
    displayName: session.displayName?.trim() || session.emailMasked?.trim() || "Merchant user",
    emailMasked: session.emailMasked ?? null,
    emailVerified: Boolean(session.emailVerified),
    mfaEnabled: Boolean(session.mfaEnabled),
    mfaVerifiedAt: session.mfaVerifiedAt ?? null,
    stepUpExpiresAt: session.stepUpExpiresAt ?? null,
    idleExpiresAt: session.idleExpiresAt ?? null,
    absoluteExpiresAt: session.absoluteExpiresAt ?? null,
    authState: session.authState ?? null,
  };
}

function classifyAuthenticatedStatus(session: SessionResponse): MerchantAuthStatus {
  if (session.authState === "MFA_CHALLENGE") {
    return "challenge_required";
  }
  if (session.authState === "MFA_ENROLL_REQUIRED") {
    return "mfa_enrollment_required";
  }
  return "authenticated";
}

function formatWorkspaceLabel(workspaces: readonly MerchantWorkspaceSummary[]): string {
  if (workspaces.length === 0) {
    return "No workspace assigned";
  }
  const first = workspaces[0];
  const primaryName = first?.name?.trim() || first?.slug?.trim() || "Assigned workspace";
  if (workspaces.length === 1) {
    return primaryName;
  }
  return `${primaryName} (+${workspaces.length - 1})`;
}

const INITIAL_AUTH_STATE: MerchantAuthState = {
  status: "initializing",
  identity: null,
  workspaces: [],
  workspaceLabel: "Loading workspace…",
  logoutError: null,
  accessError: null,
  isSigningOut: false,
};

function isOutageError(error: MerchantApiError): boolean {
  return (
    error.kind === "NETWORK" ||
    error.kind === "SERVICE_UNAVAILABLE" ||
    error.kind === "SERVER_ERROR"
  );
}

export function MerchantAuthProvider({ children }: { readonly children: ReactNode }) {
  const { apiClient, csrfManager, setApiErrorHandler } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const [state, setState] = useState<MerchantAuthState>(INITIAL_AUTH_STATE);

  const authEpochRef = useRef(0);
  const statusRef = useRef<MerchantAuthStatus>("initializing");
  const sessionCheckInFlightRef = useRef<Promise<void> | null>(null);

  const commitState = useCallback((next: MerchantAuthState) => {
    statusRef.current = next.status;
    setState(next);
  }, []);

  const ensureCsrf = useCallback(async (): Promise<string> => {
    return csrfManager.ensureToken(async () => {
      const res = await apiClient.getCsrfToken();
      return res.csrfToken ?? null;
    });
  }, [apiClient, csrfManager]);

  const purgeClientSessionData = useCallback(() => {
    void queryClient.cancelQueries();
    queryClient.clear();
    csrfManager.reset();
  }, [csrfManager, queryClient]);

  const loadWorkspacesSafely = useCallback(
    async (epoch: number) => {
      try {
        const res = await apiClient.listAuthorizedWorkspaces();
        if (epoch !== authEpochRef.current) {
          return;
        }
        const list = res.workspaces ?? [];
        setState((prev) => {
          if (epoch !== authEpochRef.current || prev.status !== "authenticated") {
            return prev;
          }
          return {
            ...prev,
            workspaces: list,
            workspaceLabel: formatWorkspaceLabel(list),
          };
        });
      } catch (error) {
        if (epoch !== authEpochRef.current) {
          return;
        }
        if (isMerchantApiError(error) && error.kind === "UNAUTHENTICATED") {
          authEpochRef.current += 1;
          purgeClientSessionData();
          commitState({
            status: "session_expired",
            identity: null,
            workspaces: [],
            workspaceLabel: "Session expired",
            logoutError: null,
            accessError: null,
            isSigningOut: false,
          });
          return;
        }
        setState((prev) => {
          if (epoch !== authEpochRef.current || prev.status !== "authenticated") {
            return prev;
          }
          return {
            ...prev,
            workspaces: [],
            workspaceLabel: "Workspace unavailable",
          };
        });
      }
    },
    [apiClient, commitState, purgeClientSessionData],
  );

  const applyAuthenticatedSession = useCallback(
    (session: SessionResponse, epoch: number): MerchantAuthStatus => {
      const nextStatus = classifyAuthenticatedStatus(session);
      if (session.csrfToken) {
        csrfManager.setToken(session.csrfToken);
      }
      commitState({
        status: nextStatus,
        identity: mapSessionIdentity(session),
        workspaces: [],
        workspaceLabel:
          nextStatus === "authenticated" ? "Loading workspace…" : "Verification required",
        logoutError: null,
        accessError: null,
        isSigningOut: false,
      });
      if (nextStatus === "authenticated") {
        void loadWorkspacesSafely(epoch);
      }
      return nextStatus;
    },
    [commitState, csrfManager, loadWorkspacesSafely],
  );

  const runSessionCheck = useCallback(
    async (triggeredByUnauthorized: boolean): Promise<void> => {
      if (sessionCheckInFlightRef.current) {
        return sessionCheckInFlightRef.current;
      }

      const epoch = authEpochRef.current;
      const promise = (async () => {
        try {
          const session = await apiClient.getSession();
          if (epoch !== authEpochRef.current) {
            return;
          }
          if (session.authenticated && session.audience === "MERCHANT") {
            applyAuthenticatedSession(session, epoch);
            return;
          }
          if (session.csrfToken) {
            csrfManager.setToken(session.csrfToken);
          }
          if (triggeredByUnauthorized) {
            authEpochRef.current += 1;
            purgeClientSessionData();
          }
          commitState({
            status: triggeredByUnauthorized ? "session_expired" : "anonymous",
            identity: null,
            workspaces: [],
            workspaceLabel: "Signed out",
            logoutError: null,
            accessError: null,
            isSigningOut: false,
          });
        } catch (error) {
          if (epoch !== authEpochRef.current) {
            return;
          }
          if (isMerchantApiError(error) && error.kind === "ABORTED") {
            return;
          }
          if (isMerchantApiError(error) && error.kind === "UNAUTHENTICATED") {
            if (triggeredByUnauthorized) {
              authEpochRef.current += 1;
              purgeClientSessionData();
            }
            commitState({
              status: triggeredByUnauthorized ? "session_expired" : "anonymous",
              identity: null,
              workspaces: [],
              workspaceLabel: "Signed out",
              logoutError: null,
              accessError: null,
              isSigningOut: false,
            });
            return;
          }
          const apiErr = isMerchantApiError(error) ? error : null;
          if (apiErr && isOutageError(apiErr)) {
            commitState({
              status: "access_unavailable",
              identity: null,
              workspaces: [],
              workspaceLabel: "Access unavailable",
              logoutError: null,
              accessError: apiErr,
              isSigningOut: false,
            });
            return;
          }
          commitState({
            status: "access_unavailable",
            identity: null,
            workspaces: [],
            workspaceLabel: "Access unavailable",
            logoutError: null,
            accessError: apiErr,
            isSigningOut: false,
          });
        } finally {
          sessionCheckInFlightRef.current = null;
        }
      })();

      sessionCheckInFlightRef.current = promise;
      return promise;
    },
    [apiClient, applyAuthenticatedSession, commitState, csrfManager, purgeClientSessionData],
  );

  useEffect(() => {
    void runSessionCheck(false);
  }, [runSessionCheck]);

  useEffect(() => {
    setApiErrorHandler((error) => {
      const current = statusRef.current;
      if (current === "initializing" || current === "anonymous" || current === "session_expired") {
        return;
      }
      if (error.kind === "UNAUTHENTICATED") {
        void runSessionCheck(true);
      } else if (error.kind === "MFA_VERIFICATION_REQUIRED") {
        void runSessionCheck(false);
      } else if (error.kind === "MFA_ENROLL_REQUIRED") {
        void runSessionCheck(false);
      }
    });
    return () => {
      setApiErrorHandler(null);
    };
  }, [runSessionCheck, setApiErrorHandler]);

  const login = useCallback<MerchantAuthContextValue["login"]>(
    async (email, password) => {
      const epoch = authEpochRef.current + 1;
      authEpochRef.current = epoch;
      try {
        const csrf = await ensureCsrf();
        const session = await apiClient.login({ email: email.trim(), password }, csrf);
        if (epoch !== authEpochRef.current) {
          return statusRef.current;
        }
        return applyAuthenticatedSession(session, epoch);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, applyAuthenticatedSession, csrfManager, ensureCsrf],
  );

  const verifyMfaChallenge = useCallback<MerchantAuthContextValue["verifyMfaChallenge"]>(
    async (code) => {
      const epoch = authEpochRef.current + 1;
      authEpochRef.current = epoch;
      try {
        const csrf = await ensureCsrf();
        const session = await apiClient.verifyMfaChallenge({ code: code.trim() }, csrf);
        if (epoch !== authEpochRef.current) {
          return statusRef.current;
        }
        return applyAuthenticatedSession(session, epoch);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, applyAuthenticatedSession, csrfManager, ensureCsrf],
  );

  const recoverMfa = useCallback<MerchantAuthContextValue["recoverMfa"]>(
    async (recoveryCode) => {
      const epoch = authEpochRef.current + 1;
      authEpochRef.current = epoch;
      try {
        const csrf = await ensureCsrf();
        const session = await apiClient.recoverMfa({ recoveryCode: recoveryCode.trim() }, csrf);
        if (epoch !== authEpochRef.current) {
          return statusRef.current;
        }
        return applyAuthenticatedSession(session, epoch);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, applyAuthenticatedSession, csrfManager, ensureCsrf],
  );

  const logout = useCallback<
    MerchantAuthContextValue["logout"]
  >(async (): Promise<MerchantLogoutResult> => {
    setState((prev) => ({ ...prev, isSigningOut: true, logoutError: null }));
    try {
      const csrf = await ensureCsrf();
      await apiClient.logout(csrf);
      authEpochRef.current += 1;
      purgeClientSessionData();
      commitState({
        status: "anonymous",
        identity: null,
        workspaces: [],
        workspaceLabel: "Signed out",
        logoutError: null,
        accessError: null,
        isSigningOut: false,
      });
      return { ok: true };
    } catch (error) {
      if (isMerchantApiError(error) && error.kind === "UNAUTHENTICATED") {
        authEpochRef.current += 1;
        purgeClientSessionData();
        commitState({
          status: "anonymous",
          identity: null,
          workspaces: [],
          workspaceLabel: "Signed out",
          logoutError: null,
          accessError: null,
          isSigningOut: false,
        });
        return { ok: true };
      }
      if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
        csrfManager.reset();
      }
      const message = `Sign-out could not be confirmed on the server. ${getMerchantErrorMessage(error)}`;
      setState((prev) => ({ ...prev, isSigningOut: false, logoutError: message }));
      return { ok: false, error: isMerchantApiError(error) ? error : undefined };
    }
  }, [apiClient, commitState, csrfManager, ensureCsrf, purgeClientSessionData]);

  const requestPasswordReset = useCallback<MerchantAuthContextValue["requestPasswordReset"]>(
    async (email) => {
      try {
        const csrf = await ensureCsrf();
        return await apiClient.requestPasswordReset({ email: email.trim() }, csrf);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, csrfManager, ensureCsrf],
  );

  const resetPassword = useCallback<MerchantAuthContextValue["resetPassword"]>(
    async (token, newPassword) => {
      try {
        const csrf = await ensureCsrf();
        return await apiClient.resetPassword({ token, newPassword }, csrf);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, csrfManager, ensureCsrf],
  );

  const verifyEmail = useCallback<MerchantAuthContextValue["verifyEmail"]>(
    async (token) => {
      try {
        const csrf = await ensureCsrf();
        return await apiClient.verifyEmail({ token }, csrf);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, csrfManager, ensureCsrf],
  );

  const resendVerification = useCallback<MerchantAuthContextValue["resendVerification"]>(
    async (email) => {
      try {
        const csrf = await ensureCsrf();
        return await apiClient.resendVerification({ email: email.trim() }, csrf);
      } catch (error) {
        if (isMerchantApiError(error) && error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        throw error;
      }
    },
    [apiClient, csrfManager, ensureCsrf],
  );

  const clearLogoutError = useCallback(() => {
    setState((prev) => ({ ...prev, logoutError: null }));
  }, []);

  const refreshSession = useCallback(async () => {
    await runSessionCheck(false);
  }, [runSessionCheck]);

  const contextValue = useMemo<MerchantAuthContextValue>(
    () => ({
      ...state,
      refreshSession,
      login,
      verifyMfaChallenge,
      recoverMfa,
      logout,
      requestPasswordReset,
      resetPassword,
      verifyEmail,
      resendVerification,
      clearLogoutError,
    }),
    [
      state,
      refreshSession,
      login,
      verifyMfaChallenge,
      recoverMfa,
      logout,
      requestPasswordReset,
      resetPassword,
      verifyEmail,
      resendVerification,
      clearLogoutError,
    ],
  );

  return (
    <MerchantAuthContext.Provider value={contextValue}>{children}</MerchantAuthContext.Provider>
  );
}
