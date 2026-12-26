import { useRef, useState } from "react";
import type {
  CancellationResponse,
  ExchangeResponse,
  InitiateOrderRefundRequest,
  InitiateRefundLineRequest,
  MerchantOrderDetailResponse,
  MerchantRefundDetailResponse,
  OrderRefundItemCapacityView,
  OrderRefundSummaryResponse,
  ReturnResponse,
} from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { formatPaiseToInput, parseInrToPaise } from "../../catalog/validation/catalog-money";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { initiateOrderRefund } from "../api/refunds-api";
import { formatOrderMoney } from "../order-format";
import {
  COD_REFUND_CHANNELS,
  computePendingCommittedPaise,
  computeSucceededRefundedPaise,
  isUncertainRefundFailure,
  makeRefundIdempotencyKey,
  REFUND_OFFLINE_REF_MAX_LENGTH,
  REFUND_REASON_CODE_OPTIONS,
  REFUND_REASON_MAX_LENGTH,
  REFUND_STEP_UP_THRESHOLD_PAISE,
  safeAddPaise,
  validateOfflinePayoutRef,
  validateRefundReasonText,
} from "../refund-format";

type RefundMode = "RETURN_OBLIGATION" | "CANCELLATION_REQUEST" | "LINE_ITEMS" | "ORDER_ADJUSTMENT";

interface ItemDraft {
  readonly selected: boolean;
  readonly qty: string;
  readonly amount: string;
}

const ACTIVE_EXCHANGE_STATUSES = new Set([
  "REQUESTED",
  "RESERVED",
  "REPLACEMENT_CREATED",
  "COMPLETED",
]);

function getEligibleReturns(
  returns: readonly ReturnResponse[],
  exchanges: readonly ExchangeResponse[],
  existingRefunds: readonly MerchantRefundDetailResponse[],
): ReturnResponse[] {
  const activeExchangeReturnIds = new Set<string>();
  const fallbackReturnIds = new Set<string>();
  for (const ex of exchanges) {
    if (!ex.returnRequestId) continue;
    if (ex.status && ACTIVE_EXCHANGE_STATUSES.has(ex.status)) {
      activeExchangeReturnIds.add(ex.returnRequestId);
    }
    if (ex.status === "STOCK_UNAVAILABLE_REFUND_FALLBACK" || ex.refundFallbackPending) {
      fallbackReturnIds.add(ex.returnRequestId);
    }
  }
  const activeRefundReturnIds = new Set<string>();
  for (const ref of existingRefunds) {
    if (ref.returnRequestId && ref.status !== "FAILED") {
      activeRefundReturnIds.add(ref.returnRequestId);
    }
  }
  return returns.filter((ret) => {
    if (!ret.id) return false;
    if (activeRefundReturnIds.has(ret.id)) return false;
    if (activeExchangeReturnIds.has(ret.id) && !fallbackReturnIds.has(ret.id)) return false;
    return ret.status === "RESOLUTION_PENDING" || fallbackReturnIds.has(ret.id);
  });
}

function getEligibleCancellations(
  cancellations: readonly CancellationResponse[],
  existingRefunds: readonly MerchantRefundDetailResponse[],
): CancellationResponse[] {
  const existingCancelRefunds = new Set<string>();
  for (const ref of existingRefunds) {
    if (ref.cancellationRequestId && ref.status !== "FAILED") {
      existingCancelRefunds.add(ref.cancellationRequestId);
    }
  }
  return cancellations.filter((c) => {
    if (!c.id || existingCancelRefunds.has(c.id)) return false;
    return (
      c.status === "AUTO_APPROVED" ||
      c.status === "APPROVED" ||
      c.status === "APPLIED" ||
      c.status === "RECOVERY_REQUIRED"
    );
  });
}

