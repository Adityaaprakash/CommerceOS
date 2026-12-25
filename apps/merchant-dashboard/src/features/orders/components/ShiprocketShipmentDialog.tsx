import { useRef, useState } from "react";
import type {
  CourierOption,
  ShipmentResponse,
  ShiprocketServiceabilityResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  assignShiprocketAwb,
  checkShiprocketServiceability,
  createShiprocketShipment,
  scheduleShiprocketPickup,
} from "../api/orders-api";

function parsePositiveDecimal(
  raw: string,
  label: string,
): { ok: true; value?: number } | { ok: false; error: string } {
  const trimmed = raw.trim();
  if (!trimmed) return { ok: true, value: undefined };
  if (!/^\d+(\.\d{1,2})?$/.test(trimmed)) {
    return { ok: false, error: `${label} must be a positive number (up to 2 decimals).` };
  }
  const num = Number(trimmed);
  if (!Number.isFinite(num) || num < 0.5 || num > 500) {
    return { ok: false, error: `${label} must be between 0.5 and 500 cm.` };
  }
  return { ok: true, value: num };
}

export function ShiprocketShipmentDialog({
  shipment,
  isTestOrder,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly shipment: ShipmentResponse;
  readonly isTestOrder: boolean;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const shipmentId = shipment.id ?? "";

  const [mode, setMode] = useState<"TEST" | "LIVE">(isTestOrder ? "TEST" : "LIVE");
  const [lengthCm, setLengthCm] = useState("");
  const [breadthCm, setBreadthCm] = useState("");
  const [heightCm, setHeightCm] = useState("");
  const [comment, setComment] = useState("");
  const [serviceability, setServiceability] = useState<ShiprocketServiceabilityResponse | null>(
    null,
  );
  const [selectedCourierId, setSelectedCourierId] = useState<string>("");
  const [checking, setChecking] = useState(false);
  const [pending, setPending] = useState(false);
  const [ambiguous, setAmbiguous] = useState(false);
  const [submitted, setSubmitted] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly tone: "warning" | "danger";
  } | null>(null);
  const inFlight = useRef(false);
  const createKeyRef = useRef<string | null>(null);

  const hasExternalShipment = Boolean(shipment.providerShipmentId);
  const hasAwb = Boolean(shipment.trackingNumber);
  const hasPickup = Boolean(shipment.pickupScheduledAt || shipment.pickupTokenNumber);

  async function handleCheckServiceability() {
    if (checking || !shipmentId) return;
    const scope = captureRequestScope();
    setChecking(true);
    setError(null);
    try {
      const result = await checkShiprocketServiceability(apiClient, shipmentId, mode);
      if (!isScopeCurrent(scope)) return;
      setServiceability(result);
      const firstId = result.couriers?.[0]?.courierCompanyId;
      if (firstId !== undefined && !selectedCourierId) {
        setSelectedCourierId(String(firstId));
      }
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setServiceability(null);
      setError({
        title: "Courier serviceability unavailable",
        detail: getMerchantErrorMessage(caught),
        tone: isMerchantApiError(caught) && caught.status === 404 ? "warning" : "danger",
      });
    } finally {
      if (isScopeCurrent(scope)) setChecking(false);
    }
  }

  async function handleCreateExternal(isReconcile = false) {
    setSubmitted(true);
    if (inFlight.current || !shipmentId) return;
    const lParsed = parsePositiveDecimal(lengthCm, "Length");
    const bParsed = parsePositiveDecimal(breadthCm, "Breadth");
    const hParsed = parsePositiveDecimal(heightCm, "Height");
    if (!isReconcile && (!lParsed.ok || !bParsed.ok || !hParsed.ok)) {
      setError({
        title: "Invalid parcel dimensions",
        detail:
          (!lParsed.ok && lParsed.error) ||
          (!bParsed.ok && bParsed.error) ||
          (!hParsed.ok ? hParsed.error : ""),
        tone: "danger",
      });
      return;
    }

    if (!createKeyRef.current) {
      createKeyRef.current =
        typeof crypto.randomUUID === "function"
          ? `sr-create-${crypto.randomUUID()}`
          : `sr-create-${Date.now()}`;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const res = await createShiprocketShipment(
        apiClient,
        shipmentId,
        {
          mode,
          ...(lParsed.ok && lParsed.value !== undefined ? { lengthCm: lParsed.value } : {}),
          ...(bParsed.ok && bParsed.value !== undefined ? { breadthCm: bParsed.value } : {}),
          ...(hParsed.ok && hParsed.value !== undefined ? { heightCm: hParsed.value } : {}),
          ...(comment.trim() ? { comment: comment.trim() } : {}),
        },
        createKeyRef.current,
      );
      if (!isScopeCurrent(scope)) return;
      setAmbiguous(false);
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        res.providerShipmentId
          ? `Shiprocket shipment registered (ID: ${res.providerShipmentId}). Stock deduction and invoicing remain deferred until dispatch.`
          : "Shiprocket shipment operation completed. Review refreshed shipment details.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      const isAmbiguous =
        !isMerchantApiError(caught) ||
        caught.kind === "NETWORK" ||
        caught.kind === "ABORTED" ||
        caught.status >= 500 ||
        caught.code === "SHIPPING_OUTCOME_UNRESOLVED" ||
        caught.code === "SHIPPING_TIMEOUT_AMBIGUOUS";
      if (isAmbiguous) {
        setAmbiguous(true);
        setError({
          title: "Provider outcome ambiguous — do not switch to manual fallback",
          detail:
            "The external Shiprocket shipment outcome could not be confirmed. Manual fallback and blind duplicate creation are unsafe while the operation lease is unresolved. Refresh or use Reconcile provider status to query the channel order ID safely.",
          tone: "warning",
        });
      } else {
        createKeyRef.current = null;
        setError({
          title: "Shiprocket shipment registration failed",
          detail: getMerchantErrorMessage(caught),
          tone: "danger",
        });
      }
      await onRefresh();
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  async function handleAssignAwb() {
    if (inFlight.current || !shipmentId) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const courierIdNum = selectedCourierId ? Number.parseInt(selectedCourierId, 10) : undefined;
      const res = await assignShiprocketAwb(
        apiClient,
        shipmentId,
        courierIdNum && Number.isSafeInteger(courierIdNum) && courierIdNum > 0
          ? { courierCompanyId: courierIdNum }
          : undefined,
      );
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        res.trackingNumber
          ? `AWB ${res.trackingNumber} assigned (${res.carrier ?? "courier"}). Stock deduction and invoicing remain deferred until dispatch.`
          : "Courier AWB assignment requested.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setError({
        title: "AWB assignment failed",
        detail: getMerchantErrorMessage(caught),
        tone: "danger",
      });
      await onRefresh();
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  async function handleSchedulePickup() {
    if (inFlight.current || !shipmentId) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const res = await scheduleShiprocketPickup(apiClient, shipmentId);
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        res.pickupTokenNumber
          ? `Courier pickup scheduled (token ${res.pickupTokenNumber}).`
          : "Courier pickup scheduled.",
      );
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setError({
        title: "Pickup scheduling failed",
        detail: getMerchantErrorMessage(caught),
        tone: "danger",
      });
      await onRefresh();
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  const couriers: readonly CourierOption[] = serviceability?.couriers ?? [];

  return (
    <Dialog
      open
      onClose={() => {
        if (!pending && !checking) onClose();
      }}
      title="Shiprocket shipping actions"
      description="All courier operations run securely through the backend with leased remote I/O. Stock deduction and invoicing stay deferred until dispatch."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending || checking}>
            Close
          </Button>
          {!hasExternalShipment && ambiguous ? (
            <Button onClick={() => void handleCreateExternal(true)} loading={pending}>
              Reconcile provider status
            </Button>
          ) : !hasExternalShipment ? (
            <Button onClick={() => void handleCreateExternal(false)} loading={pending}>
              Create in Shiprocket
            </Button>
          ) : !hasAwb ? (
            <Button onClick={() => void handleAssignAwb()} loading={pending}>
              Assign AWB
            </Button>
          ) : !hasPickup ? (
            <Button onClick={() => void handleSchedulePickup()} loading={pending}>
              Schedule pickup
            </Button>
          ) : null}
        </>
      }
    >
      <div className="space-y-4">
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <Badge tone="neutral">State: {shipment.state ?? "DRAFT"}</Badge>
          <Badge tone={hasExternalShipment ? "info" : "neutral"}>
            {hasExternalShipment
              ? `Provider ID: ${shipment.providerShipmentId}`
              : "Not yet registered with Shiprocket"}
          </Badge>
          {hasAwb ? <Badge tone="success">AWB: {shipment.trackingNumber}</Badge> : null}
          {hasPickup ? <Badge tone="success">Pickup scheduled</Badge> : null}
        </div>

        {error ? (
          <Alert tone={error.tone} title={error.title}>
            {error.detail}
          </Alert>
        ) : null}

        <div className="rounded-[6px] border border-border bg-surface-subtle/50 p-3 space-y-3">
          <div className="flex flex-wrap items-end justify-between gap-2">
            <div className="w-36">
              <label htmlFor="sr-mode" className="mb-1 block text-xs font-medium text-ink-muted">
                Provider mode
              </label>
              <Select
                id="sr-mode"
                value={mode}
                disabled={pending || checking || hasExternalShipment}
                onChange={(event) => setMode(event.target.value as "TEST" | "LIVE")}
              >
                <option value="TEST">TEST</option>
                <option value="LIVE">LIVE</option>
              </Select>
            </div>
            <Button
              type="button"
              variant="outline"
              size="sm"
              loading={checking}
              disabled={pending}
              onClick={() => void handleCheckServiceability()}
            >
              Check courier serviceability
            </Button>
          </div>

          {serviceability ? (
            <div className="space-y-2 text-xs">
              <p className="text-ink-muted">
                Origin <span className="font-mono text-ink">{serviceability.pickupPostcode}</span> →
                Delivery{" "}
                <span className="font-mono text-ink">{serviceability.deliveryPostcode}</span> ·{" "}
                {serviceability.weightKg ?? "—"} kg · {serviceability.cod ? "COD" : "Prepaid"}
              </p>
              {couriers.length === 0 ? (
                <p className="text-ink-muted">No couriers returned for this lane.</p>
              ) : (
                <ul className="max-h-40 space-y-1.5 overflow-y-auto">
                  {couriers.map((c) => {
                    const idStr = String(c.courierCompanyId ?? "");
                    const selected = selectedCourierId === idStr;
                    return (
                      <li key={idStr}>
                        <label className="flex cursor-pointer items-center justify-between gap-2 rounded-[4px] border border-border bg-surface px-2.5 py-2">
                          <span className="flex items-center gap-2 min-w-0">
                            <input
                              type="radio"
                              name="shiprocket-courier"
                              value={idStr}
                              checked={selected}
                              onChange={() => setSelectedCourierId(idStr)}
                            />
                            <span className="truncate font-medium text-ink">
                              {c.courierName ?? `Courier ${idStr}`}
                            </span>
                            {c.estimatedDeliveryDays ? (
                              <span className="text-ink-muted shrink-0">
                                ({c.estimatedDeliveryDays}d)
                              </span>
                            ) : null}
                          </span>
                          <span className="font-mono tabular-nums text-ink shrink-0">
                            ₹{c.freightChargeInr ?? 0}
                            {serviceability.cod && c.codChargesInr
                              ? ` + ₹${c.codChargesInr} COD`
                              : ""}
                          </span>
                        </label>
                      </li>
                    );
                  })}
                </ul>
              )}
            </div>
          ) : null}
        </div>

        {!hasExternalShipment && !ambiguous ? (
          <div className="space-y-3">
            <p className="text-xs font-medium text-ink-muted">
              Optional parcel box overrides (defaults derive from variant logistics)
            </p>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <Field
                label="Length (cm)"
                error={
                  submitted && !parsePositiveDecimal(lengthCm, "Length").ok
                    ? (parsePositiveDecimal(lengthCm, "Length") as { error: string }).error
                    : undefined
                }
              >
                <Input
                  inputMode="decimal"
                  value={lengthCm}
                  disabled={pending}
                  onChange={(e) => setLengthCm(e.target.value)}
                />
              </Field>
              <Field
                label="Breadth (cm)"
                error={
                  submitted && !parsePositiveDecimal(breadthCm, "Breadth").ok
                    ? (parsePositiveDecimal(breadthCm, "Breadth") as { error: string }).error
                    : undefined
                }
              >
                <Input
                  inputMode="decimal"
                  value={breadthCm}
                  disabled={pending}
                  onChange={(e) => setBreadthCm(e.target.value)}
                />
              </Field>
              <Field
                label="Height (cm)"
                error={
                  submitted && !parsePositiveDecimal(heightCm, "Height").ok
                    ? (parsePositiveDecimal(heightCm, "Height") as { error: string }).error
                    : undefined
                }
              >
                <Input
                  inputMode="decimal"
                  value={heightCm}
                  disabled={pending}
                  onChange={(e) => setHeightCm(e.target.value)}
                />
              </Field>
            </div>
            <Field label="Comment (optional)">
              <Input
                value={comment}
                maxLength={120}
                disabled={pending}
                placeholder="Fragile / handling note"
                onChange={(e) => setComment(e.target.value)}
              />
            </Field>
          </div>
        ) : null}

        {hasExternalShipment && hasAwb && hasPickup ? (
          <Alert tone="success" title="Courier booking complete">
            Provider shipment, AWB, and pickup are booked. Proceed to Dispatch shipment to deduct
            allocated inventory and issue the sequential invoice.
          </Alert>
        ) : null}
      </div>
    </Dialog>
  );
}
