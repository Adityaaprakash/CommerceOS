import { useRef, useState } from "react";
import type { MerchantCodCollectionView, RecordCodCollectionRequest } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { formatPaiseToInput, parseInrToPaise } from "../../catalog/validation/catalog-money";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { reconcileCodCollection, recordCodCollection } from "../api/orders-api";
import { formatOrderMoney } from "../order-format";

const COD_SOURCES: readonly {
  readonly value: RecordCodCollectionRequest["collectionSource"];
  readonly label: string;
}[] = [
  { value: "COURIER", label: "Courier partner cash handover" },
  { value: "MERCHANT", label: "Merchant direct collection" },
  { value: "MANUAL_DELIVERY", label: "Manual delivery runner" },
  { value: "SHIPROCKET_WEBHOOK", label: "Shiprocket remittance notice" },
];

function isUncertainFinancialFailure(error: unknown): boolean {
  return (
    !isMerchantApiError(error) ||
    error.kind === "NETWORK" ||
    error.kind === "ABORTED" ||
    error.status >= 500
  );
}

function hasControlChars(raw: string): boolean {
  for (let i = 0; i < raw.length; i += 1) {
    const code = raw.charCodeAt(i);
    if (code < 0x20 || code === 0x7f) return true;
  }
  return false;
}

function makeIdempotencyKey(prefix: string): string {
  return typeof crypto.randomUUID === "function"
    ? `${prefix}-${crypto.randomUUID()}`
    : `${prefix}-${Date.now()}`;
}

function parseOptionalUtcTimestamp(
  raw: string,
): { readonly ok: true; readonly iso?: string } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!trimmed) return { ok: true };
  const parsed = new Date(trimmed);
  if (Number.isNaN(parsed.getTime())) {
    return { ok: false, error: "Enter a valid date and time or leave blank for server time." };
  }
  if (parsed.getTime() > Date.now() + 5 * 60 * 1000) {
    return { ok: false, error: "Timestamp cannot be more than 5 minutes in the future." };
  }
  return { ok: true, iso: parsed.toISOString() };
}

