"use client";

import * as React from "react";
import { Download, ShieldCheck } from "lucide-react";
import type { PrivacyRequestPageResponse, PrivacyRequestResponse } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Dialog,
  Field,
  Heading,
  Select,
  Text,
  Textarea,
} from "@commerceos/ui";
import {
  formatPrivacyStatusBadge,
  formatPrivacyTypeLabel,
  PRIVACY_TYPE_OPTIONS,
} from "../../lib/after-sales/after-sales-format";
import { StorefrontApiError } from "../../lib/api/errors";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { formatOrderTimestamp } from "../../lib/orders/orders-format";
import {
  createBrowserPrivacyClient,
  type BrowserPrivacyClient,
} from "../../lib/privacy/privacy-client";

type PrivacyType = (typeof PRIVACY_TYPE_OPTIONS)[number]["value"];

export interface PrivacyRequestsViewProps {
  readonly initialPage: PrivacyRequestPageResponse;
  readonly clientFactory?: () => BrowserPrivacyClient;
}

function makeOperationKey(type: string): string {
  const rand =
    typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
      ? crypto.randomUUID()
      : `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  return `cos-privacy-${type.toLowerCase()}-${rand}`;
}

export function PrivacyRequestsView({
  initialPage,
  clientFactory,
}: PrivacyRequestsViewProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserPrivacyClient()),
    [clientFactory],
  );
  const [requests, setRequests] = React.useState<readonly PrivacyRequestResponse[]>(
    initialPage.items ?? [],
  );
  const [type, setType] = React.useState<PrivacyType>("EXPORT");
  const [correctionNote, setCorrectionNote] = React.useState("");
  const [confirmDeleteOpen, setConfirmDeleteOpen] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [exportingId, setExportingId] = React.useState<string | null>(null);
  const [feedback, setFeedback] = React.useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const opKeyRef = React.useRef<string | null>(null);

  async function submitRequest() {
    if (busy) {
      return;
    }
    const cleanNote = correctionNote.trim();
    if (type === "CORRECTION" && cleanNote.length === 0) {
      setFeedback({
        tone: "danger",
        title: "Correction details required",
        message: "Please describe what personal information needs correction.",
      });
      return;
    }
    setBusy(true);
    setFeedback(null);
    if (!opKeyRef.current) {
      opKeyRef.current = makeOperationKey(type);
    }
    try {
      const csrf = await client.getCsrfToken();
      const created = await client.submitPrivacyRequest(
        {
          type,
          operationKey: opKeyRef.current,
          ...(type === "CORRECTION" ? { correctionNote: cleanNote } : {}),
        },
        requireCsrfToken(csrf.csrfToken),
      );
      opKeyRef.current = null;
      setConfirmDeleteOpen(false);
      setCorrectionNote("");
      setRequests((prev) => [created, ...prev.filter((r) => r.id !== created.id)]);
      setFeedback({
        tone: "success",
        title: "Privacy request submitted",
        message:
          type === "DELETE"
            ? "Your DPDP erasure request has been recorded for asynchronous processing. Statutory GST invoices and order ledger records are retained as required by Indian law."
            : "Your DPDP privacy request has been recorded and queued for fulfilment.",
      });
    } catch (error) {
      setConfirmDeleteOpen(false);
      setFeedback({
        tone: "danger",
        title: "Could not submit privacy request",
        message:
          error instanceof StorefrontApiError
            ? error.detail
            : "Could not submit your request right now. Please try again.",
      });
    } finally {
      setBusy(false);
    }
  }

  function handleFormSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (type === "DELETE") {
      setConfirmDeleteOpen(true);
      return;
    }
    void submitRequest();
  }

  async function handleExportDownload(requestId: string) {
    if (exportingId) {
      return;
    }
    setExportingId(requestId);
    setFeedback(null);
    try {
      const data = await client.exportPersonalData(requestId);
      const blob = new Blob([JSON.stringify(data, null, 2)], { type: "application/json" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `commerceos-personal-data-${requestId}.json`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
      setFeedback({
        tone: "success",
        title: "Personal data export downloaded",
        message:
          "Your portable JSON personal data archive has been downloaded without authentication secrets.",
      });
    } catch (error) {
      setFeedback({
        tone: "warning",
        title: "Export not ready yet",
        message:
          error instanceof StorefrontApiError
            ? error.detail
            : "Personal data export is not available for download yet.",
      });
    } finally {
      setExportingId(null);
    }
  }

  return (
    <div className="space-y-6" data-slot="account-privacy-view">
      <section className="space-y-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <div className="flex items-start gap-3">
          <ShieldCheck className="mt-0.5 h-5 w-5 shrink-0 text-ink" aria-hidden="true" />
          <div className="space-y-1">
            <Heading as="h2" variant="section">
              Submit a DPDP privacy request
            </Heading>
            <Text variant="muted" className="max-w-prose text-xs">
              Exercise your Digital Personal Data Protection rights to access, export, correct, or
              request erasure of personal data held for this storefront. Statutory tax invoices and
              immutable accounting records remain retained under applicable Indian law.
            </Text>
          </div>
        </div>

        {feedback ? (
          <Alert tone={feedback.tone} title={feedback.title} data-slot="privacy-feedback">
            {feedback.message}
          </Alert>
        ) : null}

        <form onSubmit={handleFormSubmit} className="space-y-4">
          <Field label="Request type" required disabled={busy}>
            <Select
              name="type"
              value={type}
              disabled={busy}
              onChange={(e) => {
                setType(e.target.value as PrivacyType);
                opKeyRef.current = null;
              }}
            >
              {PRIVACY_TYPE_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </Select>
          </Field>

          {type === "CORRECTION" ? (
            <Field
              label="Correction details"
              required
              description="Max 300 characters."
              disabled={busy}
            >
              <Textarea
                name="correctionNote"
                rows={3}
                maxLength={300}
                value={correctionNote}
                disabled={busy}
                onChange={(e) => {
                  setCorrectionNote(e.target.value);
                  opKeyRef.current = null;
                }}
                placeholder="Describe the personal information that needs updating"
              />
            </Field>
          ) : null}

          <div className="flex justify-end">
            <Button
              type="submit"
              variant={type === "DELETE" ? "destructive" : "primary"}
              loading={busy}
              loadingText="Submitting"
              data-slot="submit-privacy-btn"
            >
              {type === "DELETE" ? "Request account erasure" : "Submit privacy request"}
            </Button>
          </div>
        </form>
      </section>

      <section className="space-y-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <Heading as="h2" variant="section">
          Request history
        </Heading>
        {requests.length === 0 ? (
          <Text variant="muted" className="text-xs">
            No privacy requests submitted yet.
          </Text>
        ) : (
          <ul className="space-y-3" data-slot="privacy-requests-list">
            {requests.map((req) => {
              const badge = formatPrivacyStatusBadge(req.status);
              const canExport = (req.type === "ACCESS" || req.type === "EXPORT") && Boolean(req.id);
              return (
                <li
                  key={req.id}
                  data-slot="privacy-request-item"
                  className="flex flex-wrap items-center justify-between gap-3 rounded-[6px] border border-border bg-surface-subtle p-4 text-xs"
                >
                  <div className="space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-semibold text-ink">
                        {formatPrivacyTypeLabel(req.type)}
                      </span>
                      <Badge tone={badge.tone}>{badge.label}</Badge>
                    </div>
                    <p className="text-ink-muted">
                      Submitted {formatOrderTimestamp(req.createdAt)}
                      {req.completedAt
                        ? ` · Completed ${formatOrderTimestamp(req.completedAt)}`
                        : ""}
                    </p>
                    {req.decisionReason ? (
                      <p className="text-ink-muted">Note: {req.decisionReason}</p>
                    ) : null}
                  </div>
                  {canExport ? (
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      loading={exportingId === req.id}
                      loadingText="Downloading"
                      onClick={() => handleExportDownload(req.id!)}
                      data-slot="download-privacy-export-btn"
                    >
                      <Download className="h-3.5 w-3.5" aria-hidden="true" />
                      <span>Download JSON</span>
                    </Button>
                  ) : null}
                </li>
              );
            })}
          </ul>
        )}
      </section>

      <Dialog
        open={confirmDeleteOpen}
        onClose={() => {
          if (!busy) setConfirmDeleteOpen(false);
        }}
        title="Confirm account erasure request?"
        description="Account erasure is processed asynchronously by the privacy workflow. Once completed, personal profile data and active sessions are anonymized, while statutory GST invoices, order accounting totals, and legally mandated audit records are retained."
      >
        <div className="flex flex-wrap justify-end gap-2">
          <Button
            type="button"
            variant="outline"
            disabled={busy}
            onClick={() => setConfirmDeleteOpen(false)}
          >
            Cancel
          </Button>
          <Button
            type="button"
            variant="destructive"
            loading={busy}
            loadingText="Submitting"
            onClick={() => void submitRequest()}
            data-slot="confirm-privacy-delete-btn"
          >
            Submit erasure request
          </Button>
        </div>
      </Dialog>
    </div>
  );
}
