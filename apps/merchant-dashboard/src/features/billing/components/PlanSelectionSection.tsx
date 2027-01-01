import { CheckCircle2, MinusCircle } from "lucide-react";
import type { PlanCatalogItemView } from "@commerceos/api-client";
import { Alert, Badge, Button, Dialog, EmptyState } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { formatBillingInterval, formatFeatureLabel, formatInrPaise } from "../billing-format";

export interface PlanSelectionSectionProps {
  readonly plans: readonly PlanCatalogItemView[];
  readonly currentPlanCode?: string | null;
  readonly currentPlanVersion?: number | null;
  readonly currentState?: string | null;
  readonly hasBlockingOperation: boolean;
  readonly selectedPlan: PlanCatalogItemView | null;
  readonly submitting: boolean;
  readonly confirmError: string | null;
  readonly onSelectPlan: (plan: PlanCatalogItemView) => void;
  readonly onCancelSelect: () => void;
  readonly onConfirmChange: () => void;
}

export function PlanSelectionSection({
  plans,
  currentPlanCode,
  currentPlanVersion,
  currentState,
  hasBlockingOperation,
  selectedPlan,
  submitting,
  confirmError,
  onSelectPlan,
  onCancelSelect,
  onConfirmChange,
}: PlanSelectionSectionProps) {
  const upperState = (currentState ?? "").toUpperCase();
  const isActivePaid = upperState === "ACTIVE";
  const isTrialing = upperState === "TRIALING";

  return (
    <SurfaceCard
      title="Available plans"
      description="All plan definitions, versions, and INR pricing are authoritative on the server. Activation completes only after verified provider confirmation."
    >
      <div className="space-y-4">
        {hasBlockingOperation ? (
          <Alert tone="warning" title="Plan changes paused while confirmation is pending">
            An existing subscription change is awaiting provider confirmation or reconciliation.
            Complete authorization or run <strong>Check provider status</strong> above before
            starting a new change.
          </Alert>
        ) : null}

        {plans.length === 0 ? (
          <EmptyState
            title="No plans available"
            description="No server-published SaaS plans are currently available for new subscriptions."
          />
        ) : (
          <div className="grid grid-cols-1 gap-4 md:grid-cols-2 xl:grid-cols-3">
            {plans.map((plan) => {
              const isCurrent =
                Boolean(currentPlanCode) &&
                plan.code?.toUpperCase() === currentPlanCode?.toUpperCase() &&
                (currentPlanVersion === null ||
                  currentPlanVersion === undefined ||
                  plan.version === currentPlanVersion);
              const disabled =
                hasBlockingOperation ||
                submitting ||
                !plan.availableForNewSubscriptions ||
                (isCurrent && isActivePaid);
              const buttonLabel = isCurrent
                ? isActivePaid
                  ? "Current plan"
                  : isTrialing
                    ? "Convert trial to paid"
                    : "Re-subscribe"
                : isTrialing
                  ? "Switch & subscribe"
                  : "Select plan";

              return (
                <article
                  key={`${plan.code ?? "plan"}-v${plan.version ?? 1}`}
                  className="flex min-w-0 flex-col justify-between gap-4 rounded-[8px] border border-border bg-surface-subtle p-4"
                >
                  <div className="space-y-3">
                    <div className="flex flex-wrap items-start justify-between gap-2">
                      <div className="min-w-0">
                        <h3 className="break-words text-base font-semibold text-ink">
                          {plan.name ?? plan.code ?? "Plan"}
                        </h3>
                        <p className="font-mono text-xs text-ink-muted">
                          {plan.code ?? "—"} · v{plan.version ?? 1}
                        </p>
                      </div>
                      <div className="flex flex-wrap items-center gap-1.5">
                        {isCurrent ? <Badge tone="info">Current</Badge> : null}
                        {plan.pricingProvisional ? <Badge tone="warning">Provisional</Badge> : null}
                      </div>
                    </div>

                    <div className="cos-tabular">
                      <p className="text-xl font-semibold text-ink">
                        {formatInrPaise(plan.unitPricePaise, plan.currency)}
                        <span className="ml-1 text-xs font-normal text-ink-muted">
                          / {formatBillingInterval(plan.billingInterval).toLowerCase()}
                        </span>
                      </p>
                      {plan.trialEligible ? (
                        <p className="mt-0.5 text-xs text-ink-muted">
                          Eligible for workspace trial
                        </p>
                      ) : null}
                    </div>

                    {plan.entitlements && plan.entitlements.length > 0 ? (
                      <ul className="space-y-1.5 text-xs text-ink-muted">
                        {plan.entitlements.map((ent, idx) => (
                          <li
                            key={`${plan.code ?? "p"}-${ent.featureCode ?? idx}`}
                            className="flex items-start gap-2"
                          >
                            {ent.enabled ? (
                              <CheckCircle2
                                className="mt-0.5 h-3.5 w-3.5 shrink-0 text-success"
                                aria-hidden="true"
                              />
                            ) : (
                              <MinusCircle
                                className="mt-0.5 h-3.5 w-3.5 shrink-0 text-ink-subtle"
                                aria-hidden="true"
                              />
                            )}
                            <span className="min-w-0 break-words">
                              <span className="font-medium text-ink">
                                {formatFeatureLabel(ent.featureCode)}
                              </span>
                              {": "}
                              {ent.enabled
                                ? typeof ent.limitValue === "number"
                                  ? `Up to ${ent.limitValue.toLocaleString("en-IN")}`
                                  : "Included"
                                : "Not included"}
                            </span>
                          </li>
                        ))}
                      </ul>
                    ) : null}
                  </div>

                  <div className="pt-2">
                    <Button
                      variant={isCurrent && isActivePaid ? "secondary" : "primary"}
                      size="sm"
                      className="w-full"
                      disabled={disabled}
                      onClick={() => onSelectPlan(plan)}
                    >
                      {buttonLabel}
                    </Button>
                  </div>
                </article>
              );
            })}
          </div>
        )}
      </div>

      <Dialog
        open={Boolean(selectedPlan)}
        onClose={() => {
          if (!submitting) onCancelSelect();
        }}
        title={
          selectedPlan
            ? `Confirm ${selectedPlan.name ?? selectedPlan.code ?? "plan"} subscription`
            : "Confirm subscription change"
        }
        description="Fresh authenticator (MFA) verification is required before initiating a platform billing operation."
        footer={
          <div className="flex flex-wrap justify-end gap-2">
            <Button variant="secondary" size="sm" disabled={submitting} onClick={onCancelSelect}>
              Cancel
            </Button>
            <Button
              variant="primary"
              size="sm"
              loading={submitting}
              disabled={submitting || hasBlockingOperation}
              onClick={onConfirmChange}
            >
              Confirm & continue
            </Button>
          </div>
        }
      >
        {selectedPlan ? (
          <div className="space-y-3 text-sm text-ink-muted">
            {confirmError ? (
              <Alert tone="danger" title="Could not initiate plan change">
                {confirmError}
              </Alert>
            ) : null}

            <dl className="grid grid-cols-2 gap-3 rounded-[6px] border border-border bg-surface-subtle p-3.5 text-xs">
              <div>
                <dt className="font-medium uppercase tracking-wide text-ink-muted">Target plan</dt>
                <dd className="mt-1 font-semibold text-ink">
                  {selectedPlan.name ?? selectedPlan.code} (v{selectedPlan.version ?? 1})
                </dd>
              </div>
              <div>
                <dt className="font-medium uppercase tracking-wide text-ink-muted">Server price</dt>
                <dd className="cos-tabular mt-1 font-semibold text-ink">
                  {formatInrPaise(selectedPlan.unitPricePaise, selectedPlan.currency)} /{" "}
                  {formatBillingInterval(selectedPlan.billingInterval).toLowerCase()}
                </dd>
              </div>
            </dl>

            <p className="text-xs leading-relaxed">
              Submitting this request creates a unique idempotent billing operation at CommerceOS.
              Your workspace plan only changes after verified payment-provider webhook or
              reconciliation confirmation — never from a browser redirect.
            </p>

            {selectedPlan.pricingProvisional ? (
              <Alert tone="warning" title="Provisional pricing notice (R-02)">
                Commercial pricing for this plan is provisional and pending final sign-off.
              </Alert>
            ) : null}
          </div>
        ) : null}
      </Dialog>
    </SurfaceCard>
  );
}
