import * as React from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { PrivacyRequestResponse } from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Textarea } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { processPrivacyRequest } from "../api/customers-api";
import {
  PRIVACY_DECISION_REASON_MAX_LENGTH,
  validatePrivacyDecisionReason,
} from "../customer-format";

export interface PrivacyDecisionDialogProps {
  readonly open: boolean;
  readonly request: PrivacyRequestResponse | null;
  readonly action: "COMPLETE" | "REJECT";
  readonly tenantId: string;
  readonly onClose: () => void;
  readonly onCompleted?: (updated: PrivacyRequestResponse) => void;
}

export function PrivacyDecisionDialog(props: PrivacyDecisionDialogProps) {
  if (!props.open || !props.request) {
    return null;
  }

  return (
    <PrivacyDecisionDialogBody
      key={`${props.request.id ?? "req"}-${props.action}`}
      {...props}
      request={props.request}
    />
  );
}

function PrivacyDecisionDialogBody({
  open,
  request,
  action,
  tenantId,
  onClose,
  onCompleted,
}: PrivacyDecisionDialogProps & { readonly request: PrivacyRequestResponse }) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();
  const [reason, setReason] = React.useState("");
  const [validationError, setValidationError] = React.useState<string | null>(null);
  const [submitError, setSubmitError] = React.useState<string | null>(null);

  const isDeleteCompletion = action === "COMPLETE" && request.type === "DELETE";

  const mutation = useMutation({
    mutationFn: async (cleanReason: string | undefined) => {
      if (!request.id) {
        throw new Error("Missing privacy request identifier.");
      }
      const scope = captureRequestScope();
      const endMutation = beginPendingMutation(tenantId);
      try {
        const updated = await processPrivacyRequest(apiClient, request.id, {
          action,
          decisionReason: cleanReason,
        });
        return { updated, scope };
      } finally {
        endMutation();
      }
    },
    onSuccess: async ({ updated, scope }) => {
      if (!isScopeCurrent(scope)) {
        return;
      }
      await Promise.all([
        queryClient.invalidateQueries({
          queryKey: merchantQueryKeys.tenant(tenantId).privacyRequests(),
        }),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).customers() }),
        queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).orders() }),
      ]);
      onCompleted?.(updated);
      onClose();
    },
    onError: (err) => {
      setSubmitError(getMerchantErrorMessage(err));
      void queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).privacyRequests(),
      });
    },
  });

  function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    setValidationError(null);
    setSubmitError(null);
    const check = validatePrivacyDecisionReason(action, reason);
    if (!check.ok) {
      setValidationError(check.message);
      return;
    }
    mutation.mutate(check.value);
  }

  const title =
    action === "COMPLETE"
      ? isDeleteCompletion
        ? "Complete DPDP erasure request"
        : "Complete DPDP privacy request"
      : "Reject DPDP privacy request";

  const description =
    action === "COMPLETE"
      ? isDeleteCompletion
        ? "This executes synchronous DPDP anonymization for the customer account."
        : `Mark this ${request.type ?? "privacy"} request as fulfilled.`
      : "Decline this request and record an audit reason.";

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!mutation.isPending) onClose();
      }}
      title={title}
      description={description}
      footer={
        <>
          <Button variant="outline" size="md" onClick={onClose} disabled={mutation.isPending}>
            Cancel
          </Button>
          <Button
            type="submit"
            form="privacy-decision-form"
            variant={action === "REJECT" || isDeleteCompletion ? "destructive" : "primary"}
            size="md"
            loading={mutation.isPending}
          >
            {action === "COMPLETE"
              ? isDeleteCompletion
                ? "Confirm erasure"
                : "Mark completed"
              : "Confirm rejection"}
          </Button>
        </>
      }
    >
      <form id="privacy-decision-form" onSubmit={handleSubmit} className="space-y-4">
        {isDeleteCompletion ? (
          <Alert tone="warning" title="Irreversible customer anonymization">
            Completing this erasure request replaces display name with &ldquo;Deleted
            Customer&rdquo;, scrubs email and phone, deletes saved addresses, revokes active shopper
            sessions, and detaches linked historical order ownership while preserving financial tax
            records.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Could not update privacy request">
            {submitError}
          </Alert>
        ) : null}

        <Field
          id="privacy-decision-reason"
          label={action === "REJECT" ? "Rejection reason" : "Decision note (optional)"}
          description={
            action === "REJECT"
              ? "Required. Avoid pasting customer email addresses or phone numbers in notes."
              : "Avoid storing personal identifiers inside decision notes."
          }
          error={validationError}
          required={action === "REJECT"}
        >
          <Textarea
            rows={3}
            maxLength={PRIVACY_DECISION_REASON_MAX_LENGTH}
            value={reason}
            onChange={(event) => {
              setReason(event.target.value);
              if (validationError) setValidationError(null);
            }}
            placeholder={
              action === "REJECT"
                ? "Explain why this DPDP request is being rejected…"
                : "Optional compliance note for the audit record…"
            }
          />
        </Field>
      </form>
    </Dialog>
  );
}
