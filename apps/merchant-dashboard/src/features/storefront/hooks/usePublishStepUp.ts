import { useStepUp } from "../../mfa/StepUpContext";
import { isMerchantApiError } from "../../../lib/api/errors";

/**
 * Executes a storefront publish or rollback action, retrying once through the reusable MFA
 * step-up modal only when the server returns {@code MFA_STEP_UP_REQUIRED}.
 */
export function usePublishStepUp() {
  const { requestStepUp } = useStepUp();

  return async function runWithStepUp<T>(
    reason: string,
    isCurrent: () => boolean,
    action: () => Promise<T>,
  ): Promise<{ ok: true; value: T } | { ok: false; cancelled: boolean; error?: unknown }> {
    try {
      const value = await action();
      return { ok: true, value };
    } catch (err) {
      if (!isCurrent()) return { ok: false, cancelled: true };
      if (!isMerchantApiError(err) || err.code !== "MFA_STEP_UP_REQUIRED") {
        return { ok: false, cancelled: false, error: err };
      }
      const outcome = await requestStepUp({
        reason,
        requiredPermission: "THEME_PUBLISH",
        forceFresh: true,
      });
      if (!outcome.ok || !isCurrent()) {
        return { ok: false, cancelled: true };
      }
      try {
        const retried = await action();
        return { ok: true, value: retried };
      } catch (retryErr) {
        return { ok: false, cancelled: false, error: retryErr };
      }
    }
  };
}