export function CodCollectionDialog({
  orderId,
  orderNumber,
  cod,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly orderId: string;
  readonly orderNumber?: string;
  readonly cod: MerchantCodCollectionView;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const expectedPaise = cod.expectedAmountPaise ?? 0;

  const [amountInput, setAmountInput] = useState(formatPaiseToInput(expectedPaise));
  const [source, setSource] = useState<RecordCodCollectionRequest["collectionSource"]>("COURIER");
  const [evidence, setEvidence] = useState("");
  const [collectedAt, setCollectedAt] = useState("");
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly tone: "warning" | "danger";
  } | null>(null);
  const inFlight = useRef(false);
  const idempotencyKeyRef = useRef<string | null>(null);

  const parsedAmount = parseInrToPaise(amountInput, { allowZero: false });
  const amountError = !parsedAmount.ok
    ? parsedAmount.error
    : expectedPaise > 0 && parsedAmount.paise !== expectedPaise
      ? `Collected amount must exactly match expected COD obligation (${formatOrderMoney(expectedPaise, cod.currency ?? "INR")}).`
      : null;

  const trimmedEvidence = evidence.trim();
  const evidenceError = !trimmedEvidence
    ? "Enter receipt, courier manifest, or cash handover evidence."
    : trimmedEvidence.length > 255 || hasControlChars(trimmedEvidence)
      ? "Evidence must be at most 255 printable characters."
      : null;

  const parsedTime = parseOptionalUtcTimestamp(collectedAt);
  const timeError = parsedTime.ok ? null : parsedTime.error;

  async function executeCollect(allowForceStepUp: boolean) {
    if (
      inFlight.current ||
      uncertain ||
      !parsedAmount.ok ||
      amountError ||
      evidenceError ||
      !parsedTime.ok
    ) {
      return;
    }
    const stepUp = await requestStepUp({
      reason: `Record COD cash collection for ${orderNumber ?? orderId}`,
      requiredPermission: "ORDER_VIEW",
      forceFresh: allowForceStepUp,
    });
    if (!stepUp.ok) {
      if (stepUp.reason !== "CANCELLED") {
        setError({
          title: "Step-up verification interrupted",
          detail:
            stepUp.reason === "PERMISSION_REVOKED"
              ? "ORDER_VIEW permission is no longer available in this workspace."
              : "Multi-factor verification did not complete. No cash collection was recorded.",
          tone: "warning",
        });
      }
      return;
    }

    if (!idempotencyKeyRef.current) {
      idempotencyKeyRef.current = makeIdempotencyKey("cod-collect");
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const res = await recordCodCollection(
        apiClient,
        orderId,
        {
          collectedAmountPaise: parsedAmount.paise,
          currency: "INR",
          collectionSource: source,
          collectionEvidence: trimmedEvidence,
          ...(parsedTime.iso ? { collectedAt: parsedTime.iso } : {}),
        },
        idempotencyKeyRef.current,
      );
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        res.idempotentReplay
          ? `COD collection replayed safely (${formatOrderMoney(res.collectedAmountPaise ?? parsedAmount.paise, "INR")} collected).`
          : `COD cash collection recorded (${formatOrderMoney(res.collectedAmountPaise ?? parsedAmount.paise, "INR")}). Remittance reconciliation requires FINANCE_EXPORT.`,
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (
        isMerchantApiError(caught) &&
        caught.code === "MFA_STEP_UP_REQUIRED" &&
        !allowForceStepUp
      ) {
        inFlight.current = false;
        setPending(false);
        release();
        await executeCollect(true);
        return;
      }
      if (isUncertainFinancialFailure(caught)) {
        setUncertain(true);
        setError({
          title: "Collection outcome uncertain — do not resubmit blindly",
          detail:
            "The server response could not be confirmed. Refresh the order or COD queue to verify whether the obligation transitioned to COLLECTED before retrying.",
          tone: "warning",
        });
      } else {
        idempotencyKeyRef.current = null;
        setError({
          title: "Could not record cash collection",
          detail: getMerchantErrorMessage(caught),
          tone: "danger",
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
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Record COD cash collected"
      description="Transition this COD obligation from DUE to COLLECTED with step-up MFA and an idempotency key."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Close
          </Button>
          {!uncertain ? (
            <Button
              onClick={() => {
                setSubmitted(true);
                void executeCollect(false);
              }}
              loading={pending}
            >
              Confirm cash collected
            </Button>
          ) : null}
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="info" title="Step-up MFA & exact-amount audit">
          Expected COD obligation:{" "}
          <span className="font-mono font-semibold">
            {formatOrderMoney(expectedPaise, cod.currency ?? "INR")}
          </span>
          . Partial cash amounts are rejected by the ledger. Recording cash collection does not
          reconcile bank settlement or alter delivery status.
        </Alert>
        {error ? (
          <Alert tone={error.tone} title={error.title}>
            {error.detail}
          </Alert>
        ) : null}
        <Field
          label="Collected amount (INR)"
          required
          description="Must exactly match the expected COD obligation."
          error={submitted && amountError ? amountError : undefined}
        >
          <Input
            inputMode="decimal"
            value={amountInput}
            disabled={pending || uncertain}
            onChange={(e) => setAmountInput(e.target.value)}
          />
        </Field>
        <Field label="Collection source" required>
          <Select
            value={source}
            disabled={pending || uncertain}
            onChange={(e) =>
              setSource(e.target.value as RecordCodCollectionRequest["collectionSource"])
            }
          >
            {COD_SOURCES.map((opt) => (
              <option key={opt.value} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </Select>
        </Field>
        <Field
          label="Collection evidence"
          required
          description="Courier manifest ID, receipt number, or cash handover reference (max 255 chars)."
          error={submitted && evidenceError ? evidenceError : undefined}
        >
          <Input
            value={evidence}
            maxLength={255}
            disabled={pending || uncertain}
            placeholder="e.g. MANIFEST-BLR-2026-014 / cash receipt #88"
            onChange={(e) => setEvidence(e.target.value)}
          />
        </Field>
        <Field
          label="Collected at (optional)"
          description="Leave blank to use authoritative database clock time."
          error={submitted && timeError ? timeError : undefined}
        >
          <Input
            type="datetime-local"
            value={collectedAt}
            disabled={pending || uncertain}
            onChange={(e) => setCollectedAt(e.target.value)}
          />
        </Field>
      </div>
    </Dialog>
  );
}

export function CodReconciliationDialog({
  orderId,
  orderNumber,
  cod,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly orderId: string;
  readonly orderNumber?: string;
  readonly cod: MerchantCodCollectionView;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const targetPaise = cod.collectedAmountPaise ?? cod.expectedAmountPaise ?? 0;

  const [amountInput, setAmountInput] = useState(formatPaiseToInput(targetPaise));
  const [remittanceRef, setRemittanceRef] = useState("");
  const [reconciledAt, setReconciledAt] = useState("");
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly tone: "warning" | "danger";
  } | null>(null);
  const inFlight = useRef(false);
  const idempotencyKeyRef = useRef<string | null>(null);

  const parsedAmount = parseInrToPaise(amountInput, { allowZero: false });
  const amountError = !parsedAmount.ok
    ? parsedAmount.error
    : targetPaise > 0 && parsedAmount.paise !== targetPaise
      ? `Reconciled amount must exactly match collected COD amount (${formatOrderMoney(targetPaise, cod.currency ?? "INR")}).`
      : null;

  const trimmedRef = remittanceRef.trim();
  const refError = !trimmedRef
    ? "Enter the bank UTR, NEFT/IMPS reference, or courier settlement batch ID."
    : trimmedRef.length > 128 || hasControlChars(trimmedRef)
      ? "Remittance reference must be at most 128 printable characters."
      : null;

  const parsedTime = parseOptionalUtcTimestamp(reconciledAt);
  const timeError = parsedTime.ok ? null : parsedTime.error;

  async function executeReconcile(allowForceStepUp: boolean) {
    if (
      inFlight.current ||
      uncertain ||
      !parsedAmount.ok ||
      amountError ||
      refError ||
      !parsedTime.ok
    ) {
      return;
    }
    const stepUp = await requestStepUp({
      reason: `Reconcile COD remittance for ${orderNumber ?? orderId}`,
      requiredPermission: "FINANCE_EXPORT",
      forceFresh: allowForceStepUp,
    });
    if (!stepUp.ok) {
      if (stepUp.reason !== "CANCELLED") {
        setError({
          title: "Step-up verification interrupted",
          detail:
            stepUp.reason === "PERMISSION_REVOKED"
              ? "FINANCE_EXPORT permission is no longer available in this workspace."
              : "Multi-factor verification did not complete. No remittance was reconciled.",
          tone: "warning",
        });
      }
      return;
    }

    if (!idempotencyKeyRef.current) {
      idempotencyKeyRef.current = makeIdempotencyKey("cod-reconcile");
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const res = await reconcileCodCollection(
        apiClient,
        orderId,
        {
          reconciledAmountPaise: parsedAmount.paise,
          currency: "INR",
          remittanceRef: trimmedRef,
          ...(parsedTime.iso ? { reconciledAt: parsedTime.iso } : {}),
        },
        idempotencyKeyRef.current,
      );
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        res.idempotentReplay
          ? `COD remittance reconciliation replayed safely (${res.remittanceRef ?? trimmedRef}).`
          : `COD obligation reconciled against remittance ${res.remittanceRef ?? trimmedRef}.`,
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (
        isMerchantApiError(caught) &&
        caught.code === "MFA_STEP_UP_REQUIRED" &&
        !allowForceStepUp
      ) {
        inFlight.current = false;
        setPending(false);
        release();
        await executeReconcile(true);
        return;
      }
      if (isUncertainFinancialFailure(caught)) {
        setUncertain(true);
        setError({
          title: "Reconciliation outcome uncertain — do not resubmit blindly",
          detail:
            "The server response could not be confirmed. Refresh the order or COD queue to verify whether the obligation transitioned to RECONCILED before retrying.",
          tone: "warning",
        });
      } else {
        idempotencyKeyRef.current = null;
        setError({
          title: "Could not reconcile remittance",
          detail: getMerchantErrorMessage(caught),
          tone: "danger",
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
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Reconcile COD remittance"
      description="Match this COLLECTED COD obligation to a bank settlement remittance reference (requires FINANCE_EXPORT and step-up MFA)."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Close
          </Button>
          {!uncertain ? (
            <Button
              onClick={() => {
                setSubmitted(true);
                void executeReconcile(false);
              }}
              loading={pending}
            >
              Confirm remittance reconciliation
            </Button>
          ) : null}
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="info" title="FINANCE_EXPORT & step-up MFA enforced">
          Collected COD amount:{" "}
          <span className="font-mono font-semibold">
            {formatOrderMoney(targetPaise, cod.currency ?? "INR")}
          </span>
          . Settlement amounts must match exactly.
        </Alert>
        {error ? (
          <Alert tone={error.tone} title={error.title}>
            {error.detail}
          </Alert>
        ) : null}
        <Field
          label="Reconciled amount (INR)"
          required
          description="Must exactly match the collected COD amount."
          error={submitted && amountError ? amountError : undefined}
        >
          <Input
            inputMode="decimal"
            value={amountInput}
            disabled={pending || uncertain}
            onChange={(e) => setAmountInput(e.target.value)}
          />
        </Field>
        <Field
          label="Bank remittance reference"
          required
          description="UTR, NEFT/IMPS transaction ID, or courier settlement batch ID (max 128 chars)."
          error={submitted && refError ? refError : undefined}
        >
          <Input
            value={remittanceRef}
            maxLength={128}
            disabled={pending || uncertain}
            placeholder="e.g. UTR-HDFC-20261225-001"
            onChange={(e) => setRemittanceRef(e.target.value)}
          />
        </Field>
        <Field
          label="Settlement timestamp (optional)"
          description="Leave blank to use authoritative database clock time."
          error={submitted && timeError ? timeError : undefined}
        >
          <Input
            type="datetime-local"
            value={reconciledAt}
            disabled={pending || uncertain}
            onChange={(e) => setReconciledAt(e.target.value)}
          />
        </Field>
      </div>
    </Dialog>
  );
}
