import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { MerchantOrderLineView, ReturnLineView, ReturnResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input, Select, Textarea } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { inspectReturnItem, listStockLocations } from "../api/returns-api";
import {
  getRemainingToInspectQty,
  RETURN_REASON_MAX_LENGTH,
  validateInspectionDisposition,
} from "../returns-format";

export interface ReturnInspectionDialogProps {
  readonly open: boolean;
  readonly returnRequest: ReturnResponse | null;
  readonly orderLinesById: ReadonlyMap<string, MerchantOrderLineView>;
  readonly tenantId: string;
  readonly onClose: () => void;
  readonly onCompleted: (updated: ReturnResponse) => void;
}

export function ReturnInspectionDialog(props: ReturnInspectionDialogProps) {
  if (!props.open || !props.returnRequest) return null;
  return (
    <ReturnInspectionDialogBody
      key={props.returnRequest.id ?? "inspect"}
      {...props}
      returnRequest={props.returnRequest}
    />
  );
}

function isLineCustomized(orderLine: MerchantOrderLineView | undefined): boolean {
  return Boolean(orderLine && (orderLine.addons?.length ?? 0) > 0);
}

function ReturnInspectionDialogBody({
  open,
  returnRequest,
  orderLinesById,
  tenantId,
  onClose,
  onCompleted,
}: ReturnInspectionDialogProps & { readonly returnRequest: ReturnResponse }) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const inspectableItems = React.useMemo(
    () =>
      (returnRequest.items ?? []).filter((item) => item.id && getRemainingToInspectQty(item) > 0),
    [returnRequest.items],
  );

  const locationsQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).stockLocations(),
    queryFn: ({ signal }) => listStockLocations(apiClient, true, signal),
    enabled: open && Boolean(tenantId),
    retry: false,
  });

  const activeLocations = locationsQuery.data ?? [];

  const [selectedItemId, setSelectedItemId] = React.useState<string>(
    () => inspectableItems[0]?.id ?? "",
  );
  const [selectedLocationId, setSelectedLocationId] = React.useState<string>("");
  const effectiveLocationId =
    selectedLocationId || (activeLocations.length === 1 ? (activeLocations[0]?.id ?? "") : "");

  const currentItem: ReturnLineView | undefined =
    inspectableItems.find((item) => item.id === selectedItemId) ?? inspectableItems[0];
  const currentOrderLine = currentItem?.orderItemId
    ? orderLinesById.get(currentItem.orderItemId)
    : undefined;
  const maxQty = currentItem ? getRemainingToInspectQty(currentItem) : 0;
  const customized = isLineCustomized(currentOrderLine);

  const [restockQty, setRestockQty] = React.useState<number>(() =>
    customized ? 0 : Math.max(0, maxQty),
  );
  const [quarantineQty, setQuarantineQty] = React.useState<number>(() =>
    customized ? Math.max(0, maxQty) : 0,
  );
  const [reason, setReason] = React.useState("");
  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);
  const [uncertain, setUncertain] = React.useState(false);
  const opKeyRef = React.useRef<string | null>(null);

  const mutation = useMutation({
    mutationFn: async (input: {
      readonly returnItemId: string;
      readonly stockLocationId: string;
      readonly restockQuantity: number;
      readonly quarantineQuantity: number;
      readonly reason: string;
    }) => {
      if (!returnRequest.id) throw new Error("Missing return request identifier.");
      if (!opKeyRef.current) {
        if (typeof crypto.randomUUID !== "function") {
          throw new Error("Could not generate operation key. Refresh and try again.");
        }
        opKeyRef.current = `merch-ret-insp-${crypto.randomUUID()}`;
      }
      const scope = captureRequestScope();
      const release = beginPendingMutation(tenantId);
      try {
        const updated = await inspectReturnItem(apiClient, returnRequest.id, {
          returnItemId: input.returnItemId,
          stockLocationId: input.stockLocationId,
          restockQuantity: input.restockQuantity,
          quarantineQuantity: input.quarantineQuantity,
          reason: input.reason,
          operationKey: opKeyRef.current,
        });
        return { updated, scope };
      } finally {
        release();
      }
    },
    onSuccess: async ({ updated, scope }) => {
      if (!isScopeCurrent(scope)) return;
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).returns() }),
        returnRequest.id
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).returnDetail(returnRequest.id),
            })
          : Promise.resolve(),
        returnRequest.orderId
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).orderReturns(returnRequest.orderId),
            })
          : Promise.resolve(),
        returnRequest.orderId
          ? queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).orderDetail(returnRequest.orderId),
            })
          : Promise.resolve(),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).inventory() }),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).exchanges() }),
      ]);
      onCompleted(updated);
      onClose();
    },
    onError: (err) => {
      if (isMerchantApiError(err) && (err.kind === "NETWORK" || err.status >= 500)) {
        setUncertain(true);
      } else {
        opKeyRef.current = null;
      }
      setSubmitError(getMerchantErrorMessage(err));
    },
  });

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (uncertain || mutation.isPending) return;
    setValidationError(null);
    setSubmitError(null);

    if (!currentItem?.id) {
      setValidationError("No remaining received units await inspection.");
      return;
    }
    if (!effectiveLocationId) {
      setValidationError("Select an active stock location for inventory disposition.");
      return;
    }

    const effectiveRestock = customized ? 0 : restockQty;
    const checked = validateInspectionDisposition({
      maxQty,
      restockQty: effectiveRestock,
      quarantineQty,
      isCustomized: customized,
      reason,
    });
    if (!checked.ok) {
      setValidationError(checked.message);
      return;
    }

    mutation.mutate({
      returnItemId: currentItem.id,
      stockLocationId: effectiveLocationId,
      restockQuantity: effectiveRestock,
      quarantineQuantity: quarantineQty,
      reason: checked.reason,
    });
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title="Inspect return & record inventory disposition"
      description="Records exactly one atomic ledger movement per disposition. Restockable units return to sellable stock; quarantined units remain unsellable."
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
                if (!returnRequest.id) return;
                void queryClient.invalidateQueries({
                  queryKey: merchantQueryKeys.tenant(tenantId).returnDetail(returnRequest.id),
                });
                void queryClient.invalidateQueries({
                  queryKey: merchantQueryKeys.tenant(tenantId).inventory(),
                });
                onClose();
              }}
            >
              Refresh return & stock
            </Button>
          ) : (
            <Button
              type="submit"
              form="return-inspection-form"
              variant="primary"
              size="md"
              loading={mutation.isPending}
              disabled={inspectableItems.length === 0 || locationsQuery.isLoading}
            >
              Confirm disposition
            </Button>
          )}
        </>
      }
    >
      <form id="return-inspection-form" onSubmit={handleSubmit} className="space-y-4">
        {uncertain ? (
          <Alert tone="warning" title="Uncertain inspection outcome">
            Connection timed out before confirmation. Refresh return and inventory balances before
            retrying so stock movements are never duplicated.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Inspection rejected">
            {submitError}
          </Alert>
        ) : null}

        {validationError ? (
          <Alert tone="danger" title="Invalid disposition input">
            {validationError}
          </Alert>
        ) : null}

        {customized ? (
          <Alert tone="warning" title="Customized item — quarantine disposition only">
            This line contains saved customization add-ons. Sellable restock is locked to 0;
            inspected units must be moved into quarantine.
          </Alert>
        ) : null}

        <Field id="inspect-return-item" label="Return item" required>
          <Select
            aria-label="Return item"
            value={currentItem?.id ?? ""}
            onChange={(event) => {
              const nextId = event.target.value;
              setSelectedItemId(nextId);
              const next = inspectableItems.find((item) => item.id === nextId);
              const nextLine = next?.orderItemId ? orderLinesById.get(next.orderItemId) : undefined;
              const nextMax = next ? getRemainingToInspectQty(next) : 0;
              if (isLineCustomized(nextLine)) {
                setRestockQty(0);
                setQuarantineQty(nextMax);
              } else {
                setRestockQty(nextMax);
                setQuarantineQty(0);
              }
              setValidationError(null);
            }}
          >
            {inspectableItems.map((item) => {
              const orderLine = item.orderItemId ? orderLinesById.get(item.orderItemId) : undefined;
              return (
                <option key={item.id} value={item.id}>
                  {orderLine?.title ?? item.orderItemId ?? item.id} ({orderLine?.sku ?? "SKU"} ·{" "}
                  {getRemainingToInspectQty(item)} awaiting inspection)
                </option>
              );
            })}
          </Select>
        </Field>

        <Field id="inspect-stock-location" label="Stock location" required>
          <Select
            aria-label="Stock location"
            value={effectiveLocationId}
            onChange={(event) => {
              setSelectedLocationId(event.target.value);
              setValidationError(null);
            }}
            disabled={locationsQuery.isLoading || activeLocations.length === 0}
          >
            {activeLocations.length === 0 ? (
              <option value="">No active locations configured</option>
            ) : (
              <>
                {activeLocations.length > 1 ? <option value="">Select location…</option> : null}
                {activeLocations.map((loc) => (
                  <option key={loc.id} value={loc.id}>
                    {loc.name} ({loc.code ?? loc.city ?? "Origin"})
                  </option>
                ))}
              </>
            )}
          </Select>
        </Field>

        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <Field
            id="inspect-restock-qty"
            label="Restockable quantity"
            description={
              customized ? "Locked to 0 for customized items." : `Sellable stock (max ${maxQty}).`
            }
            required
          >
            <Input
              type="number"
              aria-label="Restockable quantity"
              min={0}
              max={customized ? 0 : maxQty}
              step={1}
              value={String(customized ? 0 : restockQty)}
              disabled={customized}
              readOnly={customized}
              onChange={(event) => {
                const parsed = Number.parseInt(event.target.value || "0", 10);
                setRestockQty(Number.isNaN(parsed) ? 0 : parsed);
                if (validationError) setValidationError(null);
              }}
            />
          </Field>

          <Field
            id="inspect-quarantine-qty"
            label="Quarantine quantity"
            description={`Unsellable quarantine ledger (max ${maxQty}).`}
            required
          >
            <Input
              type="number"
              aria-label="Quarantine quantity"
              min={0}
              max={maxQty || 1}
              step={1}
              value={String(quarantineQty)}
              onChange={(event) => {
                const parsed = Number.parseInt(event.target.value || "0", 10);
                setQuarantineQty(Number.isNaN(parsed) ? 0 : parsed);
                if (validationError) setValidationError(null);
              }}
            />
          </Field>
        </div>

        <Field
          id="inspect-reason"
          label="Inspection disposition note"
          description="Required for immutable stock movement and audit trails (1–500 characters)."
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
            placeholder="Record garment condition, defect confirmation, or packaging integrity…"
          />
        </Field>
      </form>
    </Dialog>
  );
}
