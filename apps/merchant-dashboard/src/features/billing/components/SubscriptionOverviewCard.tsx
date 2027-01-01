import type { MerchantSubscriptionResponse } from "@commerceos/api-client";
import { Alert, Badge } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  formatBillingInterval,
  formatBillingPeriod,
  formatBillingTimestamp,
  formatInrPaise,
  formatMandateStatus,
  formatPreDebitStatus,
  formatSubscriptionState,
} from "../billing-format";

export interface SubscriptionOverviewCardProps {
  readonly subscription: MerchantSubscriptionResponse;
}

export function SubscriptionOverviewCard({ subscription }: SubscriptionOverviewCardProps) {
  const summary = subscription.summary;
  const stateMeta = formatSubscriptionState(summary?.state ?? "NONE");
  const mandateMeta = formatMandateStatus(subscription.mandateStatus);
  const preDebitMeta = formatPreDebitStatus(subscription.preDebitStatus);
  const isProvisional = Boolean(
    subscription.pricingProvisional || summary?.provisionalCommercialPolicy,
  );
  const entitlementBlocked =
    subscription.entitlementEnforcementGate === "BLOCKED_BY_PENDING_PHASE_10E";

  return (
    <SurfaceCard
      title="Current subscription"
      description="Authoritative workspace plan, billing cycle, payment mandate, and pre-debit status returned by CommerceOS."
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone={stateMeta.tone}>{stateMeta.label}</Badge>
          {isProvisional ? <Badge tone="warning">Provisional policy</Badge> : null}
        </div>
      }
    >
      <div className="space-y-5">
        {entitlementBlocked ? (
          <Alert tone="info" title="Runtime entitlement enforcement pending (Phase 10E)">
            Subscription records and plan pricing are tracked here, while automated runtime feature
            gating remains fail-closed (
            <code className="break-all font-mono text-xs">BLOCKED_BY_PENDING_PHASE_10E</code>) until
            Phase 10E is enabled.
          </Alert>
        ) : null}

        {isProvisional ? (
          <Alert tone="warning" title="Provisional commercial pricing & GST documents">
            Plan rates and GST billing documents remain provisional pending final commercial
            approval (R-02) and Chartered Accountant GST review (R-05). Live Razorpay billing is not
            active in this environment.
          </Alert>
        ) : null}

        {subscription.cancelAtPeriodEnd ? (
          <Alert tone="warning" title="Scheduled for cancellation">
            This subscription is marked to cancel at the end of the current billing period
            {summary?.periodEnd ? ` (${formatBillingTimestamp(summary.periodEnd)})` : ""}.
          </Alert>
        ) : null}

        <dl className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
          <DetailItem
            label="Plan"
            value={
              summary?.planName
                ? `${summary.planName} (${summary.planCode ?? ""}${subscription.planVersion ? ` v${subscription.planVersion}` : ""})`
                : "No plan active"
            }
          />
          <DetailItem
            label="Billing rate"
            value={
              subscription.unitPricePaise !== undefined
                ? `${formatInrPaise(subscription.unitPricePaise, subscription.currency)} / ${formatBillingInterval(subscription.billingInterval).toLowerCase()}`
                : "—"
            }
            numeric
          />
          <DetailItem
            label="Current period"
            value={formatBillingPeriod(summary?.periodStart, summary?.periodEnd)}
          />
          <DetailItem
            label={summary?.state === "TRIALING" ? "Trial ends" : "Next charge"}
            value={
              summary?.state === "TRIALING" && summary.trialEnd
                ? formatBillingTimestamp(summary.trialEnd)
                : formatBillingTimestamp(subscription.nextChargeAt)
            }
          />
          <DetailItem
            label="Payment mandate"
            value={<Badge tone={mandateMeta.tone}>{mandateMeta.label}</Badge>}
            subtext={
              subscription.mandateAuthorizedAt
                ? `Authorized ${formatBillingTimestamp(subscription.mandateAuthorizedAt)}`
                : "Authorized through provider checkout only"
            }
          />
          <DetailItem
            label="Pre-debit notification"
            value={<Badge tone={preDebitMeta.tone}>{preDebitMeta.label}</Badge>}
            subtext={
              subscription.preDebitScheduledFor
                ? `Scheduled ${formatBillingTimestamp(subscription.preDebitScheduledFor)}`
                : "RBI 24-hour pre-debit window tracked per cycle"
            }
          />
          <DetailItem
            label="Last paid period"
            value={
              subscription.lastPaidPeriodStart || subscription.lastPaidPeriodEnd
                ? formatBillingPeriod(
                    subscription.lastPaidPeriodStart,
                    subscription.lastPaidPeriodEnd,
                  )
                : "No paid cycle yet"
            }
          />
          <DetailItem
            label="Provider link"
            value={subscription.providerLinked ? "Linked" : "Not linked"}
            subtext={
              subscription.providerStatus
                ? `Provider status: ${subscription.providerStatus}`
                : "Server-verified webhook / reconciliation only"
            }
          />
        </dl>

        {subscription.preDebitRequiresAfa ? (
          <Alert tone="info" title="RBI Additional Factor of Authentication (AFA) applies">
            Because this recurring amount exceeds ₹15,000.00, Reserve Bank of India e-mandate rules
            require OTP confirmation (AFA) when the debit executes.
          </Alert>
        ) : null}
      </div>
    </SurfaceCard>
  );
}

interface DetailItemProps {
  readonly label: string;
  readonly value: React.ReactNode;
  readonly subtext?: string;
  readonly numeric?: boolean;
}

function DetailItem({ label, value, subtext, numeric = false }: DetailItemProps) {
  return (
    <div className="min-w-0 rounded-[6px] border border-border bg-surface-subtle p-3.5">
      <dt className="text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-muted">
        {label}
      </dt>
      <dd
        className={`mt-1.5 break-words text-sm font-medium text-ink ${numeric ? "cos-tabular" : ""}`}
      >
        <div>{value}</div>
        {subtext ? (
          <p className="mt-1 break-words text-xs font-normal text-ink-muted">{subtext}</p>
        ) : null}
      </dd>
    </div>
  );
}
