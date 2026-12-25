import { useMemo, useRef, useState } from "react";
import type { MerchantOrderDetailResponse, ShipmentResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { createShipment } from "../api/orders-api";
import {
  computeCommittedQtyByOrderItem,
  computeEligibleToShipQty,
  validateOptionalHttpsUrl,
} from "../order-format";

export function CreateShipmentDialog({
  order,
  existingShipments,
  onClose,
  onSuccess,
  onRefresh,
}: {
  readonly order: MerchantOrderDetailResponse;
  readonly existingShipments: readonly ShipmentResponse[];
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
  readonly onRefresh: () => Promise<void>;
}) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const orderId = order.orderId ?? "";

  const committedByOrderItem = useMemo(
    () => computeCommittedQtyByOrderItem(existingShipments),
    [existingShipments],
  );

  const lines = useMemo(
    () =>
      (order.items ?? []).map((item) => ({
        item,
        eligible: computeEligibleToShipQty(item, committedByOrderItem),
        committed: item.itemId ? (committedByOrderItem.get(item.itemId) ?? 0) : 0,
      })),
    [order.items, committedByOrderItem],
  );

  const [quantities, setQuantities] = useState<Readonly<Record<string, string>>>(() => {
    const init: Record<string, string> = {};
    for (const line of lines) {
      if (line.item.itemId && line.eligible > 0) {
        init[line.item.itemId] = String(line.eligible);
      }
    }
    return init;
  });
  const [carrier, setCarrier] = useState("");
  const [trackingNumber, setTrackingNumber] = useState("");
  const [trackingUrl, setTrackingUrl] = useState("");
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly conflict?: boolean;
  } | null>(null);
  const inFlight = useRef(false);
  const idempotencyKeyRef = useRef<string | null>(null);

  const parsedItems = useMemo(() => {
    const items: { orderItemId: string; quantity: number }[] = [];
    const errors: Record<string, string> = {};
    for (const line of lines) {
      const id = line.item.itemId;
      if (!id || line.eligible <= 0) continue;
      const raw = (quantities[id] ?? "").trim();
      if (!raw || raw === "0") continue;
      if (!/^\d+$/.test(raw)) {
        errors[id] = "Enter a whole number.";
        continue;
      }
      const num = Number.parseInt(raw, 10);
      if (!Number.isSafeInteger(num) || num < 0 || num > line.eligible) {
        errors[id] = `Enter between 0 and ${line.eligible}.`;
        continue;
      }
      if (num > 0) {
        items.push({ orderItemId: id, quantity: num });
      }
    }
    return { items, errors };
  }, [lines, quantities]);

  const urlError = validateOptionalHttpsUrl(trackingUrl);
  const selectionError =
    parsedItems.items.length === 0 ? "Select at least 1 unit from an eligible line item." : null;
  const hasValidationErrors =
    Boolean(urlError) || Boolean(selectionError) || Object.keys(parsedItems.errors).length > 0;

  async function submit() {
    setSubmitted(true);
    if (inFlight.current || uncertain || hasValidationErrors || !orderId) return;
    if (!idempotencyKeyRef.current) {
      if (typeof crypto.randomUUID !== "function") {
        setError({
          title: "Unable to submit",
          detail: "Could not generate an idempotency key. Refresh the page and try again.",
        });
        return;
      }
      idempotencyKeyRef.current = `ship-create-${crypto.randomUUID()}`;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const created = await createShipment(
        apiClient,
        orderId,
        {
          items: parsedItems.items,
          ...(carrier.trim() ? { carrier: carrier.trim() } : {}),
          ...(trackingNumber.trim() ? { trackingNumber: trackingNumber.trim() } : {}),
          ...(trackingUrl.trim() ? { trackingUrl: trackingUrl.trim() } : {}),
        },
        idempotencyKeyRef.current,
      );
      if (!isScopeCurrent(scope)) return;
      await onRefresh();
      if (!isScopeCurrent(scope)) return;
      onSuccess(
        `Shipment created (${created.state ?? "DRAFT"}). Packing and dispatch remain separate steps.`,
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
        setError({
          title: "Shipment creation outcome is uncertain",
          detail:
            "The response could not be confirmed. Do not resubmit until you review the refreshed shipments list to avoid creating duplicate shipments.",
        });
        await onRefresh();
      } else if (caught.status === 409) {
        idempotencyKeyRef.current = null;
        setError({
          title: "Shipment quantities conflict with current order state",
          detail: `${getMerchantErrorMessage(caught)} Refresh the order before adjusting quantities.`,
          conflict: true,
        });
        await onRefresh();
      } else {
        idempotencyKeyRef.current = null;
        setError({
          title: "Could not create shipment",
          detail: getMerchantErrorMessage(caught),
        });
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
      title="Create shipment"
      description={`Create a full or partial DRAFT shipment for ${order.orderNumber ?? "this order"}. Creating a shipment does not deduct physical stock or issue an invoice.`}
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            {uncertain ? "Close and review shipments" : "Cancel"}
          </Button>
          <Button onClick={() => void submit()} loading={pending} disabled={uncertain}>
            Create shipment
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        {error ? (
          <Alert tone={error.conflict ? "warning" : "danger"} title={error.title}>
            {error.detail}
          </Alert>
        ) : null}

        <div className="space-y-3">
          <h3 className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
            Shipment line quantities
          </h3>
          {lines.map(({ item, eligible, committed }) => {
            const id = item.itemId ?? "";
            return (
              <div
                key={id || item.sku}
                className="flex flex-col gap-2 rounded-[6px] border border-border p-3 sm:flex-row sm:items-center sm:justify-between"
              >
                <div className="min-w-0 space-y-0.5 text-sm">
                  <p className="font-medium text-ink">{item.title ?? "Order item"}</p>
                  <p className="text-xs text-ink-muted">
                    <span className="font-mono">{item.sku ?? "—"}</span>
                    {" · "}Ordered {item.orderedQty ?? 0} · Committed in shipments {committed} ·{" "}
                    <span className="whitespace-nowrap">
                      Eligible <strong className="text-ink">{eligible}</strong>
                    </span>
                  </p>
                  {submitted && id && parsedItems.errors[id] ? (
                    <p className="text-xs text-danger">{parsedItems.errors[id]}</p>
                  ) : null}
                </div>
                {eligible > 0 && id ? (
                  <div className="w-full shrink-0 sm:w-28">
                    <Input
                      aria-label={`Quantity to ship for ${item.sku ?? item.title ?? "item"}`}
                      inputMode="numeric"
                      value={quantities[id] ?? "0"}
                      disabled={pending || uncertain}
                      onChange={(event) => {
                        const val = event.target.value;
                        idempotencyKeyRef.current = null;
                        setQuantities((prev) => ({ ...prev, [id]: val }));
                      }}
                    />
                  </div>
                ) : (
                  <span className="text-xs text-ink-muted shrink-0">Fully allocated</span>
                )}
              </div>
            );
          })}
          {submitted && selectionError ? (
            <p className="text-xs text-danger">{selectionError}</p>
          ) : null}
        </div>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field label="Carrier (optional)" description="Defaults to MANUAL when omitted.">
            <Input
              value={carrier}
              maxLength={80}
              disabled={pending || uncertain}
              placeholder="e.g. Delhivery, Blue Dart"
              onChange={(event) => {
                idempotencyKeyRef.current = null;
                setCarrier(event.target.value);
              }}
            />
          </Field>
          <Field label="Tracking / AWB (optional)">
            <Input
              value={trackingNumber}
              maxLength={100}
              disabled={pending || uncertain}
              placeholder="e.g. AWB-123456"
              onChange={(event) => {
                idempotencyKeyRef.current = null;
                setTrackingNumber(event.target.value);
              }}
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
            disabled={pending || uncertain}
            placeholder="https://track.example.com/..."
            onChange={(event) => {
              idempotencyKeyRef.current = null;
              setTrackingUrl(event.target.value);
            }}
          />
        </Field>
      </div>
    </Dialog>
  );
}
