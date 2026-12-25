import * as React from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ReturnResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Textarea } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { approveReturnRequest, rejectReturnRequest } from "../api/returns-api";
import { RETURN_REASON_MAX_LENGTH, validateReturnReason } from "../returns-format";

export interface ReturnReviewDialogProps {
  readonly open: boolean;
  readonly returnRequest: ReturnResponse | null;
  readonly action: "APPROVE" | "REJECT";
  readonly tenantId: string;
  readonly onClose: () => void;
  readonly onCompleted?: (updated: ReturnResponse) => void;
}

export function ReturnReviewDialog(props: ReturnReviewDialogProps) {
  if (!props.open || !props.returnRequest) return null;
  return (
    <ReturnReviewDialogBody
      key={`${props.returnRequest.id ?? "ret"}-${props.action}`}
      {...props}
      returnRequest={props.returnRequest}
    />
  );
}

function ReturnReviewDialogBody({
  open,
  returnRequest,
  action,
  tenantId,
  onClose,
  onCompleted,
}: ReturnReviewDialogProps & { readonly returnRequest: ReturnResponse }) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [reason, setReason] = React.useState("");
  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);

  const mutation = useMutation({
    mutationFn: async (cleanReason: string) => {
      if (!returnRequest.id) throw new Error("Missing return request identifier.");
      const scope = captureRequestScope();
      const release = beginPendingMutation(tenantId);
      try {
        const updated =
          action === "APPROVE"
            ? await approveReturnRequest(apiClient, returnRequest.id, { reason: cleanReason })
            : await rejectReturnRequest(apiClient, returnRequest.id, { reason: cleanReason });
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
      ]);
      onCompleted?.(updated);
      onClose();
    },
    onError: (err) => {
      setSubmitError(getMerchantErrorMessage(err));
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).returns(),
      });
    },
  });

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (mutation.isPending) return;
    setValidationError(null);
    setSubmitError(null);
    const check = validateReturnReason(
      reason,
      "A decision reason is required for this return review.",
    );
    if (!check.ok) {
      setValidationError(check.message);
      return;
    }
    mutation.mutate(check.value);
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title={action === "APPROVE" ? "Approve return request" : "Reject return request"}
      description={
        action === "APPROVE"
          ? "Approving authorizes physical return receipt and subsequent inspection before inventory or financial resolution."
          : "Rejecting closes this return request permanently and releases committed return quantities."
      }
      footer={
        <>
          <Button variant="outline" size="md" onClick={onClose} disabled={mutation.isPending}>
            Cancel
          </Button>
          <Button
            type="submit"
            form="return-review-form"
            variant={action === "REJECT" ? "destructive" : "primary"}
            size="md"
            loading={mutation.isPending}
          >
            {action === "APPROVE" ? "Confirm approval" : "Confirm rejection"}
          </Button>
        </>
      }
    >
      <form id="return-review-form" onSubmit={handleSubmit} className="space-y-4">
        {submitError ? (
          <Alert tone="danger" title="Could not update return status">
            {submitError}
          </Alert>
        ) : null}

        <Field
          id="return-review-reason"
          label="Decision reason"
          description="Required for return audit logs (1–500 characters)."
          error={validationError}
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
            placeholder={
              action === "APPROVE"
                ? "Confirm return eligibility and evidence review notes…"
                : "State why this return request does not qualify…"
            }
          />
        </Field>
      </form>
    </Dialog>
  );
}
