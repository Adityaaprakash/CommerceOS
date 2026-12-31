import { useStepUp } from "../../mfa/StepUpContext";
import { isMerchantApiError } from "../../../lib/api/errors";

export function useDomainStepUp() {
  const { requestStepUp } = useStepUp();

  return async function runWithDomainStepUp<T>(
    reason: string,
    isCurrent: () => boolean,
    action: () => Promise<T>,
  ): Promise<{ ok: true; value: T } | { ok: false; cancelled: boolean; error?: unknown }> {
    try {
      const value = await action();
      return { ok: true, value };
    } catch (err) {
      if (!isCurrent()) {
        return { ok: false, cancelled: true };
      }
      if (!isMerchantApiError(err) || err.kind !== "MFA_STEP_UP_REQUIRED") {
        return { ok: false, cancelled: false, error: err };
      }
      const outcome = await requestStepUp({
        reason,
        requiredPermission: "STORE_SETTINGS_MANAGE",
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
