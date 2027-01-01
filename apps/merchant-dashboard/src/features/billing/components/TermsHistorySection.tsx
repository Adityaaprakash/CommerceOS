import type { SubscriptionTermsSnapshotView } from "@commerceos/api-client";
import { Badge, EmptyState } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  formatBillingInterval,
  formatBillingTimestamp,
  formatEventLabel,
  formatInrPaise,
  formatSubscriptionState,
} from "../billing-format";

export interface TermsHistorySectionProps {
  readonly history: readonly SubscriptionTermsSnapshotView[];
}

export function TermsHistorySection({ history }: TermsHistorySectionProps) {
  return (
    <SurfaceCard
      title="Subscription history"
      description="Immutable snapshots of plan terms, pricing, and lifecycle state transitions."
    >
      {history.length === 0 ? (
        <EmptyState
          title="No subscription history recorded yet"
          description="Lifecycle changes and pricing snapshots appear here once provisioned."
        />
      ) : (
        <div
          role="region"
          aria-label="Subscription history table"
          tabIndex={0}
          className="w-full overflow-x-auto rounded-[6px] border border-border focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
        >
          <table className="w-full min-w-[680px] border-collapse text-left text-sm">
            <caption className="sr-only">
              Immutable historical subscription pricing and state transitions
            </caption>
            <thead className="border-b border-border bg-surface-subtle text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-muted">
              <tr>
                <th scope="col" className="px-4 py-3">
                  Recorded
                </th>
                <th scope="col" className="px-4 py-3">
                  Event
                </th>
                <th scope="col" className="px-4 py-3">
                  Plan
                </th>
                <th scope="col" className="px-4 py-3">
                  Transition
                </th>
                <th scope="col" className="px-4 py-3 text-right">
                  Base amount
                </th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border bg-surface">
              {history.map((item, idx) => {
                const newState = formatSubscriptionState(item.newState);
                return (
                  <tr key={item.id ?? `${item.createdAt ?? "row"}-${idx}`} className="align-top">
                    <td className="px-4 py-3 text-xs text-ink-muted">
                      {formatBillingTimestamp(item.createdAt)}
                    </td>
                    <td className="px-4 py-3">
                      <p className="text-xs font-medium text-ink">
                        {formatEventLabel(item.eventKind)}
                      </p>
                      {item.reason ? (
                        <p className="mt-0.5 break-words text-[11px] text-ink-muted">
                          {item.reason}
                        </p>
                      ) : null}
                    </td>
                    <td className="px-4 py-3 text-xs text-ink">
                      <span>
                        {item.planCode ?? "—"}
                        {item.planVersion ? ` v${item.planVersion}` : ""}
                      </span>
                      <span className="ml-1.5 text-ink-muted">
                        ({formatBillingInterval(item.billingInterval)})
                      </span>
                      {item.pricingProvisional ? (
                        <div className="mt-1">
                          <Badge tone="warning">Provisional</Badge>
                        </div>
                      ) : null}
                    </td>
                    <td className="px-4 py-3 text-xs">
                      <div className="flex flex-wrap items-center gap-1.5">
                        {item.previousState ? (
                          <span className="text-ink-muted">
                            {formatSubscriptionState(item.previousState).label} →
                          </span>
                        ) : null}
                        <Badge tone={newState.tone}>{newState.label}</Badge>
                      </div>
                    </td>
                    <td className="cos-tabular px-4 py-3 text-right text-xs font-medium text-ink">
                      {formatInrPaise(item.baseAmountPaise, item.currency)}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </SurfaceCard>
  );
}
