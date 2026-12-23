import { type ReactNode } from "react";
import { LoadingIndicator } from "@commerceos/ui";
import { AuthLayout } from "../auth/AuthLayout";
import { useMerchantWorkspace } from "./WorkspaceContext";
import { WorkspaceSelectionPage } from "./WorkspaceSelectionPage";

export function RequireMerchantWorkspace({ children }: { readonly children: ReactNode }) {
  const { status } = useMerchantWorkspace();

  if (status === "initializing") {
    return (
      <AuthLayout
        title="Loading workspaces"
        description="Checking your authorized merchant memberships."
      >
        <div className="flex justify-center py-6">
          <LoadingIndicator label="Loading authorized workspaces…" />
        </div>
      </AuthLayout>
    );
  }

  if (status === "switching") {
    return (
      <AuthLayout
        title="Switching workspace"
        description="Clearing previous workspace cache and verifying target access."
      >
        <div className="flex justify-center py-6">
          <LoadingIndicator label="Switching workspace…" />
        </div>
      </AuthLayout>
    );
  }

  if (
    status === "selection_required" ||
    status === "no_accessible_workspaces" ||
    status === "access_revoked" ||
    status === "unavailable"
  ) {
    return <WorkspaceSelectionPage />;
  }

  return <>{children}</>;
}
