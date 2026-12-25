import * as React from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type {
  CancellationLineRequest,
  CancellationResponse,
  MerchantOrderDetailResponse,
  MerchantOrderLineView,
} from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Dialog,
  ErrorState,
  Field,
  Input,
  Textarea,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { calculateCancellableQty, formatOrderTimestamp } from "../../orders/order-format";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { approveCancellation, cancelMerchantOrder, rejectCancellation } from "../api/returns-api";
import { formatShortId, RETURN_REASON_MAX_LENGTH, validateReturnReason } from "../returns-format";
import { CancellationStatusBadge } from "./ReturnStatusBadges";

function buildOrderItemsMap(
  items: readonly MerchantOrderLineView[] | undefined,
): ReadonlyMap<string, MerchantOrderLineView> {
  const map = new Map<string, MerchantOrderLineView>();
  for (const item of items ?? []) {
    if (item.itemId) map.set(item.itemId, item);
  }
  return map;
}

function isOrderEligibleForMerchantCancel(order: MerchantOrderDetailResponse): boolean {
  if (
    order.status !== "PENDING_PAYMENT" &&
    order.status !== "CONFIRMED" &&
    order.status !== "PROCESSING"
  ) {
    return false;
  }
  return (order.items ?? []).some((line) => calculateCancellableQty(line, order.status) > 0);
}

interface CancelOrderDialogProps {
  readonly open: boolean;
  readonly order: MerchantOrderDetailResponse;
  readonly tenantId: string;
  readonly onClose: () => void;
  readonly onCompleted: (msg: string) => void;
}

function CancelOrderDialog({
  open,
  order,
  tenantId,
  onClose,
  onCompleted,
}: CancelOrderDialogProps) {
  if (!open) return null;
  return (
    <CancelOrderDialogBody
      key={order.orderId ?? "cancel-order"}
      open={open}
      order={order}
      tenantId={tenantId}
      onClose={onClose}
      onCompleted={onCompleted}
    />
  );
}

