import { ExternalLink, RefreshCw } from "lucide-react";
import type { MerchantSubscriptionResponse } from "@commerceos/api-client";
import { Alert, Badge, Button } from "@commerceos/ui";
import {
  formatBillingTimestamp,
  formatGraceCountdown,
  formatOperationStatus,
  getSafeAuthorizationUrl,
  isAmbiguousOperationStatus,
} from "../billing-format";

export interface PaymentRecoveryBannerProps {
  readonly subscription: MerchantSubscriptionResponse;
  readonly recovering: boolean;
  readonly onRecover: () => void;
  readonly nowMs?: number;
}

export function PaymentRecoveryBanner({
  subscription,
  recovering,
  onRecover,
  nowMs,
}: PaymentRecoveryBannerProps) {
  const summary = subscription.summary;
  const state = (summary?.state ?? "").toUpperCase();
  const pendingOp = subscription.pendingOperation ?? null;
  const isPastDue = state === "PAST_DUE";
  const isPaused = state === "PAUSED";
  const isExpired = state === "EXPIRED";
  const isPendingAuthState = state === "PENDING_AUTHORIZATION";
  const isRestricted =
    (subscription.workspaceStatus ?? "").toUpperCase() === "RESTRICTED" ||
    (subscription.entitlementEnforcementGate ?? "").toUpperCase() === "TENANT_RESTRICTED";

  if (!pendingOp && !isPastDue && !isPaused && !isExpired && !isRestricted && !isPendingAuthState) {
    return null;
  }

  const ambiguous = isAmbiguousOperationStatus(pendingOp?.status);
  const opMeta = pendingOp ? formatOperationStatus(pendingOp.status) : null;
  const safeAuthUrl = getSafeAuthorizationUrl(pendingOp?.authorizationUrl);
  const countdown = isPastDue ? formatGraceCountdown(summary?.graceEnd, nowMs) : null;
  const failureCount = subscription.renewalFailureCount ?? 0;

  const tone =
    ambiguous || isPastDue || isRestricted || isExpired
      ? "danger"
      : isPaused || isPendingAuthState || pendingOp
        ? "warning"
        : "info";

  const title = ambiguous
    ? "Payment confirmation pending reconciliation"
    : isRestricted
      ? "Workspace in RESTRICTED mode — subscription recovery required"
      : isExpired
        ? "Subscription expired — renew to restore commercial access"
        : isPastDue
          ? "Renewal payment failed — grace period active"
          : isPaused
            ? "Subscription paused pending payment verification"
            : pendingOp?.status === "AWAITING_AUTHORIZATION"
              ? "Subscription authorization pending"
              : "Subscription update in progress";

  return (
    <section aria-label="Subscription payment status and recovery">
      <Alert tone={tone} title={title}>
        <div className="space-y-3 text-sm">
          <div className="flex flex-wrap items-center gap-2">
            {isRestricted ? <Badge tone="danger">Workspace restricted</Badge> : null}
            {opMeta ? <Badge tone={opMeta.tone}>{opMeta.label}</Badge> : null}
            {countdown ? <Badge tone="danger">{countdown}</Badge> : null}
            {failureCount > 0 ? (
              <Badge tone="neutral">
                {failureCount} renewal failure{failureCount === 1 ? "" : "s"}
              </Badge>
            ) : null}
          </div>

          {ambiguous ? (
            <p>
              The previous provider request finished with an uncertain response
              {pendingOp?.uncertaintyReason ? ` (${pendingOp.uncertaintyReason})` : ""}.{" "}
              <strong>Do not start another plan change.</strong> CommerceOS never submits blind
              duplicate subscription charges — run a status check below or wait for scheduled
              reconciliation.
            </p>
          ) : isRestricted || isExpired ? (
            <p>
              New storefront checkouts and plan-gated creations/publishing are paused
              {subscription.expiredAt
                ? ` following expiry at ${formatBillingTimestamp(subscription.expiredAt)}`
                : ""}
              . Existing order fulfilment, shipping, refunds, invoices, compliance CSV exports, and
              analytics remain available. Select a plan below and complete verified payment (or run
              a provider status check) to restore full ACTIVE workspace access.
            </p>
          ) : isPastDue ? (
            <p>
              A recurring charge could not be confirmed.
              {summary?.graceEnd
                ? ` Grace deadline: ${formatBillingTimestamp(summary.graceEnd)}.`
                : ""}
              {subscription.nextRetryAt
                ? ` Next scheduled retry check: ${formatBillingTimestamp(subscription.nextRetryAt)}.`
                : ""}{" "}
              Your workspace only returns to active status after verified provider confirmation.
            </p>
          ) : isPaused ? (
            <p>
              Your subscription is currently paused at the billing provider. Run an authoritative
              status check below to verify whether payment has settled.
            </p>
          ) : (
            <p>
              Plan change to{" "}
              <span className="font-medium">
                {pendingOp?.targetPlanCode ?? summary?.planCode ?? "selected plan"}
                {pendingOp?.targetPlanVersion ? ` v${pendingOp.targetPlanVersion}` : ""}
              </span>{" "}
              is awaiting verified provider confirmation. Returning from checkout alone never
              activates a plan.
              {pendingOp?.expiresAt
                ? ` Authorization expires ${formatBillingTimestamp(pendingOp.expiresAt)}.`
                : ""}
            </p>
          )}

          <div className="flex flex-wrap items-center gap-2.5 pt-1">
            {safeAuthUrl && pendingOp?.status === "AWAITING_AUTHORIZATION" ? (
              <a
                href={safeAuthUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex min-h-9 items-center gap-1.5 rounded-[6px] border border-border bg-surface px-3 py-1.5 text-xs font-medium text-ink transition-colors hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                <ExternalLink className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                Complete authorization
              </a>
            ) : null}

            <Button
              variant="secondary"
              size="sm"
              loading={recovering}
              disabled={recovering}
              onClick={onRecover}
            >
              <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
              Check provider status
            </Button>
          </div>
        </div>
      </Alert>
    </section>
  );
}
