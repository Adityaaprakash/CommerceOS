import { type ReactNode, useCallback, useEffect, useMemo, useState } from "react";
import { zodResolver } from "@hookform/resolvers/zod";
import { useForm } from "react-hook-form";
import { ShieldCheck } from "lucide-react";
import { Alert, Button, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../lib/api/errors";
import { useMerchantAuth } from "../auth/MerchantAuthContext";
import { merchantTotpCodeSchema, type MerchantTotpCodeInput } from "../auth/auth-validation";
import { createPermissionEvaluator } from "../permissions/permissions";
import { useMerchantWorkspace } from "../workspace/WorkspaceContext";
import {
  StepUpContext,
  type StepUpContextValue,
  type StepUpOutcome,
  type StepUpRequest,
} from "./StepUpContext";

interface PendingChallenge {
  readonly request: StepUpRequest;
  readonly authEpoch: number;
  readonly workspaceEpoch: number;
  readonly tenantId: string | null;
  readonly resolve: (outcome: StepUpOutcome) => void;
}

interface PendingChallengeStore {
  get(): PendingChallenge | null;
  set(challenge: PendingChallenge | null): void;
}

function createPendingChallengeStore(): PendingChallengeStore {
  let current: PendingChallenge | null = null;
  return {
    get: () => current,
    set: (next) => {
      current = next;
    },
  };
}

const STEP_UP_BUFFER_MS = 10_000;

function computeIsStepUpFresh(stepUpExpiresAt: string | null | undefined): boolean {
  if (!stepUpExpiresAt) {
    return false;
  }
  const expiresMs = Date.parse(stepUpExpiresAt);
  if (Number.isNaN(expiresMs)) {
    return false;
  }
  return expiresMs - Date.now() > STEP_UP_BUFFER_MS;
}

/**
 * Reusable MFA step-up coordinator backed strictly by `POST /api/v1/auth/mfa/step-up`.
 * NOTE: Backend step-up freshness (`mfa_verified_at`) is session-bound (10m merchant window), not
 * tenant- or operation-bound. Frontend guards cancel pending challenges immediately on workspace
 * switch, logout, session expiry, or permission revocation so operations never silently execute
 * against an unexpected workspace.
 */
export function StepUpProvider({ children }: { readonly children: ReactNode }) {
  const { apiClient, csrfManager } = useMerchantRuntime();
  const {
    status: authStatus,
    identity,
    authEpoch,
    getCurrentAuthEpoch,
    refreshSession,
  } = useMerchantAuth();
  const {
    status: workspaceStatus,
    activeWorkspace,
    activeTenantId,
    workspaceEpoch,
  } = useMerchantWorkspace();

  const [pending, setPending] = useState<PendingChallenge | null>(null);
  const [serverError, setServerError] = useState<string | null>(null);
  const [localStepUp, setLocalStepUp] = useState<{
    readonly authEpoch: number;
    readonly expiresAt: string;
  } | null>(null);
  const pendingStore = useMemo(() => createPendingChallengeStore(), []);

  const form = useForm<MerchantTotpCodeInput>({
    resolver: zodResolver(merchantTotpCodeSchema),
    defaultValues: { code: "" },
  });

  const settleChallenge = useCallback(
    (outcome: StepUpOutcome) => {
      const current = pendingStore.get();
      pendingStore.set(null);
      setPending(null);
      setServerError(null);
      form.reset({ code: "" });
      current?.resolve(outcome);
    },
    [form, pendingStore],
  );

  const computeChallengeInvalidReason = useCallback(
    (
      challenge: PendingChallenge | null,
    ): "LOGGED_OUT" | "WORKSPACE_CHANGED" | "PERMISSION_REVOKED" | null => {
      if (!challenge) {
        return null;
      }
      if (authStatus !== "authenticated" || challenge.authEpoch !== authEpoch) {
        return "LOGGED_OUT";
      }
      if (
        workspaceStatus !== "ready" ||
        challenge.workspaceEpoch !== workspaceEpoch ||
        challenge.tenantId !== activeTenantId
      ) {
        return "WORKSPACE_CHANGED";
      }
      if (challenge.request.requiredPermission) {
        const evaluator = createPermissionEvaluator(activeWorkspace, true);
        if (!evaluator.hasPermission(challenge.request.requiredPermission)) {
          return "PERMISSION_REVOKED";
        }
      }
      return null;
    },
    [activeTenantId, activeWorkspace, authEpoch, authStatus, workspaceEpoch, workspaceStatus],
  );

  // Resolve and clear invalidated external promise inside effect without calling setState synchronously
  useEffect(() => {
    const current = pendingStore.get();
    const invalidReason = computeChallengeInvalidReason(current);
    if (current && invalidReason) {
      pendingStore.set(null);
      form.reset({ code: "" });
      current.resolve({ ok: false, reason: invalidReason });
    }
  }, [computeChallengeInvalidReason, form, pendingStore]);

  const activePending = computeChallengeInvalidReason(pending) === null ? pending : null;

  const activeLocalExpiresAt =
    authStatus === "authenticated" && localStepUp?.authEpoch === authEpoch
      ? localStepUp.expiresAt
      : null;
  const effectiveExpiresAt = activeLocalExpiresAt ?? identity?.stepUpExpiresAt ?? null;
  const isStepUpFresh = computeIsStepUpFresh(effectiveExpiresAt);

  const requestStepUp = useCallback<StepUpContextValue["requestStepUp"]>(
    (request) => {
      if (authStatus !== "authenticated") {
        return Promise.resolve({ ok: false, reason: "LOGGED_OUT" });
      }
      if (request.requiredPermission) {
        const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
        if (!evaluator.hasPermission(request.requiredPermission)) {
          return Promise.resolve({ ok: false, reason: "PERMISSION_REVOKED" });
        }
      }
      if (
        !request.forceFresh &&
        computeIsStepUpFresh(activeLocalExpiresAt ?? identity?.stepUpExpiresAt)
      ) {
        return Promise.resolve({
          ok: true,
          mfaVerifiedAt: identity?.mfaVerifiedAt ?? null,
          stepUpExpiresAt: activeLocalExpiresAt ?? identity?.stepUpExpiresAt ?? null,
          reusedFreshWindow: true,
        });
      }

      if (pendingStore.get()) {
        settleChallenge({ ok: false, reason: "REPLACED" });
      }

      return new Promise<StepUpOutcome>((resolve) => {
        const challenge: PendingChallenge = {
          request,
          authEpoch: getCurrentAuthEpoch(),
          workspaceEpoch,
          tenantId: activeTenantId,
          resolve,
        };
        pendingStore.set(challenge);
        setServerError(null);
        form.reset({ code: "" });
        setPending(challenge);
      });
    },
    [
      activeTenantId,
      activeWorkspace,
      authStatus,
      form,
      getCurrentAuthEpoch,
      identity?.mfaVerifiedAt,
      identity?.stepUpExpiresAt,
      activeLocalExpiresAt,
      pendingStore,
      settleChallenge,
      workspaceEpoch,
      workspaceStatus,
    ],
  );

  const handleSubmit = form.handleSubmit(async (values) => {
    const current = pendingStore.get();
    if (!current) {
      return;
    }
    setServerError(null);
    try {
      const csrf = await csrfManager.ensureToken(async () => {
        const res = await apiClient.getCsrfToken();
        return res.csrfToken ?? null;
      });
      const res = await apiClient.stepUpMfa({ code: values.code.trim() }, csrf);

      if (
        pendingStore.get() !== current ||
        current.authEpoch !== getCurrentAuthEpoch() ||
        current.workspaceEpoch !== workspaceEpoch ||
        current.tenantId !== activeTenantId
      ) {
        settleChallenge({ ok: false, reason: "WORKSPACE_CHANGED" });
        return;
      }

      if (res.csrfToken) {
        csrfManager.setToken(res.csrfToken);
      }
      if (res.stepUpExpiresAt) {
        setLocalStepUp({ authEpoch: getCurrentAuthEpoch(), expiresAt: res.stepUpExpiresAt });
      }
      void refreshSession();
      settleChallenge({
        ok: true,
        mfaVerifiedAt: res.mfaVerifiedAt ?? null,
        stepUpExpiresAt: res.stepUpExpiresAt ?? null,
        reusedFreshWindow: false,
      });
    } catch (error) {
      if (isMerchantApiError(error)) {
        if (error.kind === "UNAUTHENTICATED") {
          settleChallenge({ ok: false, reason: "LOGGED_OUT" });
          void refreshSession();
          return;
        }
        if (error.kind === "CSRF_INVALID") {
          csrfManager.reset();
        }
        if (error.kind === "RATE_LIMITED") {
          setServerError(
            error.retryAfterSeconds
              ? `Too many verification attempts. Please wait ${error.retryAfterSeconds} seconds.`
              : "Too many verification attempts. Please wait before trying again.",
          );
          return;
        }
      }
      setServerError(getMerchantErrorMessage(error));
    }
  });

  const value = useMemo<StepUpContextValue>(
    () => ({
      isStepUpFresh,
      isOpen: Boolean(activePending),
      requestStepUp,
    }),
    [isStepUpFresh, activePending, requestStepUp],
  );

  return (
    <StepUpContext.Provider value={value}>
      {children}
      <Dialog
        open={Boolean(activePending)}
        onClose={() => settleChallenge({ ok: false, reason: "CANCELLED" })}
        title="Verify your identity"
        description={
          activePending
            ? `Confirm your authenticator code to continue: ${activePending.request.reason}`
            : undefined
        }
        closeLabel="Cancel step-up verification"
        footer={
          <>
            <Button
              variant="outline"
              size="md"
              onClick={() => settleChallenge({ ok: false, reason: "CANCELLED" })}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              form="merchant-step-up-form"
              size="md"
              loading={form.formState.isSubmitting}
            >
              Verify & continue
            </Button>
          </>
        }
      >
        <form
          id="merchant-step-up-form"
          onSubmit={(event) => void handleSubmit(event)}
          noValidate
          className="space-y-4"
        >
          <div className="flex items-start gap-2 rounded-[6px] border border-border bg-surface-subtle p-3 text-xs text-ink-muted">
            <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-ink" aria-hidden="true" />
            <span>
              Fresh verification elevates your current session briefly (10-minute window). Sensitive
              operations are never automatically replayed across workspaces.
            </span>
          </div>

          {serverError ? (
            <Alert tone="danger" title="Verification failed">
              {serverError}
            </Alert>
          ) : null}

          <Field
            id="step-up-totp-code"
            label="6-digit authenticator code"
            description="Paste or type the current code from your authenticator app."
            error={form.formState.errors.code?.message}
          >
            <Input
              id="step-up-totp-code"
              type="text"
              inputMode="numeric"
              autoComplete="one-time-code"
              maxLength={6}
              invalid={Boolean(form.formState.errors.code)}
              className="min-h-11 font-mono tracking-[0.2em]"
              {...form.register("code")}
            />
          </Field>
        </form>
      </Dialog>
    </StepUpContext.Provider>
  );
}
