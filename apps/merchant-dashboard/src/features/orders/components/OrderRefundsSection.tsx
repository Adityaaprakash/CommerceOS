import { useState } from "react";
import type {
  CancellationResponse,
  ExchangeResponse,
  MerchantCodCollectionView,
  MerchantOrderDetailResponse,
  MerchantRefundDetailResponse,
  OrderRefundSummaryResponse,
  ReturnResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState, Skeleton } from "@commerceos/ui";
import { RefreshCw } from "lucide-react";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useStepUp } from "../../mfa/StepUpContext";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { executePendingGatewayRefund, reconcileRefundCreditNotes } from "../api/refunds-api";
import { formatOrderMoney, formatOrderTimestamp } from "../order-format";
import {
  canExecutePendingGatewayRefund,
  canReconcileRefundCreditNotes,
  computePendingCommittedPaise,
  computeSucceededRefundedPaise,
  getRefundChannelLabel,
  getRefundSourceLabel,
  isUncertainRefundFailure,
  REFUND_STEP_UP_THRESHOLD_PAISE,
} from "../refund-format";
import { RefundRequestDialog } from "./RefundRequestDialog";
import { RefundStatusBadge, RefundUncertaintyBadge } from "./RefundStatusBadge";

const REFUNDABLE_ORDER_STATUSES = new Set([
  "CONFIRMED",
  "PROCESSING",
  "COMPLETED",
  "CANCELLED",
  "RTO_RETURNED",
]);

