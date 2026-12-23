import { Link } from "react-router";
import { Button, EmptyState } from "@commerceos/ui";
import { MERCHANT_MODULE_ROUTES, type MerchantModuleRoute } from "../app/routing/routes";

export function OverviewPage() {
  return (
    <div className="space-y-6">
      <div className="space-y-1">
        <h1 className="text-2xl font-semibold tracking-tight text-ink">Merchant workspace</h1>
        <p className="text-sm text-ink-muted">
          Core dashboard foundation ready. Operational modules will populate as subsequent Phase 9
          checkpoints are delivered.
        </p>
      </div>

      <section aria-label="Planned modules" className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
        {MERCHANT_MODULE_ROUTES.filter((r) => r.id !== "overview").map((route) => (
          <Link
            key={route.id}
            to={route.path}
            className="rounded-[8px] border border-border bg-surface p-4 transition-colors hover:border-border-hover focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            <div className="flex items-center justify-between gap-2">
              <span className="text-sm font-medium text-ink">{route.label}</span>
              <span className="text-xs text-ink-muted">Phase {route.phase}</span>
            </div>
            <p className="mt-1.5 text-xs leading-relaxed text-ink-muted">{route.description}</p>
          </Link>
        ))}
      </section>
    </div>
  );
}

export function PlaceholderModulePage({ route }: { readonly route: MerchantModuleRoute }) {
  return (
    <EmptyState
      title={route.label}
      description={`${route.description} This module is not implemented yet (scheduled for Phase ${route.phase}).`}
      action={
        <Button asChild variant="outline" size="md">
          <Link to="/">Back to overview</Link>
        </Button>
      }
    />
  );
}