function CancelOrderDialogBody({
  open,
  order,
  tenantId,
  onClose,
  onCompleted,
}: CancelOrderDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const eligibleLines = React.useMemo(
    () =>
      (order.items ?? []).filter(
        (line) => calculateCancellableQty(line, order.status) > 0 && line.itemId,
      ),
    [order.items, order.status],
  );

  const [partialMode, setPartialMode] = React.useState(false);
  const [selectedQty, setSelectedQty] = React.useState<Record<string, number>>(() => {
    const init: Record<string, number> = {};
    for (const line of eligibleLines) {
      if (line.itemId) init[line.itemId] = calculateCancellableQty(line, order.status);
    }
    return init;
  });
  const [reason, setReason] = React.useState("");
  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);
  const [uncertain, setUncertain] = React.useState(false);
  const keyRef = React.useRef<string | null>(null);

  const mutation = useMutation({
    mutationFn: async (input: {
      readonly reason: string;
      readonly items?: CancellationLineRequest[];
    }) => {
      if (!order.orderId) throw new Error("Missing order identifier.");
      if (!keyRef.current) {
        if (typeof crypto.randomUUID !== "function") {
          throw new Error("Could not generate an idempotency key. Refresh and try again.");
        }
        keyRef.current = `merch-cancel-${crypto.randomUUID()}`;
      }
      const scope = captureRequestScope();
      const release = beginPendingMutation(tenantId);
      try {
        const res = await cancelMerchantOrder(
          apiClient,
          order.orderId,
          { reason: input.reason, items: input.items },
          keyRef.current,
        );
        return { res, scope };
      } finally {
        release();
      }
    },
    onSuccess: async ({ res, scope }) => {
      if (!isScopeCurrent(scope)) return;
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).orders() }),
        order.orderId
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).orderDetail(order.orderId),
            })
          : Promise.resolve(),
        order.orderId
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).orderCancellations(order.orderId),
            })
          : Promise.resolve(),
      ]);
      onCompleted(
        res.financialRecoveryPending
          ? `Cancellation ${res.status ?? "APPLIED"} — durable refund recovery obligation created (${res.financialRecoveryReference ?? "pending"}).`
          : `Cancellation ${res.status ?? "APPLIED"} applied cleanly.`,
      );
      onClose();
    },
    onError: (err) => {
      if (isMerchantApiError(err) && (err.kind === "NETWORK" || err.status >= 500)) {
        setUncertain(true);
      } else {
        keyRef.current = null;
      }
      setSubmitError(getMerchantErrorMessage(err));
    },
  });

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (uncertain || mutation.isPending) return;
    setValidationError(null);
    setSubmitError(null);

    const check = validateReturnReason(reason, "A cancellation reason is required.");
    if (!check.ok) {
      setValidationError(check.message);
      return;
    }

    let itemsPayload: CancellationLineRequest[] | undefined;
    if (partialMode) {
      itemsPayload = [];
      for (const line of eligibleLines) {
        if (!line.itemId) continue;
        const qty = Number(selectedQty[line.itemId] ?? 0);
        const maxQty = calculateCancellableQty(line, order.status);
        if (!Number.isInteger(qty) || qty < 0 || qty > maxQty) {
          setValidationError(
            `Quantity for ${line.title ?? line.sku} must be between 0 and ${maxQty}.`,
          );
          return;
        }
        if (qty > 0) {
          itemsPayload.push({ orderItemId: line.itemId, quantity: qty });
        }
      }
      if (itemsPayload.length === 0) {
        setValidationError("Select at least 1 unit across eligible items to cancel.");
        return;
      }
    }

    mutation.mutate({ reason: check.value, items: itemsPayload });
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title={`Cancel order ${order.orderNumber ?? ""}`}
      description={
        order.status === "PROCESSING"
          ? "Order is already processing/packed. Merchant cancellation checks external shipment state and releases only unshipped eligible quantities."
          : "Pre-pack cancellation releases allocated commitments without increasing physical on-hand stock. Captured prepaid orders create a durable refund recovery obligation."
      }
      footer={
        <>
          <Button variant="outline" size="md" onClick={onClose} disabled={mutation.isPending}>
            Close
          </Button>
          {uncertain ? (
            <Button
              variant="primary"
              size="md"
              onClick={() => {
                if (!order.orderId) return;
                void queryClient.invalidateQueries({
                  queryKey: merchantQueryKeys.tenant(tenantId).orderDetail(order.orderId),
                });
                void queryClient.invalidateQueries({
                  queryKey: merchantQueryKeys.tenant(tenantId).orderCancellations(order.orderId),
                });
                onClose();
              }}
            >
              Refresh order state
            </Button>
          ) : (
            <Button
              type="submit"
              form="merchant-cancel-order-form"
              variant="destructive"
              size="md"
              loading={mutation.isPending}
            >
              Confirm cancellation
            </Button>
          )}
        </>
      }
    >
      <form id="merchant-cancel-order-form" onSubmit={handleSubmit} className="space-y-4">
        {uncertain ? (
          <Alert tone="warning" title="Uncertain cancellation outcome">
            The cancellation request timed out or lost connection before confirmation. Refresh the
            order before retrying to avoid duplicate requests.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Cancellation rejected">
            {submitError}
          </Alert>
        ) : null}

        {eligibleLines.length > 0 ? (
          <div className="space-y-2 rounded-[6px] border border-border bg-surface-subtle/50 p-3">
            <Checkbox
              label="Cancel specific item quantities only (partial cancellation)"
              checked={partialMode}
              onChange={(event) => {
                setPartialMode(event.target.checked);
                setValidationError(null);
              }}
            />
            {partialMode ? (
              <div className="mt-2 space-y-2">
                {eligibleLines.map((line) => {
                  const maxQty = calculateCancellableQty(line, order.status);
                  const id = line.itemId!;
                  return (
                    <div
                      key={id}
                      className="flex flex-wrap items-center justify-between gap-2 text-xs"
                    >
                      <span className="min-w-0 flex-1 text-ink">
                        {line.title ?? "Order item"}{" "}
                        <span className="font-mono text-ink-muted">
                          ({line.sku ?? id}) · eligible {maxQty}
                        </span>
                      </span>
                      <Input
                        type="number"
                        aria-label={`Cancel quantity for ${line.title ?? line.sku ?? id}`}
                        min={0}
                        max={maxQty}
                        step={1}
                        value={String(selectedQty[id] ?? 0)}
                        onChange={(event) => {
                          const parsed = Number.parseInt(event.target.value || "0", 10);
                          setSelectedQty((prev) => ({
                            ...prev,
                            [id]: Number.isNaN(parsed) ? 0 : parsed,
                          }));
                        }}
                        className="w-24"
                      />
                    </div>
                  );
                })}
              </div>
            ) : null}
          </div>
        ) : null}

        <Field
          id="merchant-cancel-reason"
          label="Cancellation reason"
          description="Recorded permanently in cancellation audit evidence."
          error={validationError}
          required
        >
          <Textarea
            rows={3}
            maxLength={RETURN_REASON_MAX_LENGTH}
            value={reason}
            onChange={(event) => {
              setReason(event.target.value);
              if (validationError) setValidationError(null);
            }}
            placeholder="Reason for cancelling this order or remaining items…"
          />
        </Field>
      </form>
    </Dialog>
  );
}

