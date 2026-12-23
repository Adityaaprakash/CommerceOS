import { useMemo } from "react";
import { ArrowRight, Store } from "lucide-react";
import { Link } from "react-router";
import { Badge, Button, EmptyState } from "@commerceos/ui";
import { PageHeader, SurfaceCard } from "../components/layout/PagePrimitives";
import { MERCHANT_ROUTE_ICONS } from "../components/navigation/nav-config";
import {
  MERCHANT_MODULE_ROUTES,
  MERCHANT_NAV_GROUPS,
  type MerchantModuleRoute,
} from "../app/routing/routes";
import { createPermissionEvaluator } from "../features/permissions/permissions";
import { useMerchantWorkspace } from "../features/workspace/WorkspaceContext";

export function OverviewPage() {
  const { status, activeWorkspace } = useMerchantWorkspace();
  const evaluator = useMemo(
    () => createPermissionEvaluator(activeWorkspace, status === "ready"),
    [activeWorkspace, status],
  );
  const operationalGroups = MERCHANT_NAV_GROUPS.filter((group) => group.id !== "overview");

  return (
    <div className="space-y-6">
      <PageHeader
        title="Merchant workspace"
        description="Operational shell and navigation structure are ready. Live business metrics, orders, and catalog data connect in subsequent Phase 9 modules."
        actions={<Badge tone="neutral">Operational shell</Badge>}
      />

      <SurfaceCard
        title="Workspace directory"
        description="No live sales, order, or customer metrics are displayed here before backend module integration. Only sections permitted for your workspace role are listed."
      >
        <div className="space-y-6">
          {operationalGroups.map((group) => {
            const routes = MERCHANT_MODULE_ROUTES.filter(
              (route) => route.group === group.id && evaluator.canAccessRoute(route.id),
            );
            if (routes.length === 0) {
              return null;
            }
            return (
              <section key={group.id} aria-labelledby={`overview-group-${group.id}`}>
                <h3
                  id={`overview-group-${group.id}`}
                  className="mb-3 text-xs font-semibold uppercase tracking-[0.06em] text-ink-muted"
                >
                  {group.label}
                </h3>
                <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
                  {routes.map((route) => {
                    const Icon = MERCHANT_ROUTE_ICONS[route.id] ?? Store;
                    return (
                      <Link
                        key={route.id}
                        to={route.path}
                        className="group flex flex-col justify-between rounded-[8px] border border-border bg-surface p-4 transition-colors hover:border-border-hover hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                      >
                        <div className="space-y-2">
                          <div className="flex items-center justify-between gap-2">
                            <span className="inline-flex min-w-0 items-center gap-2">
                              <span className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-[6px] border border-border bg-surface-subtle text-ink">
                                <Icon className="h-3.5 w-3.5" aria-hidden="true" />
                              </span>
                              <span className="truncate text-sm font-semibold text-ink">
                                {route.label}
                              </span>
                            </span>
                            <span className="shrink-0 text-[11px] font-medium text-ink-muted">
                              Phase {route.phase}
                            </span>
                          </div>
                          <p className="text-xs leading-relaxed text-ink-muted">
                            {route.description}
                          </p>
                        </div>
                        <span className="mt-3 inline-flex items-center gap-1 text-xs font-medium text-ink">
                          Open section
                          <ArrowRight
                            className="h-3 w-3 transition-transform group-hover:translate-x-0.5 motion-reduce:transition-none"
                            aria-hidden="true"
                          />
                        </span>
                      </Link>
                    );
                  })}
                </div>
              </section>
            );
          })}
        </div>
      </SurfaceCard>
    </div>
  );
}

export function PlaceholderModulePage({ route }: { readonly route: MerchantModuleRoute }) {
  return (
    <div className="space-y-6">
      <PageHeader
        title={route.label}
        description={route.description}
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: route.label }]}
        actions={<Badge tone="neutral">Phase {route.phase}</Badge>}
      />

      <SurfaceCard>
        <EmptyState
          title={`${route.label} module scheduled`}
          description={`${route.description} This module is not implemented yet (scheduled for Phase ${route.phase}).`}
          action={
            <Button asChild variant="outline" size="md">
              <Link to="/">Back to overview</Link>
            </Button>
          }
        />
      </SurfaceCard>
    </div>
  );
}