export function OrderRefundsSection({
  order,
  canViewFinancials,
  refundSummary,
  codCollection,
  returns,
  cancellations,
  exchanges,
  isLoading,
  isError,
  error,
  onRetry,
  onRefresh,
  onActionSuccess,
}: {
  readonly order: MerchantOrderDetailResponse;
  readonly canViewFinancials: boolean;
  readonly refundSummary: OrderRefundSummaryResponse | undefined;
  readonly codCollection: MerchantCodCollectionView | undefined;
  readonly returns: readonly ReturnResponse[];
  readonly cancellations: readonly CancellationResponse[];
  readonly exchanges: readonly ExchangeResponse[];
  readonly isLoading: boolean;
  readonly isError: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
  readonly onRefresh: () => Promise<void>;
  readonly onActionSuccess: (title: string, message: string) => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const currency = order.currency ?? "INR";

  const [dialogOpen, setDialogOpen] = useState(false);
  const [busyRefundId, setBusyRefundId] = useState<string | null>(null);
  const [actionFeedback, setActionFeedback] = useState<{
    readonly tone: "warning" | "danger";
    readonly title: string;
    readonly detail: string;
  } | null>(null);

  const isReplacementOrder =
    (order.grandTotalPaise ?? 0) <= 0 ||
    exchanges.some((ex) => ex.replacementOrderId === order.orderId);
  const isCodOrder = order.paymentMethod === "COD";
  const isCodCollected =
    !isCodOrder || codCollection?.status === "COLLECTED" || codCollection?.status === "RECONCILED";
  const orderStatusEligible = Boolean(order.status && REFUNDABLE_ORDER_STATUSES.has(order.status));
  const remainingPaise = refundSummary?.remainingRefundablePaise ?? 0;

  const refundIneligibleReason = isReplacementOrder
    ? "Zero-total replacement orders cannot be refunded monetarily."
    : !orderStatusEligible
      ? `Orders in ${order.status ?? "current"} status are not eligible for refund.`
      : isCodOrder && !isCodCollected
        ? `COD refunds require COLLECTED or RECONCILED cash status (currently ${codCollection?.status ?? "UNCOLLECTED"}).`
        : remainingPaise <= 0
          ? "No remaining refundable balance is available on this order."
          : null;

  async function handleExecutePending(refund: MerchantRefundDetailResponse, forceFresh = false) {
    if (!refund.refundId || busyRefundId) return;
    const amt = refund.amountPaise ?? 0;
    if (forceFresh || amt >= REFUND_STEP_UP_THRESHOLD_PAISE) {
      const stepUp = await requestStepUp({
        reason: `Execute gateway refund of ${formatOrderMoney(amt, refund.currency ?? currency)}`,
        requiredPermission: "REFUND_INITIATE",
        forceFresh,
      });
      if (!stepUp.ok) {
        if (stepUp.reason !== "CANCELLED") {
          setActionFeedback({
            tone: "warning",
            title: "Step-up verification interrupted",
            detail: "Multi-factor verification did not complete. Pending refund was not executed.",
          });
        }
        return;
      }
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setBusyRefundId(refund.refundId);
    setActionFeedback(null);
    try {
      const updated = await executePendingGatewayRefund(apiClient, refund.refundId);
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onActionSuccess(
        "Gateway refund executed",
        updated.outcomeUncertainty && updated.outcomeUncertainty !== "NONE"
          ? `Refund ${formatOrderMoney(updated.amountPaise ?? amt, currency)} reported uncertain outcome (${updated.outcomeUncertainty.replaceAll("_", " ")}). Do not resubmit — monitor reconciliation.`
          : `Refund ${formatOrderMoney(updated.amountPaise ?? amt, currency)} transitioned to ${updated.status ?? "SUBMITTED"}.`,
      );
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(caught) && caught.code === "MFA_STEP_UP_REQUIRED" && !forceFresh) {
        release();
        setBusyRefundId(null);
        await handleExecutePending(refund, true);
        return;
      }
      setActionFeedback({
        tone: isUncertainRefundFailure(caught) ? "warning" : "danger",
        title: isUncertainRefundFailure(caught)
          ? "Execution outcome uncertain — refresh before retrying"
          : "Gateway refund execution failed",
        detail: getMerchantErrorMessage(caught),
      });
      await onRefresh();
    } finally {
      release();
      if (isScopeCurrent(scope)) setBusyRefundId(null);
    }
  }

  async function handleReconcileCreditNotes(refund: MerchantRefundDetailResponse) {
    if (!refund.refundId || busyRefundId) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setBusyRefundId(refund.refundId);
    setActionFeedback(null);
    try {
      const res = await reconcileRefundCreditNotes(apiClient, refund.refundId);
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      const cnCount = res.creditNotes?.length ?? 0;
      onActionSuccess(
        "Credit notes reconciled",
        cnCount > 0
          ? `${cnCount} credit note${cnCount === 1 ? "" : "s"} reconciled (${formatOrderMoney(res.totalCreditedPaise ?? 0, res.currency ?? currency)} credited).`
          : `No dispatch invoices exist yet for this refund (${formatOrderMoney(res.unallocatedPreDispatchAmountPaise ?? 0, res.currency ?? currency)} unallocated pre-dispatch).`,
      );
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setActionFeedback({
        tone: "danger",
        title: "Credit note reconciliation failed",
        detail: getMerchantErrorMessage(caught),
      });
    } finally {
      release();
      if (isScopeCurrent(scope)) setBusyRefundId(null);
    }
  }

  const succeededPaise = computeSucceededRefundedPaise(refundSummary);
  const pendingPaise = computePendingCommittedPaise(refundSummary);
  const refunds = refundSummary?.refunds ?? [];
  const itemCaps = refundSummary?.itemCapacities ?? [];

  return (
    <section id="refunds" aria-label="Refunds and balance capacity">
      <SurfaceCard
        title="Refunds & cumulative capacity"
        description="Authoritative backend funding ceiling, pending commitments, line capacities, online gateway refunds, and offline COD payouts."
        headerAction={
          canViewFinancials && refundSummary ? (
            <PermissionGate anyOf={["REFUND_INITIATE"]}>
              <Button
                size="sm"
                variant="primary"
                disabled={Boolean(refundIneligibleReason)}
                onClick={() => setDialogOpen(true)}
              >
                Issue refund
              </Button>
            </PermissionGate>
          ) : undefined
        }
      >
        {!canViewFinancials ? (
          <Alert tone="info" title="Refunds restricted">
            Viewing refund capacities and records requires ORDER_VIEW. Initiating refunds requires
            REFUND_INITIATE (with step-up MFA at ₹5,000.00 or more).
          </Alert>
        ) : isLoading ? (
          <div className="space-y-2">
            <Skeleton className="h-14 w-full" />
            <Skeleton className="h-12 w-full" />
          </div>
        ) : isError || !refundSummary ? (
          <ErrorState
            title="Unable to load refund summary"
            description={getMerchantErrorMessage(error)}
            action={
              <Button variant="outline" size="sm" onClick={onRetry}>
                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                Retry
              </Button>
            }
          />
        ) : (
          <div className="space-y-5">
            {actionFeedback ? (
              <Alert tone={actionFeedback.tone} title={actionFeedback.title}>
                {actionFeedback.detail}
              </Alert>
            ) : null}

            <dl className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
              <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
                <dt className="text-xs text-ink-muted">
                  {isCodOrder ? "Collected COD amount" : "Original paid (captured)"}
                </dt>
                <dd className="mt-1 font-mono text-base font-semibold tabular-nums text-ink">
                  {formatOrderMoney(refundSummary.fundingCeilingPaise ?? 0, currency)}
                </dd>
              </div>
              <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
                <dt className="text-xs text-ink-muted">Cumulative refunded (succeeded)</dt>
                <dd className="mt-1 font-mono text-base font-semibold tabular-nums text-ink">
                  {formatOrderMoney(succeededPaise, currency)}
                </dd>
              </div>
              <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
                <dt className="text-xs text-ink-muted">Total committed (incl. pending)</dt>
                <dd className="mt-1 font-mono text-base font-semibold tabular-nums text-ink">
                  {formatOrderMoney(refundSummary.committedRefundPaise ?? 0, currency)}
                </dd>
                {pendingPaise > 0 ? (
                  <p className="mt-0.5 text-[11px] text-ink-muted">
                    Includes {formatOrderMoney(pendingPaise, currency)} in-flight
                  </p>
                ) : null}
              </div>
              <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
                <dt className="text-xs text-ink-muted">Remaining refundable</dt>
                <dd className="mt-1 font-mono text-base font-semibold tabular-nums text-ink">
                  {formatOrderMoney(refundSummary.remainingRefundablePaise ?? 0, currency)}
                </dd>
              </div>
            </dl>

            {refundIneligibleReason ? (
              <p className="text-xs text-ink-muted">{refundIneligibleReason}</p>
            ) : null}

            {itemCaps.length > 0 ? (
              <div className="space-y-2">
                <h3 className="text-xs font-semibold uppercase tracking-wide text-ink-muted">
                  Line-item refund capacities
                </h3>
                <div className="overflow-x-auto rounded-[8px] border border-border">
                  <table className="w-full text-left text-xs">
                    <thead className="border-b border-border bg-surface-subtle/60 text-ink-muted">
                      <tr>
                        <th className="px-3 py-2">Item</th>
                        <th className="px-2 py-2 text-right">Ord</th>
                        <th className="px-2 py-2 text-right">Canc</th>
                        <th className="px-2 py-2 text-right">Ret</th>
                        <th className="px-2 py-2 text-right">Exch</th>
                        <th className="px-2 py-2 text-right">Ref</th>
                        <th className="px-2 py-2 text-right">Avail</th>
                        <th className="px-3 py-2 text-right">Committed ₹</th>
                        <th className="px-3 py-2 text-right">Remaining ₹</th>
                      </tr>
                    </thead>
                    <tbody>
                      {itemCaps.map((cap) => (
                        <tr
                          key={cap.orderItemId}
                          className="border-b border-border/60 last:border-b-0"
                        >
                          <td className="px-3 py-2 align-top">
                            <span className="block font-medium text-ink">
                              {cap.titleSnapshot ?? "Item"}
                            </span>
                            <span className="font-mono text-ink-muted">{cap.skuSnapshot}</span>
                          </td>
                          <td className="px-2 py-2 text-right font-mono tabular-nums">
                            {cap.orderedQty ?? 0}
                          </td>
                          <td className="px-2 py-2 text-right font-mono tabular-nums">
                            {cap.cancelledQty ?? 0}
                          </td>
                          <td className="px-2 py-2 text-right font-mono tabular-nums">
                            {cap.returnedQty ?? 0}
                          </td>
                          <td className="px-2 py-2 text-right font-mono tabular-nums">
                            {cap.replacementQty ?? 0}
                          </td>
                          <td className="px-2 py-2 text-right font-mono tabular-nums">
                            {cap.refundedQty ?? 0}
                          </td>
                          <td className="px-2 py-2 text-right font-mono font-semibold tabular-nums">
                            {cap.remainingRefundableQty ?? 0}
                          </td>
                          <td className="px-3 py-2 text-right font-mono tabular-nums">
                            {formatOrderMoney(cap.committedRefundPaise ?? 0, currency)}
                          </td>
                          <td className="px-3 py-2 text-right font-mono font-semibold tabular-nums">
                            {formatOrderMoney(cap.remainingRefundablePaise ?? 0, currency)}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            ) : null}

            <div className="space-y-2">
              <h3 className="text-xs font-semibold uppercase tracking-wide text-ink-muted">
                Refund records ({refunds.length})
              </h3>
              {refunds.length === 0 ? (
                <p className="text-sm text-ink-muted">No refunds recorded for this order yet.</p>
              ) : (
                <ul className="space-y-3">
                  {refunds.map((ref) => {
                    const isBusy = busyRefundId === ref.refundId;
                    const canExec = canExecutePendingGatewayRefund(ref);
                    const canReconcile = canReconcileRefundCreditNotes(ref);
                    return (
                      <li
                        key={ref.refundId}
                        className="rounded-[8px] border border-border bg-surface p-4 text-sm space-y-2"
                      >
                        <div className="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
                          <div className="min-w-0 space-y-1">
                            <div className="flex flex-wrap items-center gap-2">
                              <span className="font-mono text-sm font-semibold tabular-nums text-ink">
                                {formatOrderMoney(ref.amountPaise ?? 0, ref.currency ?? currency)}
                              </span>
                              <RefundStatusBadge status={ref.status} />
                              <RefundUncertaintyBadge uncertainty={ref.outcomeUncertainty} />
                              <Badge tone="neutral">
                                {getRefundChannelLabel(ref.refundChannel)}
                              </Badge>
                              <Badge tone="neutral">
                                {getRefundSourceLabel(ref.refundSourceType)}
                              </Badge>
                            </div>
                            <p className="text-xs text-ink-muted">
                              {ref.reason ?? ref.reasonCode ?? "Refund"} · Created{" "}
                              {formatOrderTimestamp(ref.createdAt)}
                              {ref.resolvedAt
                                ? ` · Resolved ${formatOrderTimestamp(ref.resolvedAt)}`
                                : ""}
                            </p>
                            <div className="flex flex-wrap gap-x-4 gap-y-1 font-mono text-[11px] text-ink-muted">
                              <span>ID: {ref.refundId?.slice(0, 8)}…</span>
                              {ref.executionStage ? (
                                <span>Stage: {ref.executionStage.replaceAll("_", " ")}</span>
                              ) : null}
                              {ref.providerRefundId ? (
                                <span>PayRef: {ref.providerRefundId}</span>
                              ) : null}
                              {ref.offlinePayoutRef ? (
                                <span>Offline ref: {ref.offlinePayoutRef}</span>
                              ) : null}
                            </div>
                            {ref.lastError ? (
                              <p className="text-xs text-danger">{ref.lastError}</p>
                            ) : null}
                            {ref.items && ref.items.length > 0 ? (
                              <ul className="mt-1 flex flex-wrap gap-1.5 text-[11px] text-ink-muted">
                                {ref.items.map((item) => (
                                  <li
                                    key={item.refundItemId}
                                    className="rounded border border-border/70 bg-surface-subtle/50 px-2 py-0.5 font-mono"
                                  >
                                    {item.componentType}
                                    {item.quantity ? ` ×${item.quantity}` : ""}:{" "}
                                    {formatOrderMoney(
                                      item.amountPaise ?? 0,
                                      ref.currency ?? currency,
                                    )}
                                  </li>
                                ))}
                              </ul>
                            ) : null}
                          </div>

                          <div className="flex shrink-0 flex-wrap gap-2">
                            {canExec ? (
                              <PermissionGate anyOf={["REFUND_INITIATE"]}>
                                <Button
                                  size="sm"
                                  variant="primary"
                                  loading={isBusy}
                                  disabled={Boolean(busyRefundId) && !isBusy}
                                  onClick={() => void handleExecutePending(ref, false)}
                                >
                                  Execute gateway refund
                                </Button>
                              </PermissionGate>
                            ) : null}
                            {canReconcile ? (
                              <PermissionGate anyOf={["REFUND_INITIATE"]}>
                                <Button
                                  size="sm"
                                  variant="outline"
                                  loading={isBusy}
                                  disabled={Boolean(busyRefundId) && !isBusy}
                                  onClick={() => void handleReconcileCreditNotes(ref)}
                                >
                                  Reconcile credit notes
                                </Button>
                              </PermissionGate>
                            ) : null}
                          </div>
                        </div>
                      </li>
                    );
                  })}
                </ul>
              )}
            </div>
          </div>
        )}
      </SurfaceCard>

      {dialogOpen && refundSummary ? (
        <RefundRequestDialog
          open={dialogOpen}
          order={order}
          refundSummary={refundSummary}
          returns={returns}
          cancellations={cancellations}
          exchanges={exchanges}
          onClose={() => setDialogOpen(false)}
          onRefresh={onRefresh}
          onSuccess={(message) => onActionSuccess("Refund updated", message)}
        />
      ) : null}
    </section>
  );
}