interface ReviewCancellationDialogProps {
  readonly open: boolean;
  readonly request: CancellationResponse | null;
  readonly action: "APPROVE" | "REJECT";
  readonly tenantId: string;
  readonly orderId: string;
  readonly onClose: () => void;
  readonly onCompleted: (msg: string) => void;
}

function ReviewCancellationDialog({
  open,
  request,
  action,
  tenantId,
  orderId,
  onClose,
  onCompleted,
}: ReviewCancellationDialogProps) {
  if (!open || !request) return null;
  return (
    <ReviewCancellationDialogBody
      key={`${request.id ?? "cancel"}-${action}`}
      open={open}
      request={request}
      action={action}
      tenantId={tenantId}
      orderId={orderId}
      onClose={onClose}
      onCompleted={onCompleted}
    />
  );
}

function ReviewCancellationDialogBody({
  open,
  request,
  action,
  tenantId,
  orderId,
  onClose,
  onCompleted,
}: ReviewCancellationDialogProps & { readonly request: CancellationResponse }) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [reason, setReason] = React.useState("");
  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);
  const [uncertain, setUncertain] = React.useState(false);
  const keyRef = React.useRef<string | null>(null);

  const mutation = useMutation({
    mutationFn: async (cleanReason: string) => {
      if (!request.id) throw new Error("Missing cancellation request identifier.");
      if (!keyRef.current) {
        if (typeof crypto.randomUUID !== "function") {
          throw new Error("Could not generate an idempotency key. Refresh and try again.");
        }
        keyRef.current = `cancel-review-${action.toLowerCase()}-${crypto.randomUUID()}`;
      }
      const scope = captureRequestScope();
      const release = beginPendingMutation(tenantId);
      try {
        const res =
          action === "APPROVE"
            ? await approveCancellation(
                apiClient,
                request.id,
                { reason: cleanReason },
                keyRef.current,
              )
            : await rejectCancellation(
                apiClient,
                request.id,
                { reason: cleanReason },
                keyRef.current,
              );
        return { res, scope };
      } finally {
        release();
      }
    },
    onSuccess: async ({ res, scope }) => {
      if (!isScopeCurrent(scope)) return;
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).orders() }),
        queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).orderDetail(orderId),
        }),
        queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).orderCancellations(orderId),
        }),
      ]);
      onCompleted(
        res.financialRecoveryPending
          ? `Cancellation request ${res.status ?? action} — durable refund recovery created (${res.financialRecoveryReference ?? "pending"}).`
          : `Cancellation request ${res.status ?? action} updated.`,
      );
      onClose();
    },
    onError: (err) => {
      if (isMerchantApiError(err) && (err.kind === "NETWORK" || err.status >= 500)) {
        setUncertain(true);
      } else {
        keyRef.current = null;
      }
      setSubmitError(getMerchantErrorMessage(err));
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).orderCancellations(orderId),
      });
    },
  });

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (uncertain || mutation.isPending) return;
    setValidationError(null);
    setSubmitError(null);
    const check = validateReturnReason(reason, "A review decision reason is required.");
    if (!check.ok) {
      setValidationError(check.message);
      return;
    }
    mutation.mutate(check.value);
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title={action === "APPROVE" ? "Approve cancellation request" : "Reject cancellation request"}
      description={
        action === "APPROVE"
          ? "Approving a post-pack cancellation releases unshipped commitments and creates any durable prepaid refund obligation without executing an immediate refund."
          : "Rejecting leaves the order and its fulfilment commitments unchanged."
      }
      footer={
        <>
          <Button variant="outline" size="md" onClick={onClose} disabled={mutation.isPending}>
            Cancel
          </Button>
          {uncertain ? (
            <Button
              variant="primary"
              size="md"
              onClick={() => {
                void queryClient.invalidateQueries({
                  queryKey: merchantQueryKeys.tenant(tenantId).orderCancellations(orderId),
                });
                void queryClient.invalidateQueries({
                  queryKey: merchantQueryKeys.tenant(tenantId).orderDetail(orderId),
                });
                onClose();
              }}
            >
              Refresh state
            </Button>
          ) : (
            <Button
              type="submit"
              form="review-cancellation-form"
              variant={action === "REJECT" ? "destructive" : "primary"}
              size="md"
              loading={mutation.isPending}
            >
              {action === "APPROVE" ? "Confirm approval" : "Confirm rejection"}
            </Button>
          )}
        </>
      }
    >
      <form id="review-cancellation-form" onSubmit={handleSubmit} className="space-y-4">
        {uncertain ? (
          <Alert tone="warning" title="Uncertain request outcome">
            Connection interrupted before server confirmation. Refresh before retrying.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Review failed">
            {submitError}
          </Alert>
        ) : null}

        <Field
          id="review-cancellation-reason"
          label="Decision reason"
          description="Required audit note recorded with this cancellation review."
          error={validationError}
          required
        >
          <Textarea
            rows={3}
            maxLength={RETURN_REASON_MAX_LENGTH}
            value={reason}
            onChange={(event) => {
              setReason(event.target.value);
              if (validationError) setValidationError(null);
            }}
            placeholder={
              action === "APPROVE"
                ? "Confirm pack stage and reason for approving cancellation…"
                : "Explain why the post-pack cancellation cannot be accepted…"
            }
          />
        </Field>
      </form>
    </Dialog>
  );
}

