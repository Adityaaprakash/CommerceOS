import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { adjustInventory, getInventoryItem } from "../api/inventory-api";
import {
  parseAdjustmentDelta,
  validateAdjustmentNote,
  type AdjustmentReason,
} from "../validation/inventory-adjustment-validation";

export function StockAdjustmentDialog({
  inventoryId,
  onClose,
  onSuccess,
}: {
  readonly inventoryId: string;
  readonly onClose: () => void;
  readonly onSuccess: (message: string) => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const {
    activeTenantId,
    activeWorkspace,
    status,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const evaluator = createPermissionEvaluator(activeWorkspace, status === "ready");
  const canManage = evaluator.hasPermission("INVENTORY_MANAGE");
  const canDamage = evaluator.hasPermission("INVENTORY_FULFILMENT_ADJUST");
  const queryClient = useQueryClient();
  const itemQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).inventoryDetail(inventoryId),
    queryFn: ({ signal }) => getInventoryItem(apiClient, inventoryId, signal),
    enabled: Boolean(tenantId && inventoryId),
    refetchOnMount: "always",
  });
  const [reason, setReason] = useState<AdjustmentReason | "">("");
  const [quantity, setQuantity] = useState("");
  const [note, setNote] = useState("");
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly conflict?: boolean;
  } | null>(null);
  const inFlight = useRef(false);
  const item = itemQuery.data;
  const parsed = parseAdjustmentDelta(quantity, reason);
  const noteError = validateAdjustmentNote(note);
  const reasonAllowed =
    (reason === "DAMAGE_WRITE_OFF" && canDamage) ||
    ((reason === "RESTOCK" || reason === "COUNT_CORRECTION") && canManage);
  const preview = parsed.ok && item?.onHand !== undefined ? item.onHand + parsed.value : null;
  const previewOverflow = preview !== null && (preview > 2147483647 || preview < -2147483648);

  async function refreshAffected() {
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).inventory(),
    });
  }

  async function submit() {
    setSubmitted(true);
    if (
      inFlight.current ||
      uncertain ||
      itemQuery.isFetching ||
      itemQuery.isError ||
      !item ||
      !reasonAllowed ||
      !reason ||
      !parsed.ok ||
      noteError ||
      previewOverflow
    )
      return;
    if (typeof crypto.randomUUID !== "function") {
      setError({
        title: "Unable to submit",
        detail:
          "A secure operation identifier could not be generated. Refresh the page and try again.",
      });
      return;
    }
    const requestScope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    setError(null);
    try {
      const response = await adjustInventory(apiClient, {
        inventoryId,
        reasonCode: reason,
        quantityDelta: parsed.value,
        reason: note.trim().normalize("NFC"),
        operationKey: crypto.randomUUID(),
        bucket: "ON_HAND",
      });
      if (!isScopeCurrent(requestScope)) return;
      if (
        response?.inventoryId !== inventoryId ||
        typeof response.resultingOnHand !== "number" ||
        !response.movementId
      ) {
        throw new Error("Adjustment response could not be verified.");
      }
      await refreshAffected();
      if (!isScopeCurrent(requestScope)) return;
      onSuccess(`Stock updated. The recorded on-hand balance is ${response.resultingOnHand}.`);
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(requestScope)) return;
      if (
        !isMerchantApiError(caught) ||
        caught.kind === "NETWORK" ||
        caught.kind === "ABORTED" ||
        caught.status >= 500
      ) {
        setUncertain(true);
        setError({
          title: "Adjustment outcome is uncertain",
          detail:
            "The outcome could not be confirmed. Do not submit it again until you have reviewed the refreshed balance and movement history; the outcome may not be conclusive.",
        });
        await refreshAffected();
      } else if (caught.status === 409) {
        setError({
          title: "Stock could not be adjusted",
          detail:
            caught.code === "STOCK_UNAVAILABLE"
              ? `${getMerchantErrorMessage(caught)} Refresh the balance and review the reserved and allocated quantities before choosing a valid adjustment.`
              : `${getMerchantErrorMessage(caught)} Refresh the balance and review the adjustment before trying again.`,
          conflict: true,
        });
      } else {
        setError({ title: "Adjustment was not accepted", detail: getMerchantErrorMessage(caught) });
      }
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(requestScope)) setPending(false);
    }
  }

  return (
    <Dialog
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Adjust stock"
      description={
        item
          ? `${item.productTitle || "Product"} · ${item.sku || "SKU unavailable"}`
          : "Loading current stock"
      }
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            {uncertain ? "Close and review history" : "Cancel"}
          </Button>
          <Button
            onClick={() => void submit()}
            loading={pending}
            disabled={uncertain || itemQuery.isFetching || itemQuery.isError || !item}
          >
            Save adjustment
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        {itemQuery.isLoading ? (
          <p role="status">Loading current balance…</p>
        ) : itemQuery.isError ? (
          <Alert
            tone="danger"
            title="Unable to load current stock"
            action={
              <Button variant="outline" onClick={() => void itemQuery.refetch()}>
                Retry
              </Button>
            }
          >
            {getMerchantErrorMessage(itemQuery.error)}
          </Alert>
        ) : item ? (
          <>
            <p className="text-sm text-ink-muted">
              On hand: <strong className="text-ink">{item.onHand ?? "—"}</strong> · Reserved:{" "}
              <strong className="text-ink">{item.reserved ?? "—"}</strong> · Allocated:{" "}
              <strong className="text-ink">{item.allocated ?? "—"}</strong> · Available:{" "}
              <strong className="text-ink">{item.available ?? "—"}</strong>
            </p>
            {error ? (
              <Alert
                tone={error.conflict ? "warning" : "danger"}
                title={error.title}
                action={
                  error.conflict ? (
                    <Button variant="outline" onClick={() => void itemQuery.refetch()}>
                      Refresh stock
                    </Button>
                  ) : undefined
                }
              >
                {error.detail}
              </Alert>
            ) : null}
            <Field
              label="Adjustment reason"
              required
              error={
                submitted && !reasonAllowed ? "Choose an allowed adjustment reason." : undefined
              }
            >
              <Select
                value={reason}
                disabled={pending || uncertain}
                onChange={(event) => setReason(event.target.value as AdjustmentReason | "")}
              >
                <option value="">Choose a reason</option>
                {canManage ? (
                  <>
                    <option value="RESTOCK">Restock</option>
                    <option value="COUNT_CORRECTION">Count correction</option>
                  </>
                ) : null}
                {canDamage ? <option value="DAMAGE_WRITE_OFF">Damage write-off</option> : null}
              </Select>
            </Field>
            <Field
              label="Quantity change"
              required
              description="Enter a signed whole number: positive adds stock, negative removes stock."
              error={
                submitted && !parsed.ok
                  ? parsed.error
                  : submitted && previewOverflow
                    ? "The estimated balance exceeds the supported integer range."
                    : undefined
              }
            >
              <Input
                inputMode="numeric"
                value={quantity}
                disabled={pending || uncertain}
                onChange={(event) => setQuantity(event.target.value)}
              />
            </Field>
            <Field
              label="Reason details"
              required
              description="Explain the adjustment in 300 characters or fewer."
              error={submitted ? noteError : undefined}
            >
              <Input
                value={note}
                disabled={pending || uncertain}
                onChange={(event) => setNote(event.target.value)}
              />
            </Field>
            {preview !== null ? (
              <p className="text-sm text-ink-muted">
                Estimated on hand:{" "}
                <strong className="cos-tabular text-ink">
                  {item.onHand} → {preview}
                </strong>
                . The server checks current stock and commitments when you save.
              </p>
            ) : null}
          </>
        ) : null}
      </div>
    </Dialog>
  );
}
