import type { QuotaUsageMetricView } from "@commerceos/api-client";
import { Alert, Badge, EmptyState } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  formatQuotaPeriodLabel,
  formatQuotaUsageSummary,
  type BillingBadgeTone,
} from "../billing-format";

export interface UsageQuotasSectionProps {
  readonly quotas: readonly QuotaUsageMetricView[];
  readonly planName?: string | null;
}

function getMetricStatus(metric: QuotaUsageMetricView): {
  readonly tone: BillingBadgeTone;
  readonly label: string;
} {
  if (metric.exceededAfterDowngrade) {
    return { tone: "danger", label: "Over plan limit" };
  }
  if (metric.limitReached) {
    return { tone: "danger", label: "Limit reached" };
  }
  if (!metric.featureEnabled) {
    return { tone: "neutral", label: "Not on plan" };
  }
  if (metric.warningThresholdReached) {
    return { tone: "warning", label: "Approaching limit" };
  }
  return { tone: "success", label: "Healthy" };
}

export function UsageQuotasSection({ quotas, planName }: UsageQuotasSectionProps) {
  if (!quotas || quotas.length === 0) {
    return (
      <SurfaceCard
        title="Plan usage & quotas"
        description="Live PostgreSQL resource counters compared against your active plan entitlements."
      >
        <EmptyState
          title="No active quota telemetry"
          description="Activate or recover a subscription plan to view authoritative resource usage and limits."
        />
      </SurfaceCard>
    );
  }

  const metered = quotas.filter((q) => q.unit !== "DAYS" && q.unit !== "BOOLEAN");
  const capabilities = quotas.filter((q) => q.unit === "DAYS" || q.unit === "BOOLEAN");
  const downgradedOverages = metered.filter((q) => Boolean(q.exceededAfterDowngrade));
  const softWarnings = metered.filter(
    (q) => Boolean(q.warningThresholdReached) && !q.limitReached && !q.exceededAfterDowngrade,
  );
  const hardLimits = metered.filter((q) => Boolean(q.limitReached) && !q.exceededAfterDowngrade);

  return (
    <SurfaceCard
      title="Plan usage & quotas"
      description={`Live PostgreSQL resource counters for ${planName ?? "your current plan"}. Existing records are never automatically deleted after a downgrade.`}
    >
      <div className="space-y-4">
        {downgradedOverages.length > 0 ? (
          <Alert tone="warning" title="Existing usage exceeds downgraded plan limits">
            Your workspace currently uses more resources than the active plan allowance (
            {downgradedOverages.map((m) => m.label ?? m.resourceKey).join(", ")}). CommerceOS never
            deletes your existing products, SKUs, staff, coupons, or domains automatically — you can
            archive/remove excess items or upgrade your plan below to add new ones.
          </Alert>
        ) : null}

        {hardLimits.length > 0 ? (
          <Alert tone="warning" title="Plan quota limit reached">
            You have reached 100% of the plan limit for{" "}
            {hardLimits.map((m) => m.label ?? m.resourceKey).join(", ")}. Free up capacity or
            upgrade your plan below to add more items.
          </Alert>
        ) : null}

        {softWarnings.length > 0 ? (
          <Alert tone="info" title="Approaching plan quota threshold (>= 80%)">
            Usage has reached at least 80% of the plan limit for{" "}
            {softWarnings.map((m) => m.label ?? m.resourceKey).join(", ")}. Consider upgrading soon
            to avoid uninterrupted limits.
          </Alert>
        ) : null}

        <div className="grid grid-cols-1 gap-3 md:grid-cols-2">
          {metered.map((metric) => {
            const key = metric.resourceKey ?? metric.label ?? "quota";
            const status = getMetricStatus(metric);
            const pct = metric.percentUsed;
            const barValue = pct == null ? 0 : Math.min(100, Math.max(0, pct));
            const barColor =
              metric.exceededAfterDowngrade || metric.limitReached
                ? "[&::-webkit-progress-value]:bg-danger-fg [&::-moz-progress-bar]:bg-danger-fg"
                : metric.warningThresholdReached
                  ? "[&::-webkit-progress-value]:bg-warning-fg [&::-moz-progress-bar]:bg-warning-fg"
                  : "[&::-webkit-progress-value]:bg-accent [&::-moz-progress-bar]:bg-accent";

            return (
              <div
                key={key}
                className="min-w-0 rounded-[8px] border border-border bg-surface-subtle/40 p-3.5"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="min-w-0">
                    <p className="text-sm font-medium text-ink">
                      {metric.label ?? metric.resourceKey}
                    </p>
                    <p className="text-xs text-ink-muted">
                      {formatQuotaPeriodLabel(metric.period)}
                    </p>
                  </div>
                  <Badge tone={status.tone}>{status.label}</Badge>
                </div>

                <div className="mt-3 flex flex-wrap items-baseline justify-between gap-2">
                  <span className="text-sm font-semibold tabular-nums text-ink [overflow-wrap:anywhere]">
                    {formatQuotaUsageSummary(metric)}
                  </span>
                  {pct != null && (metric.featureEnabled || (metric.usedValue ?? 0) > 0) ? (
                    <span className="text-xs font-medium tabular-nums text-ink-muted">{pct}%</span>
                  ) : null}
                </div>

                {pct != null ? (
                  <progress
                    aria-label={`${metric.label ?? metric.resourceKey} usage percentage`}
                    max={100}
                    value={barValue}
                    className={`mt-2 h-2 w-full overflow-hidden rounded-full bg-border [&::-webkit-progress-bar]:rounded-full [&::-webkit-progress-bar]:bg-border [&::-webkit-progress-value]:rounded-full ${barColor}`}
                  />
                ) : null}
              </div>
            );
          })}
        </div>

        {capabilities.length > 0 ? (
          <div className="border-t border-border pt-4">
            <h3 className="text-xs font-semibold uppercase tracking-wide text-ink-muted">
              Plan capabilities
            </h3>
            <dl className="mt-2.5 grid grid-cols-1 gap-3 sm:grid-cols-3">
              {capabilities.map((cap) => (
                <div
                  key={cap.resourceKey ?? cap.label}
                  className="min-w-0 rounded-[8px] border border-border bg-surface p-3"
                >
                  <dt className="text-xs text-ink-muted">{cap.label ?? cap.resourceKey}</dt>
                  <dd className="mt-1 flex flex-wrap items-center justify-between gap-2 text-sm font-medium text-ink">
                    <span>{formatQuotaUsageSummary(cap)}</span>
                    <Badge tone={cap.featureEnabled ? "success" : "neutral"}>
                      {cap.featureEnabled ? "Enabled" : "Locked"}
                    </Badge>
                  </dd>
                </div>
              ))}
            </dl>
          </div>
        ) : null}
      </div>
    </SurfaceCard>
  );
}