export function OrderCancellationsSection({
  tenantId,
  order,
  canViewFinancials,
  cancellations,
  isLoading,
  isError,
  error,
  onRetry,
}: {
  readonly tenantId: string;
  readonly order: MerchantOrderDetailResponse;
  readonly canViewFinancials: boolean;
  readonly cancellations: readonly CancellationResponse[];
  readonly isLoading: boolean;
  readonly isError: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  const [cancelOpen, setCancelOpen] = React.useState(false);
  const [reviewTarget, setReviewTarget] = React.useState<{
    readonly request: CancellationResponse;
    readonly action: "APPROVE" | "REJECT";
  } | null>(null);
  const [actionNotice, setActionNotice] = React.useState<string | null>(null);

  const itemsById = React.useMemo(() => buildOrderItemsMap(order.items), [order.items]);
  const canInitiateCancel = isOrderEligibleForMerchantCancel(order);
  const hasPendingReview = cancellations.some((c) => c.status === "PENDING_REVIEW");

  return (
    <SurfaceCard
      title="Cancellation requests & decisions"
      description="Pre-pack cancellations apply automatically and release allocations; post-pack PROCESSING cancellations enter PENDING_REVIEW and require merchant approval or rejection."
      headerAction={
        canViewFinancials && canInitiateCancel && !hasPendingReview ? (
          <PermissionGate anyOf={["ORDER_CANCEL_APPROVE"]}>
            <Button variant="outline" size="sm" onClick={() => setCancelOpen(true)}>
              Cancel order
            </Button>
          </PermissionGate>
        ) : undefined
      }
    >
      {!canViewFinancials ? (
        <Alert tone="info" title="Cancellation records restricted">
          Viewing and deciding order cancellation requests requires ORDER_VIEW and
          ORDER_CANCEL_APPROVE permissions.
        </Alert>
      ) : (
        <div className="space-y-4">
          {actionNotice ? (
            <Alert tone="info" title="Cancellation updated">
              {actionNotice}
            </Alert>
          ) : null}

          {isError ? (
            <ErrorState
              title="Could not load cancellation requests"
              description={getMerchantErrorMessage(error)}
              action={
                <Button variant="outline" size="sm" onClick={onRetry}>
                  Retry
                </Button>
              }
            />
          ) : isLoading ? (
            <p className="text-sm text-ink-muted">Loading cancellation history…</p>
          ) : cancellations.length === 0 ? (
            <p className="text-sm text-ink-muted">
              No cancellation requests recorded for this order.
            </p>
          ) : (
            <div className="space-y-3">
              {cancellations.map((req) => (
                <div
                  key={req.id}
                  className="space-y-3 rounded-[8px] border border-border bg-surface-subtle/40 p-4"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-mono text-xs font-semibold text-ink">
                        {formatShortId(req.id)}
                      </span>
                      <CancellationStatusBadge status={req.status} />
                      {req.financialRecoveryPending ? (
                        <Badge tone="warning">Refund recovery pending</Badge>
                      ) : null}
                    </div>
                    <span className="text-xs text-ink-muted">
                      Submitted {formatOrderTimestamp(req.createdAt)}
                      {req.resolvedAt ? ` · Resolved ${formatOrderTimestamp(req.resolvedAt)}` : ""}
                    </span>
                  </div>

                  {req.items && req.items.length > 0 ? (
                    <ul className="space-y-1 text-xs text-ink-muted">
                      {req.items.map((line, idx) => {
                        const orderLine = line.orderItemId
                          ? itemsById.get(line.orderItemId)
                          : undefined;
                        return (
                          <li key={line.orderItemId ?? idx}>
                            {orderLine?.title ?? "Order item"}{" "}
                            <span className="font-mono">
                              ({orderLine?.sku ?? line.orderItemId})
                            </span>{" "}
                            · Qty{" "}
                            <span className="cos-tabular font-semibold text-ink">
                              {line.quantity ?? 0}
                            </span>
                          </li>
                        );
                      })}
                    </ul>
                  ) : null}

                  {req.financialRecoveryPending ? (
                    <Alert tone="warning" title="Captured prepaid recovery obligation recorded">
                      This cancellation created a durable refund obligation
                      {req.financialRecoveryReference ? ` (${req.financialRecoveryReference})` : ""}
                      . Original dispatch invoices remain unchanged; refund execution is handled
                      separately in reconciliation/refund operations.
                    </Alert>
                  ) : null}

                  {req.status === "PENDING_REVIEW" ? (
                    <PermissionGate anyOf={["ORDER_CANCEL_APPROVE"]}>
                      <div className="flex flex-wrap gap-2 pt-1">
                        <Button
                          size="sm"
                          variant="primary"
                          onClick={() => setReviewTarget({ request: req, action: "APPROVE" })}
                        >
                          Approve cancellation
                        </Button>
                        <Button
                          size="sm"
                          variant="outline"
                          onClick={() => setReviewTarget({ request: req, action: "REJECT" })}
                        >
                          Reject cancellation
                        </Button>
                      </div>
                    </PermissionGate>
                  ) : null}
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      <CancelOrderDialog
        open={cancelOpen}
        order={order}
        tenantId={tenantId}
        onClose={() => setCancelOpen(false)}
        onCompleted={(msg) => setActionNotice(msg)}
      />

      {order.orderId ? (
        <ReviewCancellationDialog
          open={Boolean(reviewTarget)}
          request={reviewTarget?.request ?? null}
          action={reviewTarget?.action ?? "APPROVE"}
          tenantId={tenantId}
          orderId={order.orderId}
          onClose={() => setReviewTarget(null)}
          onCompleted={(msg) => setActionNotice(msg)}
        />
      ) : null}
    </SurfaceCard>
  );
}
