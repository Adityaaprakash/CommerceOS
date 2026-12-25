import { type FormEvent, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import type { InventoryItemResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { updateInventoryThreshold } from "../api/inventory-api";
import { parseThresholdInput } from "../validation/inventory-adjustment-validation";

export interface ThresholdUpdateDialogProps {
  readonly item: InventoryItemResponse;
  readonly onClose: () => void;
  readonly onReloadItem: () => Promise<unknown>;
  readonly onSuccess: (updated: InventoryItemResponse) => void;
}

export function ThresholdUpdateDialog({
  item,
  onClose,
  onReloadItem,
  onSuccess,
}: ThresholdUpdateDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const queryClient = useQueryClient();

  const [thresholdInput, setThresholdInput] = useState(
    item.threshold !== undefined ? String(item.threshold) : "0",
  );
  const [submitted, setSubmitted] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<{
    readonly title: string;
    readonly detail: string;
    readonly staleVersion?: boolean;
  } | null>(null);

  const parsed = parseThresholdInput(thresholdInput);
  const available = item.available ?? 0;
  const previewLowStock = parsed.ok ? available <= parsed.value : null;

  async function handleSubmit(event: FormEvent) {
    event.preventDefault();
    setSubmitted(true);
    if (pending || !tenantId || !item.id || typeof item.version !== "number" || !parsed.ok) {
      return;
    }

    const requestScope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setPending(true);
    setError(null);
    try {
      const updated = await updateInventoryThreshold(apiClient, item.id, item.version, {
        threshold: parsed.value,
      });
      if (!isScopeCurrent(requestScope)) {
        return;
      }
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).inventory(),
      });
      if (!isScopeCurrent(requestScope)) {
        return;
      }
      onSuccess(updated);
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(requestScope)) {
        return;
      }
      const isConflict = isMerchantApiError(caught) && caught.kind === "PRECONDITION_FAILED";
      setError({
        title: isConflict ? "Inventory record changed elsewhere" : "Unable to update threshold",
        detail: isConflict
          ? "The inventory version (If-Match) is stale after a recent stock or threshold change. Reload the latest balance and save again."
          : getMerchantErrorMessage(caught),
        staleVersion: isConflict,
      });
    } finally {
      release();
      if (isScopeCurrent(requestScope)) {
        setPending(false);
      }
    }
  }

  return (
    <Dialog
      open
      onClose={() => {
        if (!pending) onClose();
      }}
      title="Edit low-stock threshold"
      description={`${item.productTitle || "Inventory record"} · ${item.sku || "SKU unavailable"} (v${item.version ?? "—"})`}
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Cancel
          </Button>
          <Button type="submit" form="threshold-update-form" loading={pending}>
            Save threshold
          </Button>
        </>
      }
    >
      <form
        id="threshold-update-form"
        onSubmit={(event) => void handleSubmit(event)}
        className="space-y-4"
        noValidate
      >
        <p className="text-sm text-ink-muted">
          Available: <strong className="cos-tabular text-ink">{item.available ?? "—"}</strong> ·
          Current threshold: <strong className="cos-tabular text-ink">{item.threshold ?? 0}</strong>{" "}
          · Uses optimistic versioning (<code>If-Match</code>).
        </p>

        {error ? (
          <Alert
            tone={error.staleVersion ? "warning" : "danger"}
            title={error.title}
            action={
              error.staleVersion ? (
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => {
                    void onReloadItem().then(() => {
                      setError(null);
                    });
                  }}
                >
                  Reload latest
                </Button>
              ) : undefined
            }
          >
            {error.detail}
          </Alert>
        ) : null}

        <Field
          label="Low-stock threshold"
          required
          description="Inclusive boundary: an item enters low stock whenever Available <= Threshold (0 or higher; null thresholds are not supported). Threshold updates do not alter stock quantities or movements."
          error={submitted && !parsed.ok ? parsed.error : undefined}
        >
          <Input
            inputMode="numeric"
            value={thresholdInput}
            disabled={pending}
            onChange={(event) => setThresholdInput(event.target.value)}
          />
        </Field>

        {previewLowStock !== null ? (
          <p className="text-xs text-ink-muted">
            Preview at current availability ({available}):{" "}
            <strong className="text-ink">
              {previewLowStock
                ? "Matches low-stock threshold (available <= threshold)"
                : "Above low-stock threshold (available > threshold)"}
            </strong>
            .
          </p>
        ) : null}
      </form>
    </Dialog>
  );
}
