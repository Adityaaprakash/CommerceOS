import { createContext, useContext } from "react";
import type { WorkspacePermission } from "@commerceos/api-client";

export interface StepUpRequest {
  readonly reason: string;
  readonly requiredPermission?: WorkspacePermission;
  readonly forceFresh?: boolean;
}

export type StepUpOutcome =
  | {
      readonly ok: true;
      readonly mfaVerifiedAt: string | null;
      readonly stepUpExpiresAt: string | null;
      readonly reusedFreshWindow: boolean;
    }
  | {
      readonly ok: false;
      readonly reason:
        | "CANCELLED"
        | "EXPIRED"
        | "WORKSPACE_CHANGED"
        | "LOGGED_OUT"
        | "PERMISSION_REVOKED"
        | "UNAVAILABLE"
        | "REPLACED";
    };

export interface StepUpContextValue {
  readonly isStepUpFresh: boolean;
  readonly isOpen: boolean;
  requestStepUp(request: StepUpRequest): Promise<StepUpOutcome>;
}

export const StepUpContext = createContext<StepUpContextValue | null>(null);

export function useStepUp(): StepUpContextValue {
  const ctx = useContext(StepUpContext);
  if (!ctx) {
    throw new Error("useStepUp must be used within StepUpProvider.");
  }
  return ctx;
}
