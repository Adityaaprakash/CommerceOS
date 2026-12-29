import { ArrowRight, RefreshCw, Store } from "lucide-react";
import { Link, useNavigate } from "react-router";
import { Alert, Badge, Button } from "@commerceos/ui";
import { MERCHANT_PUBLIC_ROUTES } from "../../app/routing/routes";
import { AuthLayout } from "../auth/AuthLayout";
import { useMerchantAuth } from "../auth/MerchantAuthContext";
import { useMerchantWorkspace } from "./WorkspaceContext";
import { formatWorkspaceDisplayName } from "./workspace-routing";

function formatRoleLabel(role: string | undefined): string {
  if (!role) return "Member";
  return role.charAt(0) + role.slice(1).toLowerCase();
}

export function WorkspaceSelectionPage() {
  const {
    status,
    workspaces,
    switchError,
    accessError,
    isRefreshing,
    selectWorkspace,
    refreshWorkspaces,
  } = useMerchantWorkspace();
  const { logout, isSigningOut } = useMerchantAuth();
  const navigate = useNavigate();

  const handleSignOut = () => {
    void logout().then((res) => {
      if (res.ok) {
        navigate(MERCHANT_PUBLIC_ROUTES.login, { replace: true });
      }
    });
  };

  if (status === "no_accessible_workspaces") {
    return (
      <AuthLayout
        title="No workspace access"
        description="Your merchant account does not currently have an active workspace membership."
      >
        <div className="space-y-4">
          <Alert tone="warning" title="Membership required">
            Create your first store workspace or ask your store owner to invite you before
            continuing.
          </Alert>
          <Button asChild className="min-h-11 w-full">
            <Link to={MERCHANT_PUBLIC_ROUTES.signupProvision}>Create your store</Link>
          </Button>
          <Button
            variant="outline"
            className="min-h-11 w-full"
            loading={isRefreshing}
            onClick={() => void refreshWorkspaces()}
          >
            <RefreshCw className="h-4 w-4" aria-hidden="true" />
            Refresh workspaces
          </Button>
          <Button
            variant="ghost"
            className="min-h-11 w-full"
            loading={isSigningOut}
            onClick={handleSignOut}
          >
            Sign out
          </Button>
        </div>
      </AuthLayout>
    );
  }

  if (status === "unavailable") {
    return (
      <AuthLayout
        title="Workspaces unavailable"
        description="We could not verify your authorized workspaces right now."
      >
        <div className="space-y-4">
          <Alert tone="warning" title="Unable to load workspaces">
            {accessError?.detail || switchError || "Please retry in a moment."}
          </Alert>
          <Button
            className="min-h-11 w-full"
            loading={isRefreshing}
            onClick={() => void refreshWorkspaces()}
          >
            Retry workspace discovery
          </Button>
          <Button
            variant="outline"
            className="min-h-11 w-full"
            loading={isSigningOut}
            onClick={handleSignOut}
          >
            Sign out
          </Button>
        </div>
      </AuthLayout>
    );
  }

  const isRevoked = status === "access_revoked";

  return (
    <AuthLayout
      title={isRevoked ? "Workspace access removed" : "Select a workspace"}
      description={
        isRevoked
          ? "Your previous workspace membership is no longer active. Select another authorized workspace or sign out."
          : "Choose which store workspace to open. Permissions and data remain strictly isolated per workspace."
      }
    >
      <div className="space-y-4">
        {switchError ? (
          <Alert tone={isRevoked ? "warning" : "danger"} title="Workspace notice">
            {switchError}
          </Alert>
        ) : null}

        {workspaces.length > 0 ? (
          <ul className="space-y-2" aria-label="Authorized merchant workspaces">
            {workspaces.map((ws) => {
              const id = ws.tenantId ?? "";
              const name = formatWorkspaceDisplayName(ws);
              return (
                <li key={id}>
                  <button
                    type="button"
                    disabled={!id}
                    onClick={() => void selectWorkspace(id)}
                    className="group flex w-full items-center justify-between gap-3 rounded-[8px] border border-border bg-surface p-3.5 text-left transition-colors hover:border-border-hover hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-not-allowed disabled:opacity-50"
                  >
                    <span className="flex min-w-0 items-center gap-3">
                      <span className="inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-[6px] border border-border bg-surface-subtle text-ink">
                        <Store className="h-4 w-4" aria-hidden="true" />
                      </span>
                      <span className="min-w-0">
                        <span className="block truncate text-sm font-semibold text-ink">
                          {name}
                        </span>
                        <span className="mt-0.5 flex items-center gap-2 text-xs text-ink-muted">
                          <Badge tone="neutral">{formatRoleLabel(ws.systemRole)}</Badge>
                        </span>
                      </span>
                    </span>
                    <ArrowRight
                      className="h-4 w-4 shrink-0 text-ink-muted transition-transform group-hover:translate-x-0.5 motion-reduce:transition-none"
                      aria-hidden="true"
                    />
                  </button>
                </li>
              );
            })}
          </ul>
        ) : (
          <Alert tone="warning" title="No remaining workspaces">
            No other active workspaces are currently assigned to your account.
          </Alert>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-4">
          <Button
            variant="ghost"
            size="sm"
            loading={isRefreshing}
            onClick={() => void refreshWorkspaces()}
          >
            Refresh list
          </Button>
          <Button variant="outline" size="sm" loading={isSigningOut} onClick={handleSignOut}>
            Sign out
          </Button>
        </div>
      </div>
    </AuthLayout>
  );
}
