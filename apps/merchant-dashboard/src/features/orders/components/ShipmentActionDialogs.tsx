import { useRef, useState } from "react";
import type { MerchantOrderLineView, ShipmentResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { deliverShipment, dispatchShipment, packShipment } from "../api/orders-api";
import { validateOptionalHttpsUrl } from "../order-format";

function ShipmentContentsSummary({
  shipment,
  orderItemsById,
}: {
  readonly shipment: ShipmentResponse;
  readonly orderItemsById: ReadonlyMap<string, MerchantOrderLineView>;
}) {
  return (
    <ul className="space-y-2 rounded-[6px] border border-border bg-surface-subtle/50 p-3 text-xs">
      {(shipment.items ?? []).map((si) => {
        const line = si.orderItemId ? orderItemsById.get(si.orderItemId) : undefined;
        return (
          <li key={si.id ?? si.orderItemId} className="space-y-1">
            <div className="flex justify-between gap-2 text-ink">
              <span className="font-medium">
                {line?.title ?? "Order item"}{" "}
                <span className="font-mono text-ink-muted">({line?.sku ?? si.orderItemId})</span>
              </span>
              <span className="font-mono font-semibold tabular-nums">Qty {si.quantity ?? 0}</span>
            </div>
            {(line?.addons ?? []).map((addon, idx) => (
              <p key={addon.addonId ?? idx} className="pl-2 text-ink-muted">
                {addon.label ?? addon.addonCode}:{" "}
                <span className="font-mono text-ink">{addon.inputValue ?? "—"}</span>
                {addon.type === "OPTION_COMPONENT"
                  ? ` (${addon.componentUnitsPerItem ?? 1} component unit/item)`
                  : ""}
              </p>
            ))}
          </li>
        );
      })}
    </ul>
  );
}

export function PackShipmentDialog({
  shipment,
  orderItemsById,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly shipment: ShipmentResponse;
  readonly orderItemsById: ReadonlyMap<string, MerchantOrderLineView>;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const keyRef = useRef<string | null>(null);

  async function submit() {
    if (inFlight.current || uncertain || !shipment.id) return;
    if (!keyRef.current) {
      if (typeof crypto.randomUUID !== "function") {
        setError("Could not generate an idempotency key. Refresh and try again.");
        return;
      }
      keyRef.current = `ship-pack-${crypto.randomUUID()}`;
    }
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      await packShipment(apiClient, shipment.id, keyRef.current);
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        "Shipment marked PACKED. No physical stock was deducted and no invoice was issued.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (
        !isMerchantApiError(caught) ||
        caught.kind === "NETWORK" ||
        caught.kind === "ABORTED" ||
        caught.status >= 500
      ) {
        setUncertain(true);
        setError(
          "Packing outcome is uncertain. Refresh and inspect the shipment state before retrying.",
        );
        await onRefresh();
      } else {
        keyRef.current = null;
        setError(getMerchantErrorMessage(caught));
      }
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
      title="Pack shipment"
      description="Confirm parcel contents and customizations before marking this shipment PACKED."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            {uncertain ? "Close and review" : "Cancel"}
          </Button>
          <Button onClick={() => void submit()} loading={pending} disabled={uncertain}>
            Confirm packed
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="info" title="No stock deduction or invoice yet">
          Marking this shipment PACKED updates the order to PROCESSING and verifies allocation,
          without deducting physical inventory or issuing a tax invoice. Those happen atomically at
          dispatch.
        </Alert>
        {error ? (
          <Alert tone="danger" title="Packing failed">
            {error}
          </Alert>
        ) : null}
        <ShipmentContentsSummary shipment={shipment} orderItemsById={orderItemsById} />
      </div>
    </Dialog>
  );
}

export function ManualDispatchDialog({
  shipment,
  orderItemsById,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly shipment: ShipmentResponse;
  readonly orderItemsById: ReadonlyMap<string, MerchantOrderLineView>;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [carrier, setCarrier] = useState(shipment.carrier ?? "");
  const [trackingNumber, setTrackingNumber] = useState(shipment.trackingNumber ?? "");
  const [trackingUrl, setTrackingUrl] = useState(shipment.trackingUrl ?? "");
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const keyRef = useRef<string | null>(null);

  const urlError = validateOptionalHttpsUrl(trackingUrl);

  async function submit() {
    setSubmitted(true);
    if (inFlight.current || uncertain || urlError || !shipment.id) return;
    if (!keyRef.current) {
      if (typeof crypto.randomUUID !== "function") {
        setError("Could not generate an idempotency key. Refresh and try again.");
        return;
      }
      keyRef.current = `ship-dispatch-${crypto.randomUUID()}`;
    }
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const updated = await dispatchShipment(
        apiClient,
        shipment.id,
        {
          ...(carrier.trim() ? { carrier: carrier.trim() } : {}),
          ...(trackingNumber.trim() ? { trackingNumber: trackingNumber.trim() } : {}),
          ...(trackingUrl.trim() ? { trackingUrl: trackingUrl.trim() } : {}),
        },
        keyRef.current,
      );
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        updated.invoiceNumber
          ? `Shipment dispatched. Allocated stock deducted and invoice ${updated.invoiceNumber} issued.`
          : "Shipment dispatched. Allocated stock deducted and sequential invoice issued.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (
        !isMerchantApiError(caught) ||
        caught.kind === "NETWORK" ||
        caught.kind === "ABORTED" ||
        caught.status >= 500
      ) {
        setUncertain(true);
        setError(
          "Dispatch outcome is uncertain. Do not resubmit blindly — refresh and verify shipment state, invoices, and inventory ledger first.",
        );
        await onRefresh();
      } else {
        keyRef.current = null;
        setError(getMerchantErrorMessage(caught));
      }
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
      title="Dispatch shipment"
      description="Atomically deducts allocated SKU and component stock and issues a sequential dispatch invoice."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            {uncertain ? "Close and review" : "Cancel"}
          </Button>
          <Button onClick={() => void submit()} loading={pending} disabled={uncertain}>
            Confirm dispatch
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        {shipment.provider ? (
          <Alert tone="warning" title={`Linked to ${shipment.provider}`}>
            This shipment has an external shipping provider reference. Manual dispatch will not
            bypass provider reconciliation rules enforced by the backend.
          </Alert>
        ) : (
          <Alert tone="warning" title="Stock deduction & invoice issuance">
            Dispatching permanently deducts allocated base SKU and linked OPTION_COMPONENT stock and
            issues an immutable sequential ADR-009 invoice.
          </Alert>
        )}
        {error ? (
          <Alert tone="danger" title="Dispatch failed">
            {error}
          </Alert>
        ) : null}
        <ShipmentContentsSummary shipment={shipment} orderItemsById={orderItemsById} />
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field label="Carrier">
            <Input
              value={carrier}
              maxLength={80}
              disabled={pending || uncertain}
              onChange={(event) => {
                keyRef.current = null;
                setCarrier(event.target.value);
              }}
            />
          </Field>
          <Field label="Tracking / AWB">
            <Input
              value={trackingNumber}
              maxLength={100}
              disabled={pending || uncertain}
              onChange={(event) => {
                keyRef.current = null;
                setTrackingNumber(event.target.value);
              }}
            />
          </Field>
        </div>
        <Field
          label="Tracking URL"
          description="Optional https:// tracking link."
          error={submitted && urlError ? urlError : undefined}
        >
          <Input
            type="url"
            value={trackingUrl}
            disabled={pending || uncertain}
            placeholder="https://track.example.com/..."
            onChange={(event) => {
              keyRef.current = null;
              setTrackingUrl(event.target.value);
            }}
          />
        </Field>
      </div>
    </Dialog>
  );
}

export function DeliverShipmentDialog({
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
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);
  const keyRef = useRef<string | null>(null);

  async function submit() {
    if (inFlight.current || uncertain || !shipment.id) return;
    if (!keyRef.current) {
      if (typeof crypto.randomUUID !== "function") {
        setError("Could not generate an idempotency key. Refresh and try again.");
        return;
      }
      keyRef.current = `ship-deliver-${crypto.randomUUID()}`;
    }
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      await deliverShipment(apiClient, shipment.id, keyRef.current);
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        "Physical delivery confirmed. COD collection status (if applicable) remains unchanged.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (
        !isMerchantApiError(caught) ||
        caught.kind === "NETWORK" ||
        caught.kind === "ABORTED" ||
        caught.status >= 500
      ) {
        setUncertain(true);
        setError(
          "Delivery confirmation outcome is uncertain. Refresh and verify shipment state before retrying.",
        );
        await onRefresh();
      } else {
        keyRef.current = null;
        setError(getMerchantErrorMessage(caught));
      }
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
      title="Confirm physical delivery"
      description={`Mark shipment ${shipment.trackingNumber ?? shipment.carrier ?? ""} as DELIVERED.`}
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            {uncertain ? "Close and review" : "Cancel"}
          </Button>
          <Button onClick={() => void submit()} loading={pending} disabled={uncertain}>
            Confirm delivered
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <Alert tone="info" title="COD state remains independent">
          Confirming physical delivery does not mark cash-on-delivery orders as collected or
          reconciled. The commercial order transitions to COMPLETED once all shipments are
          delivered.
        </Alert>
        {error ? (
          <Alert tone="danger" title="Delivery confirmation failed">
            {error}
          </Alert>
        ) : null}
      </div>
    </Dialog>
  );
}
