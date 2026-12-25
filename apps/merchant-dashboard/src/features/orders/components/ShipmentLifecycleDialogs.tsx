import { useRef, useState } from "react";
import type { ShipmentResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  recordShipmentException,
  recordShipmentRto,
  switchShipmentToManualFallback,
} from "../api/orders-api";
import { validateOptionalHttpsUrl } from "../order-format";

export function ShipmentExceptionDialog({
  shipment,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly shipment: ShipmentResponse;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [reasonCode, setReasonCode] = useState("CUSTOMER_UNAVAILABLE");
  const [notes, setNotes] = useState("");
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);

  async function submit() {
    if (inFlight.current || !shipment.id) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      await recordShipmentException(apiClient, shipment.id, {
        ...(reasonCode.trim() ? { reasonCode: reasonCode.trim() } : {}),
        ...(notes.trim() ? { notes: notes.trim() } : {}),
      });
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        "Delivery exception recorded. Inventory, refunds, and COD collection state were not modified.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setError(getMerchantErrorMessage(caught));
      await onRefresh();
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  return (
    <Dialog
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Record delivery exception"
      description="Transition this dispatched shipment to DELIVERY_EXCEPTION with an auditable carrier note."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Cancel
          </Button>
          <Button onClick={() => void submit()} loading={pending}>
            Save exception
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="info" title="No automatic financial or stock side effects">
          Recording a delivery exception does not restock inventory, trigger a refund, or reconcile
          COD. You can later mark the shipment delivered or initiate RTO.
        </Alert>
        {error ? (
          <Alert tone="danger" title="Could not record exception">
            {error}
          </Alert>
        ) : null}
        <Field label="Reason code" description="Up to 64 characters.">
          <Input
            value={reasonCode}
            maxLength={64}
            disabled={pending}
            onChange={(e) => setReasonCode(e.target.value)}
          />
        </Field>
        <Field label="Notes (optional)" description="Up to 240 characters.">
          <Input
            value={notes}
            maxLength={240}
            disabled={pending}
            placeholder="e.g. Recipient requested reattempt"
            onChange={(e) => setNotes(e.target.value)}
          />
        </Field>
      </div>
    </Dialog>
  );
}

export function ShipmentRtoDialog({
  shipment,
  targetState,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly shipment: ShipmentResponse;
  readonly targetState: "RTO" | "RETURNED_TO_ORIGIN";
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [reason, setReason] = useState("");
  const [handoffNote, setHandoffNote] = useState("");
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const isReceipt = targetState === "RETURNED_TO_ORIGIN";

  async function submit() {
    if (inFlight.current || !shipment.id) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      await recordShipmentRto(apiClient, shipment.id, {
        targetState,
        ...(reason.trim() ? { reason: reason.trim() } : {}),
        ...(isReceipt && handoffNote.trim() ? { handoffNote: handoffNote.trim() } : {}),
      });
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        isReceipt
          ? "Physical RTO receipt recorded and handed off for Phase 7C return inspection. No blind restock, auto-refund, or COD change occurred."
          : "Shipment marked RTO in progress. Inventory and COD remain unchanged until physical receipt and inspection.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setError(getMerchantErrorMessage(caught));
      await onRefresh();
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  return (
    <Dialog
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title={isReceipt ? "Confirm physical RTO receipt" : "Initiate RTO"}
      description={
        isReceipt
          ? "Confirm the parcel physically returned to the origin warehouse to hand off into Phase 7C inspection."
          : "Mark this shipment as returning to origin (RTO)."
      }
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Cancel
          </Button>
          <Button onClick={() => void submit()} loading={pending}>
            {isReceipt ? "Confirm physical receipt" : "Mark RTO"}
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="warning" title="No blind restocking or automatic refunds">
          {isReceipt
            ? "Returned goods are NOT immediately sellable. Physical receipt creates a Phase 7C return inspection handoff without restocking inventory, issuing refunds, or reconciling COD. Full return inspection UI arrives in Phase 9E."
            : "Initiating RTO preserves existing invoices, does not restock inventory, does not issue a refund, and does not modify COD state."}
        </Alert>
        {error ? (
          <Alert tone="danger" title="RTO transition failed">
            {error}
          </Alert>
        ) : null}
        <Field label="Reason (optional)" description="Up to 240 characters.">
          <Input
            value={reason}
            maxLength={240}
            disabled={pending}
            placeholder={isReceipt ? "Parcel received at warehouse" : "Customer refused delivery"}
            onChange={(e) => setReason(e.target.value)}
          />
        </Field>
        {isReceipt ? (
          <Field label="Inspection handoff note (optional)" description="Up to 240 characters.">
            <Input
              value={handoffNote}
              maxLength={240}
              disabled={pending}
              placeholder="Outer box sealed, pending QC"
              onChange={(e) => setHandoffNote(e.target.value)}
            />
          </Field>
        ) : null}
      </div>
    </Dialog>
  );
}

export function ManualFallbackDialog({
  shipment,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly shipment: ShipmentResponse;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [reason, setReason] = useState("");
  const [carrier, setCarrier] = useState(shipment.carrier ?? "");
  const [trackingNumber, setTrackingNumber] = useState(shipment.trackingNumber ?? "");
  const [trackingUrl, setTrackingUrl] = useState(shipment.trackingUrl ?? "");
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly blockedByAmbiguity?: boolean;
  } | null>(null);
  const inFlight = useRef(false);

  const urlError = validateOptionalHttpsUrl(trackingUrl);
  const reasonError = !reason.trim() ? "Enter a reason for switching to manual fallback." : null;

  async function submit() {
    setSubmitted(true);
    if (inFlight.current || urlError || reasonError || !shipment.id) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      await switchShipmentToManualFallback(apiClient, shipment.id, {
        reason: reason.trim(),
        ...(carrier.trim() ? { carrier: carrier.trim() } : {}),
        ...(trackingNumber.trim() ? { trackingNumber: trackingNumber.trim() } : {}),
        ...(trackingUrl.trim() ? { trackingUrl: trackingUrl.trim() } : {}),
      });
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        "Shipment switched to manual fallback. Shipment ID and line quantities were preserved; proceed with Pack / Dispatch manually.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      const blocked =
        isMerchantApiError(caught) &&
        (caught.code === "SHIPPING_OUTCOME_UNRESOLVED" ||
          caught.code === "SHIPPING_TIMEOUT_AMBIGUOUS");
      setError({
        title: blocked
          ? "Manual fallback blocked by unresolved provider operation"
          : "Manual fallback rejected",
        detail: blocked
          ? `${getMerchantErrorMessage(caught)} Reconcile the pending Shiprocket operation before switching this shipment to manual fulfilment.`
          : getMerchantErrorMessage(caught),
        blockedByAmbiguity: blocked,
      });
      await onRefresh();
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  return (
    <Dialog
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Switch to manual fallback"
      description="Retain this shipment's identity and line quantities while switching from courier integration to manual dispatch."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Cancel
          </Button>
          <Button onClick={() => void submit()} loading={pending}>
            Enable manual fallback
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="warning" title="Guarded by backend provider leases">
          Manual fallback is permitted only on DRAFT or PACKED shipments when no external Shiprocket
          operation is INITIATING or TIMEOUT_AMBIGUOUS. Once enabled, Shiprocket endpoints are
          blocked for this shipment.
        </Alert>
        {error ? (
          <Alert tone={error.blockedByAmbiguity ? "warning" : "danger"} title={error.title}>
            {error.detail}
          </Alert>
        ) : null}
        <Field
          label="Fallback reason"
          required
          description="Recorded in tracking history and audit logs (up to 240 characters)."
          error={submitted && reasonError ? reasonError : undefined}
        >
          <Input
            value={reason}
            maxLength={240}
            disabled={pending}
            placeholder="e.g. Shiprocket outage — dispatching via local courier"
            onChange={(e) => setReason(e.target.value)}
          />
        </Field>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field label="Manual carrier (optional)">
            <Input
              value={carrier}
              maxLength={120}
              disabled={pending}
              onChange={(e) => setCarrier(e.target.value)}
            />
          </Field>
          <Field label="Manual AWB / tracking (optional)">
            <Input
              value={trackingNumber}
              maxLength={120}
              disabled={pending}
              onChange={(e) => setTrackingNumber(e.target.value)}
            />
          </Field>
        </div>
        <Field
          label="Tracking URL (optional)"
          description="Must use https:// when supplied."
          error={submitted && urlError ? urlError : undefined}
        >
          <Input
            type="url"
            value={trackingUrl}
            disabled={pending}
            placeholder="https://track.example.com/..."
            onChange={(e) => setTrackingUrl(e.target.value)}
          />
        </Field>
      </div>
    </Dialog>
  );
}