export function RefundRequestDialog({
  open,
  order,
  refundSummary,
  returns,
  cancellations,
  exchanges,
  initialReturnRequestId,
  onClose,
  onRefresh,
  onSuccess,
}: {
  readonly open: boolean;
  readonly order: MerchantOrderDetailResponse;
  readonly refundSummary: OrderRefundSummaryResponse;
  readonly returns: readonly ReturnResponse[];
  readonly cancellations: readonly CancellationResponse[];
  readonly exchanges: readonly ExchangeResponse[];
  readonly initialReturnRequestId?: string;
  readonly onClose: () => void;
  readonly onRefresh: () => Promise<void>;
  readonly onSuccess: (message: string, refund: MerchantRefundDetailResponse) => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const orderId = order.orderId ?? "";
  const currency = order.currency ?? "INR";
  const isCod = order.paymentMethod === "COD";

  const eligibleReturns = getEligibleReturns(returns, exchanges, refundSummary.refunds ?? []);
  const eligibleCancellations = getEligibleCancellations(
    cancellations,
    refundSummary.refunds ?? [],
  );
  const itemCapacities = refundSummary.itemCapacities ?? [];

  const defaultMode: RefundMode =
    initialReturnRequestId && eligibleReturns.some((r) => r.id === initialReturnRequestId)
      ? "RETURN_OBLIGATION"
      : eligibleReturns.length > 0
        ? "RETURN_OBLIGATION"
        : eligibleCancellations.length > 0
          ? "CANCELLATION_REQUEST"
          : "ORDER_ADJUSTMENT";

  const [mode, setMode] = useState<RefundMode>(defaultMode);
  const [returnRequestId, setReturnRequestId] = useState(
    initialReturnRequestId && eligibleReturns.some((r) => r.id === initialReturnRequestId)
      ? initialReturnRequestId
      : (eligibleReturns[0]?.id ?? ""),
  );
  const [cancellationRequestId, setCancellationRequestId] = useState(
    eligibleCancellations[0]?.id ?? "",
  );
  const [codChannel, setCodChannel] = useState<"BANK_TRANSFER" | "UPI_PAYOUT">("BANK_TRANSFER");
  const [offlinePayoutRef, setOfflinePayoutRef] = useState("");
  const [reasonCode, setReasonCode] = useState(
    defaultMode === "RETURN_OBLIGATION"
      ? "RETURN_APPROVED"
      : defaultMode === "CANCELLATION_REQUEST"
        ? "ORDER_CANCELLED"
        : "SERVICE_ADJUSTMENT",
  );
  const [reason, setReason] = useState("");
  const [adjustmentAmount, setAdjustmentAmount] = useState("");
  const [shippingAmount, setShippingAmount] = useState("");
  const [codFeeAmount, setCodFeeAmount] = useState("");
  const [itemDrafts, setItemDrafts] = useState<Readonly<Record<string, ItemDraft>>>(() => {
    const initial: Record<string, ItemDraft> = {};
    for (const cap of itemCapacities) {
      if (!cap.orderItemId) continue;
      initial[cap.orderItemId] = {
        selected: false,
        qty: String(Math.max(1, cap.remainingRefundableQty ?? 1)),
        amount: "",
      };
    }
    return initial;
  });

  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "warning" | "danger";
    readonly title: string;
    readonly detail: string;
  } | null>(null);

  const inFlight = useRef(false);
  const idempotencyKeyRef = useRef<string | null>(null);

  if (!open) return null;

  const fundingCeiling = refundSummary.fundingCeilingPaise ?? 0;
  const committedTotal = refundSummary.committedRefundPaise ?? 0;
  const remainingCeiling = refundSummary.remainingRefundablePaise ?? 0;
  const succeededTotal = computeSucceededRefundedPaise(refundSummary);
  const pendingCommitted = computePendingCommittedPaise(refundSummary);

  const maxShippingRemaining = Math.max(
    0,
    (refundSummary.maxShippingRefundPaise ?? 0) - (refundSummary.committedShippingPaise ?? 0),
  );
  const maxCodFeeRemaining = Math.max(
    0,
    (refundSummary.maxCodFeeRefundPaise ?? 0) - (refundSummary.committedCodFeePaise ?? 0),
  );

  function computeLineValidation(): {
    readonly ok: boolean;
    readonly error?: string;
    readonly lines: InitiateRefundLineRequest[];
    readonly previewPaise: number | null;
  } {
    const lines: InitiateRefundLineRequest[] = [];
    const previewAmounts: number[] = [];

    for (const cap of itemCapacities) {
      const id = cap.orderItemId;
      if (!id) continue;
      const draft = itemDrafts[id];
      if (!draft?.selected) continue;

      const qtyNum = Number.parseInt(draft.qty.trim(), 10);
      if (!/^\d+$/.test(draft.qty.trim()) || !Number.isSafeInteger(qtyNum) || qtyNum < 1) {
        return {
          ok: false,
          error: `Enter a valid whole refund quantity (>= 1) for ${cap.skuSnapshot ?? "item"}.`,
          lines: [],
          previewPaise: null,
        };
      }
      const remQty = cap.remainingRefundableQty ?? 0;
      if (qtyNum > remQty) {
        return {
          ok: false,
          error: `Refund quantity (${qtyNum}) exceeds eligible remaining units (${remQty}) for ${cap.skuSnapshot ?? "item"}.`,
          lines: [],
          previewPaise: null,
        };
      }
      const linePayload: InitiateRefundLineRequest = {
        componentType: "ITEM",
        orderItemId: id,
        quantity: qtyNum,
      };
      if (draft.amount.trim()) {
        const parsed = parseInrToPaise(draft.amount, { allowZero: false });
        if (!parsed.ok) {
          return {
            ok: false,
            error: `Invalid amount for ${cap.skuSnapshot ?? "item"}: ${parsed.error}`,
            lines: [],
            previewPaise: null,
          };
        }
        const remPaise = cap.remainingRefundablePaise ?? 0;
        if (parsed.paise > remPaise) {
          return {
            ok: false,
            error: `Amount for ${cap.skuSnapshot ?? "item"} exceeds remaining line balance (${formatOrderMoney(remPaise, currency)}).`,
            lines: [],
            previewPaise: null,
          };
        }
        lines.push({ ...linePayload, amountPaise: parsed.paise });
        previewAmounts.push(parsed.paise);
      } else {
        lines.push(linePayload);
        // Pro-rated preview stays informational; backend computes final exact amount
        const ordered = Math.max(1, cap.orderedQty ?? 1);
        const est = Math.floor(((cap.lineTotalPaise ?? 0) * qtyNum) / ordered);
        previewAmounts.push(Math.min(est, cap.remainingRefundablePaise ?? 0));
      }
    }

    if (shippingAmount.trim()) {
      const parsed = parseInrToPaise(shippingAmount, { allowZero: false });
      if (!parsed.ok) {
        return {
          ok: false,
          error: `Invalid shipping refund: ${parsed.error}`,
          lines: [],
          previewPaise: null,
        };
      }
      if (parsed.paise > maxShippingRemaining) {
        return {
          ok: false,
          error: `Shipping refund exceeds remaining refundable shipping (${formatOrderMoney(maxShippingRemaining, currency)}).`,
          lines: [],
          previewPaise: null,
        };
      }
      lines.push({ componentType: "SHIPPING", amountPaise: parsed.paise });
      previewAmounts.push(parsed.paise);
    }

    if (isCod && codFeeAmount.trim()) {
      const parsed = parseInrToPaise(codFeeAmount, { allowZero: false });
      if (!parsed.ok) {
        return {
          ok: false,
          error: `Invalid COD fee refund: ${parsed.error}`,
          lines: [],
          previewPaise: null,
        };
      }
      if (parsed.paise > maxCodFeeRemaining) {
        return {
          ok: false,
          error: `COD fee refund exceeds remaining refundable COD fee (${formatOrderMoney(maxCodFeeRemaining, currency)}).`,
          lines: [],
          previewPaise: null,
        };
      }
      lines.push({ componentType: "COD_FEE", amountPaise: parsed.paise });
      previewAmounts.push(parsed.paise);
    }

    if (lines.length === 0) {
      return {
        ok: false,
        error: "Select at least one eligible item, shipping amount, or COD fee to refund.",
        lines: [],
        previewPaise: null,
      };
    }

    const total = safeAddPaise(previewAmounts);
    if (total === null) {
      return {
        ok: false,
        error: "Combined refund amount exceeds safe integer range.",
        lines: [],
        previewPaise: null,
      };
    }
    if (total > remainingCeiling) {
      return {
        ok: false,
        error: `Requested total (${formatOrderMoney(total, currency)}) exceeds remaining refundable balance (${formatOrderMoney(remainingCeiling, currency)}).`,
        lines: [],
        previewPaise: total,
      };
    }

    return { ok: true, lines, previewPaise: total };
  }

  function buildPayload(): {
    readonly ok: boolean;
    readonly error?: string;
    readonly payload?: InitiateOrderRefundRequest;
    readonly previewPaise: number | null;
  } {
    const reasonCheck = validateRefundReasonText(reason);
    if (!reasonCheck.ok) {
      return { ok: false, error: reasonCheck.error, previewPaise: null };
    }
    const payoutCheck = validateOfflinePayoutRef(offlinePayoutRef, isCod);
    if (!payoutCheck.ok) {
      return { ok: false, error: payoutCheck.error, previewPaise: null };
    }

    const base: InitiateOrderRefundRequest = {
      refundChannel: isCod ? codChannel : "GATEWAY",
      ...(isCod && payoutCheck.value ? { offlinePayoutRef: payoutCheck.value } : {}),
      reasonCode,
      reason: reasonCheck.value,
    };

    if (mode === "RETURN_OBLIGATION") {
      if (!returnRequestId) {
        return { ok: false, error: "Select an eligible return request.", previewPaise: null };
      }
      return {
        ok: true,
        payload: { ...base, returnRequestId },
        previewPaise: null,
      };
    }

    if (mode === "CANCELLATION_REQUEST") {
      if (!cancellationRequestId) {
        return { ok: false, error: "Select an eligible cancellation request.", previewPaise: null };
      }
      return {
        ok: true,
        payload: { ...base, cancellationRequestId },
        previewPaise: null,
      };
    }

    if (mode === "LINE_ITEMS") {
      const check = computeLineValidation();
      if (!check.ok) {
        return { ok: false, error: check.error, previewPaise: check.previewPaise };
      }
      return {
        ok: true,
        payload: { ...base, lines: check.lines },
        previewPaise: check.previewPaise,
      };
    }

    const parsedAdj = parseInrToPaise(adjustmentAmount, { allowZero: false });
    if (!parsedAdj.ok) {
      return { ok: false, error: parsedAdj.error, previewPaise: null };
    }
    if (parsedAdj.paise > remainingCeiling) {
      return {
        ok: false,
        error: `Requested refund (${formatOrderMoney(parsedAdj.paise, currency)}) exceeds remaining refundable balance (${formatOrderMoney(remainingCeiling, currency)}).`,
        previewPaise: parsedAdj.paise,
      };
    }
    return {
      ok: true,
      payload: { ...base, amountPaise: parsedAdj.paise },
      previewPaise: parsedAdj.paise,
    };
  }

  const liveAdjParsed =
    mode === "ORDER_ADJUSTMENT" && adjustmentAmount.trim()
      ? parseInrToPaise(adjustmentAmount, { allowZero: false })
      : null;
  const linePreview = mode === "LINE_ITEMS" ? computeLineValidation().previewPaise : null;
  const activePreviewPaise =
    mode === "ORDER_ADJUSTMENT"
      ? liveAdjParsed?.ok
        ? liveAdjParsed.paise
        : null
      : mode === "LINE_ITEMS"
        ? linePreview
        : null;
  const willRequireStepUp =
    activePreviewPaise !== null && activePreviewPaise >= REFUND_STEP_UP_THRESHOLD_PAISE;

  async function executeSubmit(forceFreshStepUp: boolean) {
    if (inFlight.current || uncertain) return;
    const built = buildPayload();
    if (!built.ok || !built.payload) {
      setFeedback({
        tone: "danger",
        title: "Check refund inputs",
        detail: built.error ?? "Fix validation errors before submitting.",
      });
      return;
    }

    const needsMfa =
      forceFreshStepUp ||
      (built.previewPaise !== null && built.previewPaise >= REFUND_STEP_UP_THRESHOLD_PAISE);
    if (needsMfa) {
      const stepUp = await requestStepUp({
        reason: `Authorize refund on ${order.orderNumber ?? orderId}${built.previewPaise !== null ? ` (${formatOrderMoney(built.previewPaise, currency)})` : ""}`,
        requiredPermission: "REFUND_INITIATE",
        forceFresh: forceFreshStepUp,
      });
      if (!stepUp.ok) {
        if (stepUp.reason !== "CANCELLED") {
          setFeedback({
            tone: "warning",
            title: "Step-up verification interrupted",
            detail:
              stepUp.reason === "PERMISSION_REVOKED"
                ? "REFUND_INITIATE permission is no longer granted in this workspace."
                : stepUp.reason === "WORKSPACE_CHANGED"
                  ? "Workspace changed during MFA verification. No refund was submitted."
                  : "Multi-factor verification did not complete. No refund was submitted.",
          });
        }
        return;
      }
    }

    if (!idempotencyKeyRef.current) {
      idempotencyKeyRef.current = makeRefundIdempotencyKey("refund-init");
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setFeedback(null);

    try {
      const res = await initiateOrderRefund(
        apiClient,
        orderId,
        built.payload,
        idempotencyKeyRef.current,
      );
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      const amtLabel = formatOrderMoney(res.amountPaise ?? 0, res.currency ?? currency);
      if (res.outcomeUncertainty && res.outcomeUncertainty !== "NONE") {
        onSuccess(
          `Refund ${amtLabel} submitted with uncertain provider status (${res.outcomeUncertainty.replaceAll("_", " ")}). Do not reissue — monitor reconciliation.`,
          res,
        );
      } else {
        onSuccess(
          res.idempotentReplay
            ? `Refund ${amtLabel} replayed safely (status: ${res.status ?? "UNKNOWN"}).`
            : `Refund ${amtLabel} recorded cleanly (status: ${res.status ?? "REQUESTED"}).`,
          res,
        );
      }
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (
        isMerchantApiError(caught) &&
        caught.code === "MFA_STEP_UP_REQUIRED" &&
        !forceFreshStepUp
      ) {
        // Backend rejected before committing due to expired/missing MFA window — keep exact idempotency key and step up!
        release();
        inFlight.current = false;
        setPending(false);
        await executeSubmit(true);
        return;
      }
      if (isUncertainRefundFailure(caught)) {
        setUncertain(true);
        setFeedback({
          tone: "warning",
          title: "Refund outcome uncertain — do not resubmit blindly",
          detail:
            "The server response could not be confirmed. Refresh the order refund ledger and credit notes to verify whether this refund was already reserved or sent to the gateway before attempting another refund.",
        });
      } else {
        idempotencyKeyRef.current = null;
        setFeedback({
          tone: "danger",
          title: "Refund could not be initiated",
          detail: getMerchantErrorMessage(caught),
        });
      }
      await onRefresh();
    } finally {
      if (inFlight.current) {
        release();
        inFlight.current = false;
        if (isScopeCurrent(scope)) setPending(false);
      }
    }
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!pending) onClose();
      }}
      title={isCod ? "Issue offline COD refund" : "Issue prepaid gateway refund"}
      description={`Authoritative cumulative capacity enforced by PostgreSQL locks on ${order.orderNumber ?? orderId}.`}
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            {uncertain ? "Close & inspect ledger" : "Cancel"}
          </Button>
          {!uncertain ? (
            <Button
              onClick={() => {
                setSubmitted(true);
                void executeSubmit(false);
              }}
              loading={pending}
              disabled={remainingCeiling <= 0}
            >
              {willRequireStepUp ? "Verify MFA & submit refund" : "Submit refund"}
            </Button>
          ) : null}
        </>
      }
    >
      <div className="space-y-4">
        <div
          className="grid grid-cols-1 gap-2 rounded-[8px] border border-border bg-surface-subtle/60 p-3 text-xs sm:grid-cols-4"
          aria-label="Cumulative refund balance context"
        >
          <div>
            <p className="text-ink-muted">Original paid</p>
            <p className="font-mono text-sm font-semibold tabular-nums text-ink">
              {formatOrderMoney(fundingCeiling, currency)}
            </p>
          </div>
          <div>
            <p className="text-ink-muted">Succeeded refunded</p>
            <p className="font-mono text-sm font-semibold tabular-nums text-ink">
              {formatOrderMoney(succeededTotal, currency)}
            </p>
          </div>
          <div>
            <p className="text-ink-muted">Pending commitments</p>
            <p className="font-mono text-sm font-semibold tabular-nums text-ink">
              {formatOrderMoney(pendingCommitted, currency)}
            </p>
          </div>
          <div>
            <p className="text-ink-muted">Remaining refundable</p>
            <p className="font-mono text-sm font-semibold tabular-nums text-ink">
              {formatOrderMoney(remainingCeiling, currency)}
            </p>
          </div>
        </div>
        {committedTotal > 0 ? (
          <p className="text-xs text-ink-muted">
            Total cumulative commitments consuming cap:{" "}
            <span className="font-mono font-medium text-ink">
              {formatOrderMoney(committedTotal, currency)}
            </span>
            . Pending/processing refunds reduce available balance until finalized or definitively
            failed.
          </p>
        ) : null}

        {willRequireStepUp ? (
          <Alert tone="warning" title="Step-up MFA required (≥ ₹5,000.00)">
            Refunds of {formatOrderMoney(REFUND_STEP_UP_THRESHOLD_PAISE, currency)} or more require
            fresh authenticator verification before submission.
          </Alert>
        ) : (
          <Alert tone="info" title={isCod ? "Offline payout audit" : "Backend MFA enforcement"}>
            {isCod
              ? "COD refunds record an offline bank/UPI payout separately from COD collection and reconciliation status. Inventory is never adjusted during refund execution."
              : "Online refunds execute through the backend payment adapter only. If an obligation totals ₹5,000.00 or more, the backend will prompt for step-up MFA. Inventory is never adjusted during refund execution."}
          </Alert>
        )}

        {feedback ? (
          <Alert tone={feedback.tone} title={feedback.title}>
            {feedback.detail}
          </Alert>
        ) : null}

        <Field label="Refund source mode" required>
          <Select
            aria-label="Refund source mode"
            value={mode}
            disabled={pending || uncertain}
            onChange={(event) => {
              const next = event.target.value as RefundMode;
              setMode(next);
              setFeedback(null);
              if (next === "RETURN_OBLIGATION") setReasonCode("RETURN_APPROVED");
              else if (next === "CANCELLATION_REQUEST") setReasonCode("ORDER_CANCELLED");
              else setReasonCode("SERVICE_ADJUSTMENT");
            }}
          >
            {eligibleReturns.length > 0 ? (
              <option value="RETURN_OBLIGATION">
                Return / exchange-fallback obligation ({eligibleReturns.length})
              </option>
            ) : null}
            {eligibleCancellations.length > 0 ? (
              <option value="CANCELLATION_REQUEST">
                Approved cancellation request ({eligibleCancellations.length})
              </option>
            ) : null}
            <option value="LINE_ITEMS">Line items &amp; ancillary fees</option>
            <option value="ORDER_ADJUSTMENT">Order-level adjustment</option>
          </Select>
        </Field>

        {mode === "RETURN_OBLIGATION" ? (
          <Field
            label="Eligible return request"
            required
            description="Backend calculates exact pro-rated refundable amount from inspected non-exchanged units."
          >
            <Select
              aria-label="Eligible return request"
              value={returnRequestId}
              disabled={pending || uncertain}
              onChange={(e) => setReturnRequestId(e.target.value)}
            >
              {eligibleReturns.map((ret) => {
                const isFallback = (exchanges ?? []).some(
                  (ex) =>
                    ex.returnRequestId === ret.id &&
                    (ex.status === "STOCK_UNAVAILABLE_REFUND_FALLBACK" || ex.refundFallbackPending),
                );
                return (
                  <option key={ret.id} value={ret.id}>
                    {ret.id?.slice(0, 8)}… · {isFallback ? "Exchange fallback" : ret.status} ·{" "}
                    {ret.reason?.replaceAll("_", " ") ?? "Return"}
                  </option>
                );
              })}
            </Select>
          </Field>
        ) : null}

        {mode === "CANCELLATION_REQUEST" ? (
          <Field
            label="Eligible cancellation request"
            required
            description="Includes remaining shipping/COD fee automatically when the entire order is cancelled."
          >
            <Select
              aria-label="Eligible cancellation request"
              value={cancellationRequestId}
              disabled={pending || uncertain}
              onChange={(e) => setCancellationRequestId(e.target.value)}
            >
              {eligibleCancellations.map((c) => (
                <option key={c.id} value={c.id}>
                  {c.id?.slice(0, 8)}… · {c.status} ·{" "}
                  {c.financialRecoveryPending
                    ? "Recovery pending"
                    : `${c.items?.length ?? 0} item(s)`}
                </option>
              ))}
            </Select>
          </Field>
        ) : null}

        {mode === "LINE_ITEMS" ? (
          <div className="space-y-3 rounded-[8px] border border-border p-3">
            <p className="text-xs font-medium text-ink">Eligible line-item allocation</p>
            <div className="overflow-x-auto">
              <table className="w-full text-left text-xs">
                <thead className="border-b border-border text-ink-muted">
                  <tr>
                    <th className="py-1.5 pr-2">Item</th>
                    <th className="py-1.5 px-2 text-right">Eligible qty</th>
                    <th className="py-1.5 px-2 text-right">Remaining ₹</th>
                    <th className="py-1.5 px-2">Refund qty</th>
                    <th className="py-1.5 pl-2">Override ₹ (optional)</th>
                  </tr>
                </thead>
                <tbody>
                  {itemCapacities.map((cap: OrderRefundItemCapacityView) => {
                    const id = cap.orderItemId ?? "";
                    const remQty = cap.remainingRefundableQty ?? 0;
                    const remPaise = cap.remainingRefundablePaise ?? 0;
                    const canPick = Boolean(id && remQty > 0 && remPaise > 0);
                    const draft = itemDrafts[id] ?? { selected: false, qty: "1", amount: "" };
                    return (
                      <tr key={id} className="border-b border-border/60 last:border-b-0">
                        <td className="py-2 pr-2 align-top">
                          <label className="flex items-start gap-2">
                            <input
                              type="checkbox"
                              className="mt-0.5 h-4 w-4 rounded border-border"
                              disabled={!canPick || pending || uncertain}
                              checked={draft.selected}
                              onChange={(e) => {
                                setItemDrafts((prev) => ({
                                  ...prev,
                                  [id]: { ...draft, selected: e.target.checked },
                                }));
                              }}
                            />
                            <span>
                              <span className="block font-medium text-ink">
                                {cap.titleSnapshot ?? "Item"}
                              </span>
                              <span className="font-mono text-ink-muted">{cap.skuSnapshot}</span>
                              {!canPick ? (
                                <span className="block text-ink-muted">
                                  Needs returned/cancelled non-exchanged qty
                                </span>
                              ) : null}
                            </span>
                          </label>
                        </td>
                        <td className="py-2 px-2 text-right font-mono tabular-nums align-top">
                          {remQty}
                        </td>
                        <td className="py-2 px-2 text-right font-mono tabular-nums align-top">
                          {formatOrderMoney(remPaise, currency)}
                        </td>
                        <td className="py-2 px-2 align-top">
                          <Input
                            aria-label={`Refund quantity for ${cap.skuSnapshot ?? id}`}
                            type="text"
                            inputMode="numeric"
                            className="w-16 font-mono"
                            disabled={!draft.selected || pending || uncertain}
                            value={draft.qty}
                            onChange={(e) => {
                              setItemDrafts((prev) => ({
                                ...prev,
                                [id]: { ...draft, qty: e.target.value },
                              }));
                            }}
                          />
                        </td>
                        <td className="py-2 pl-2 align-top">
                          <Input
                            aria-label={`Refund amount in INR for ${cap.skuSnapshot ?? id}`}
                            type="text"
                            inputMode="decimal"
                            placeholder="Auto pro-rate"
                            className="w-28 font-mono"
                            disabled={!draft.selected || pending || uncertain}
                            value={draft.amount}
                            onChange={(e) => {
                              setItemDrafts((prev) => ({
                                ...prev,
                                [id]: { ...draft, amount: e.target.value },
                              }));
                            }}
                          />
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="grid grid-cols-1 gap-3 border-t border-border pt-3 sm:grid-cols-2">
              <Field
                label="Shipping refund (INR, optional)"
                description={`Max remaining: ${formatOrderMoney(maxShippingRemaining, currency)}`}
              >
                <Input
                  type="text"
                  inputMode="decimal"
                  placeholder="0.00"
                  disabled={maxShippingRemaining <= 0 || pending || uncertain}
                  value={shippingAmount}
                  onChange={(e) => setShippingAmount(e.target.value)}
                />
              </Field>
              {isCod ? (
                <Field
                  label="COD fee refund (INR, optional)"
                  description={`Max remaining: ${formatOrderMoney(maxCodFeeRemaining, currency)}`}
                >
                  <Input
                    type="text"
                    inputMode="decimal"
                    placeholder="0.00"
                    disabled={maxCodFeeRemaining <= 0 || pending || uncertain}
                    value={codFeeAmount}
                    onChange={(e) => setCodFeeAmount(e.target.value)}
                  />
                </Field>
              ) : null}
            </div>
          </div>
        ) : null}

        {mode === "ORDER_ADJUSTMENT" ? (
          <Field
            label="Refund amount (INR)"
            required
            description={`Exact rupees/paise up to ${formatOrderMoney(remainingCeiling, currency)}. Step-up MFA applies at ₹5,000.00 or more.`}
            error={
              submitted && mode === "ORDER_ADJUSTMENT" && liveAdjParsed && !liveAdjParsed.ok
                ? liveAdjParsed.error
                : undefined
            }
          >
            <div className="flex flex-wrap items-center gap-2">
              <Input
                type="text"
                inputMode="decimal"
                placeholder="e.g. 500.00"
                className="flex-1 font-mono"
                disabled={pending || uncertain}
                value={adjustmentAmount}
                onChange={(e) => setAdjustmentAmount(e.target.value)}
              />
              {remainingCeiling > 0 ? (
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  disabled={pending || uncertain}
                  onClick={() => setAdjustmentAmount(formatPaiseToInput(remainingCeiling))}
                >
                  Fill remaining
                </Button>
              ) : null}
            </div>
          </Field>
        ) : null}

        {isCod ? (
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label="Offline payout channel" required>
              <Select
                aria-label="Offline payout channel"
                value={codChannel}
                disabled={pending || uncertain}
                onChange={(e) => setCodChannel(e.target.value as "BANK_TRANSFER" | "UPI_PAYOUT")}
              >
                {COD_REFUND_CHANNELS.map((ch) => (
                  <option key={ch.value} value={ch.value}>
                    {ch.label}
                  </option>
                ))}
              </Select>
            </Field>
            <Field
              label="Payout ref (UTR / UPI)"
              required
              description={`Up to ${REFUND_OFFLINE_REF_MAX_LENGTH} chars for audit reconciliation.`}
            >
              <Input
                type="text"
                maxLength={REFUND_OFFLINE_REF_MAX_LENGTH}
                placeholder="e.g. UTR-HDFC-20261226-001"
                disabled={pending || uncertain}
                value={offlinePayoutRef}
                onChange={(e) => setOfflinePayoutRef(e.target.value)}
              />
            </Field>
          </div>
        ) : null}

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field label="Reason code" required>
            <Select
              aria-label="Reason code"
              value={reasonCode}
              disabled={pending || uncertain}
              onChange={(e) => setReasonCode(e.target.value)}
            >
              {REFUND_REASON_CODE_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </Select>
          </Field>
          <Field
            label="Audit reason note"
            required
            description={`Required for financial audit trails (1–${REFUND_REASON_MAX_LENGTH} characters).`}
          >
            <Input
              type="text"
              maxLength={REFUND_REASON_MAX_LENGTH}
              placeholder="e.g. Inspected defective seam; partial refund approved"
              disabled={pending || uncertain}
              value={reason}
              onChange={(e) => setReason(e.target.value)}
            />
          </Field>
        </div>

        {activePreviewPaise !== null ? (
          <div className="flex items-center justify-between rounded-[6px] border border-border bg-surface-subtle px-3 py-2 text-xs">
            <span className="text-ink-muted">Requested refund total (informational preview)</span>
            <span className="font-mono text-sm font-semibold tabular-nums text-ink">
              {formatOrderMoney(activePreviewPaise, currency)}
            </span>
          </div>
        ) : null}
      </div>
    </Dialog>
  );
}
