import { type ReactNode } from "react";
import type { WorkspacePermission } from "@commerceos/api-client";
import { AccessDeniedState } from "../../components/feedback/FoundationStates";
import { useMerchantWorkspace } from "../workspace/WorkspaceContext";
import { createPermissionEvaluator } from "./permissions";

export function RequireRoutePermission({
  routeId,
  children,
}: {
  readonly routeId: string;
  readonly children: ReactNode;
}) {
  const { status, activeWorkspace } = useMerchantWorkspace();
  const evaluator = createPermissionEvaluator(activeWorkspace, status === "ready");

  if (!evaluator.canAccessRoute(routeId)) {
    return (
      <AccessDeniedState
        title="Permission required"
        description="Your role in the active workspace does not allow access to this section."
      />
    );
  }

  return <>{children}</>;
}

export interface PermissionGateProps {
  readonly anyOf?: readonly WorkspacePermission[];
  readonly allOf?: readonly WorkspacePermission[];
  readonly ownerOnly?: boolean;
  readonly mode?: "hide" | "disable";
  readonly deniedReason?: string;
  readonly children: ReactNode;
  readonly fallback?: ReactNode;
}

/**
 * Reusable action-level authorization guard for merchant feature modules (9B–9G).
 * Strictly hides or wraps unavailable controls in the UI; backend endpoints always enforce
 * authorization independently.
 */
export function PermissionGate({
  anyOf,
  allOf,
  ownerOnly = false,
  mode = "hide",
  deniedReason = "Your current workspace role does not have permission for this action.",
  children,
  fallback = null,
}: PermissionGateProps) {
  const { status, activeWorkspace } = useMerchantWorkspace();
  const evaluator = createPermissionEvaluator(activeWorkspace, status === "ready");

  const allowed =
    evaluator.ready &&
    (!ownerOnly || evaluator.isOwner) &&
    (!anyOf || anyOf.length === 0 || evaluator.hasAnyPermission(anyOf)) &&
    (!allOf || allOf.length === 0 || evaluator.hasAllPermissions(allOf));

  if (allowed) {
    return <>{children}</>;
  }

  if (mode === "disable") {
    return (
      <div
        aria-disabled="true"
        data-permission-denied="true"
        className="inline-flex flex-col gap-1 opacity-60"
        title={deniedReason}
      >
        <div className="pointer-events-none select-none">{children}</div>
        <span className="text-xs text-ink-muted">{deniedReason}</span>
      </div>
    );
  }

  return <>{fallback}</>;
}
