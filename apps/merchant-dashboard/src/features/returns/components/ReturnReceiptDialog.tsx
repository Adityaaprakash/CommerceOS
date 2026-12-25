import * as React from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { MerchantOrderLineView, ReturnLineView, ReturnResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listStockLocations, receiveReturnItem } from "../api/returns-api";
import { getRemainingToReceiveQty } from "../returns-format";

export interface ReturnReceiptDialogProps {
  readonly open: boolean;
  readonly returnRequest: ReturnResponse | null;
  readonly orderLinesById: ReadonlyMap<string, MerchantOrderLineView>;
  readonly tenantId: string;
  readonly onClose: () => void;
  readonly onCompleted: (updated: ReturnResponse) => void;
}

export function ReturnReceiptDialog(props: ReturnReceiptDialogProps) {
  if (!props.open || !props.returnRequest) return null;
  return (
    <ReturnReceiptDialogBody
      key={props.returnRequest.id ?? "receive"}
      {...props}
      returnRequest={props.returnRequest}
    />
  );
}

function ReturnReceiptDialogBody({
  open,
  returnRequest,
  orderLinesById,
  tenantId,
  onClose,
  onCompleted,
}: ReturnReceiptDialogProps & { readonly returnRequest: ReturnResponse }) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const receivableItems = React.useMemo(
    () =>
      (returnRequest.items ?? []).filter((item) => item.id && getRemainingToReceiveQty(item) > 0),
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
    () => receivableItems[0]?.id ?? "",
  );
  const [selectedLocationId, setSelectedLocationId] = React.useState<string>("");
  const effectiveLocationId =
    selectedLocationId || (activeLocations.length === 1 ? (activeLocations[0]?.id ?? "") : "");

  const currentItem: ReturnLineView | undefined =
    receivableItems.find((item) => item.id === selectedItemId) ?? receivableItems[0];
  const maxQty = currentItem ? getRemainingToReceiveQty(currentItem) : 0;

  const [quantity, setQuantity] = React.useState<number>(() => (maxQty > 0 ? maxQty : 1));
  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);
  const [uncertain, setUncertain] = React.useState(false);
  const opKeyRef = React.useRef<string | null>(null);

  const mutation = useMutation({
    mutationFn: async (input: {
      readonly returnItemId: string;
      readonly stockLocationId: string;
      readonly qty: number;
    }) => {
      if (!returnRequest.id) throw new Error("Missing return request identifier.");
      if (!opKeyRef.current) {
        if (typeof crypto.randomUUID !== "function") {
          throw new Error("Could not generate operation key. Refresh and try again.");
        }
        opKeyRef.current = `merch-ret-recv-${crypto.randomUUID()}`;
      }
      const scope = captureRequestScope();
      const release = beginPendingMutation(tenantId);
      try {
        const updated = await receiveReturnItem(apiClient, returnRequest.id, {
          returnItemId: input.returnItemId,
          stockLocationId: input.stockLocationId,
          quantity: input.qty,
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
      setValidationError("No remaining approved units await physical receipt.");
      return;
    }
    if (!effectiveLocationId) {
      setValidationError("Select an active stock receiving location.");
      return;
    }
    if (!Number.isInteger(quantity) || quantity < 1 || quantity > maxQty) {
      setValidationError(`Receipt quantity must be an integer between 1 and ${maxQty}.`);
      return;
    }

    mutation.mutate({
      returnItemId: currentItem.id,
      stockLocationId: effectiveLocationId,
      qty: quantity,
    });
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title="Record physical return receipt"
      description="Receiving logs physical parcel arrival into intake only — inventory does NOT become sellable until inspection passes."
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
                onClose();
              }}
            >
              Refresh return state
            </Button>
          ) : (
            <Button
              type="submit"
              form="return-receipt-form"
              variant="primary"
              size="md"
              loading={mutation.isPending}
              disabled={receivableItems.length === 0 || locationsQuery.isLoading}
            >
              Confirm receipt
            </Button>
          )}
        </>
      }
    >
      <form id="return-receipt-form" onSubmit={handleSubmit} className="space-y-4">
        {uncertain ? (
          <Alert tone="warning" title="Uncertain receipt outcome">
            Connection timed out before server confirmation. Refresh return details before retrying
            so duplicate receipt operations are prevented.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Receipt rejected">
            {submitError}
          </Alert>
        ) : null}

        {validationError ? (
          <Alert tone="danger" title="Invalid receipt input">
            {validationError}
          </Alert>
        ) : null}

        {locationsQuery.isError ? (
          <Alert tone="danger" title="Could not load stock locations">
            {getMerchantErrorMessage(locationsQuery.error)}
          </Alert>
        ) : null}

        <Alert tone="info" title="Intake boundary">
          Physical receipt confirms courier intake and keeps sellable on-hand stock unchanged until
          inspection & disposition completes.
        </Alert>

        <Field id="receipt-return-item" label="Return item" required>
          <Select
            aria-label="Return item"
            value={currentItem?.id ?? ""}
            onChange={(event) => {
              const nextId = event.target.value;
              setSelectedItemId(nextId);
              const next = receivableItems.find((item) => item.id === nextId);
              setQuantity(next ? getRemainingToReceiveQty(next) : 1);
              setValidationError(null);
            }}
          >
            {receivableItems.map((item) => {
              const orderLine = item.orderItemId ? orderLinesById.get(item.orderItemId) : undefined;
              return (
                <option key={item.id} value={item.id}>
                  {orderLine?.title ?? item.orderItemId ?? item.id} ({orderLine?.sku ?? "SKU"} ·{" "}
                  {getRemainingToReceiveQty(item)} awaiting receipt)
                </option>
              );
            })}
          </Select>
        </Field>

        <Field
          id="receipt-stock-location"
          label="Receiving stock location"
          description="Only active workspace stock locations are eligible for intake."
          required
        >
          <Select
            aria-label="Receiving stock location"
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

        <Field
          id="receipt-quantity"
          label="Received quantity"
          description={`Approved remaining to receive: ${maxQty}`}
          required
        >
          <Input
            type="number"
            aria-label="Received quantity"
            min={1}
            max={maxQty || 1}
            step={1}
            value={String(quantity)}
            onChange={(event) => {
              const parsed = Number.parseInt(event.target.value || "0", 10);
              setQuantity(Number.isNaN(parsed) ? 0 : parsed);
              if (validationError) setValidationError(null);
            }}
          />
        </Field>
      </form>
    </Dialog>
  );
}
