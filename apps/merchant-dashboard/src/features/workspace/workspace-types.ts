import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import type { MerchantApiError } from "../../lib/api/errors";

export type MerchantWorkspaceStatus =
  | "initializing"
  | "selection_required"
  | "switching"
  | "ready"
  | "no_accessible_workspaces"
  | "access_revoked"
  | "unavailable";

export type TenantLifecycleHint = "ACTIVE" | "RESTRICTED" | "SUSPENDED" | null;

export interface WorkspaceRequestScope {
  readonly authEpoch: number;
  readonly workspaceEpoch: number;
  readonly tenantId: string | null;
}

export interface WorkspaceSwitchResult {
  readonly ok: boolean;
  readonly reason?:
    | "UNAUTHENTICATED"
    | "NOT_AUTHORIZED"
    | "STALE_SWITCH"
    | "REVOKED"
    | "UNAVAILABLE";
  readonly error?: MerchantApiError;
}

export interface MerchantWorkspaceState {
  readonly status: MerchantWorkspaceStatus;
  readonly workspaces: readonly MerchantWorkspaceSummary[];
  readonly activeWorkspace: MerchantWorkspaceSummary | null;
  readonly activeTenantId: string | null;
  readonly workspaceEpoch: number;
  readonly tenantStatusHint: TenantLifecycleHint;
  readonly switchError: string | null;
  readonly accessError: MerchantApiError | null;
  readonly isRefreshing: boolean;
  readonly pendingMutationCount: number;
}
