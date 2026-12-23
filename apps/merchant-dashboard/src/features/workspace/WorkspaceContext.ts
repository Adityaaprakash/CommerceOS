import { createContext, useContext } from "react";
import type {
  MerchantWorkspaceState,
  WorkspaceRequestScope,
  WorkspaceSwitchResult,
} from "./workspace-types";

export interface MerchantWorkspaceContextValue extends MerchantWorkspaceState {
  selectWorkspace(tenantId: string): Promise<WorkspaceSwitchResult>;
  refreshWorkspaces(): Promise<void>;
  clearSwitchError(): void;
  captureRequestScope(): WorkspaceRequestScope;
  isScopeCurrent(scope: WorkspaceRequestScope): boolean;
  beginPendingMutation(tenantId: string): () => void;
}

export const MerchantWorkspaceContext = createContext<MerchantWorkspaceContextValue | null>(null);

export function useMerchantWorkspace(): MerchantWorkspaceContextValue {
  const ctx = useContext(MerchantWorkspaceContext);
  if (!ctx) {
    throw new Error("useMerchantWorkspace must be used within WorkspaceProvider.");
  }
  return ctx;
}
