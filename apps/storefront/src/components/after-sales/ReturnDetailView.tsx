"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { Download, Upload } from "lucide-react";
import type {
  ExchangeResponse,
  ReturnResponse,
  ShopperOrderDetailResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Dialog, Field, Heading, Input, Text } from "@commerceos/ui";
import {
  createBrowserAfterSalesClient,
  type BrowserAfterSalesClient,
} from "../../lib/after-sales/after-sales-client";
import {
  formatExchangeStatusBadge,
  formatReturnReasonLabel,
  formatReturnStatusBadge,
} from "../../lib/after-sales/after-sales-format";
import { StorefrontApiError } from "../../lib/api/errors";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { formatOrderTimestamp, sanitizeSignedDocumentUrl } from "../../lib/orders/orders-format";

const ALLOWED_EVIDENCE_TYPES = new Set(["image/jpeg", "image/png", "application/pdf"]);
const MAX_EVIDENCE_BYTES = 10 * 1024 * 1024;

function formatEvidenceTypeLabel(contentType: string | undefined): string {
  switch (contentType) {
    case "image/jpeg":
      return "JPEG photo";
    case "image/png":
      return "PNG image";
    case "application/pdf":
      return "PDF document";
    default:
      return "Evidence file";
  }
}

function formatEvidenceSize(bytes: number): string {
  return bytes >= 1024 * 1024
    ? `${(bytes / (1024 * 1024)).toFixed(1)} MB`
    : `${Math.max(1, Math.round(bytes / 1024))} KB`;
}

function formatEvidenceStatusMessage(status: string | undefined): string {
  switch (status) {
    case "APPROVED":
      return "Scan passed. Private file approved.";
    case "REJECTED":
      return "Not approved by the malware scanner. This file can never be downloaded.";
    default:
      return "Upload not yet verified by the malware scanner.";
  }
}

interface SessionEvidenceEntry {
  readonly evidenceId: string;
  readonly fileName: string;
  readonly status: "UPLOADING" | "SCANNING" | "APPROVED" | "SCAN_FAILED";
  readonly message: string;
  readonly downloadUrl?: string;
}

export interface ReturnDetailViewProps {
  readonly order: ShopperOrderDetailResponse;
  readonly initialReturn: ReturnResponse;
  readonly exchanges: readonly ExchangeResponse[];
  readonly allowLoopbackHttpDownload?: boolean;
  readonly clientFactory?: () => BrowserAfterSalesClient;
}

export function ReturnDetailView({
  order,
  initialReturn,
  exchanges,
  allowLoopbackHttpDownload = false,
  clientFactory,
}: ReturnDetailViewProps): React.JSX.Element {
  const router = useRouter();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserAfterSalesClient()),
    [clientFactory],
  );
  const [returnReq, setReturnReq] = React.useState<ReturnResponse>(initialReturn);
  const [withdrawOpen, setWithdrawOpen] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [feedback, setFeedback] = React.useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const [evidenceEntries, setEvidenceEntries] = React.useState<readonly SessionEvidenceEntry[]>([]);
  const [uploading, setUploading] = React.useState(false);
  const [downloadingId, setDownloadingId] = React.useState<string | null>(null);

  const badge = formatReturnStatusBadge(returnReq.status);
  const canWithdraw = returnReq.status === "REQUESTED";
  const orderItemsById = React.useMemo(() => {
    const map = new Map<string, NonNullable<ShopperOrderDetailResponse["items"]>[number]>();
    for (const item of order.items ?? []) {
      if (item.itemId) map.set(item.itemId, item);
    }
    return map;
  }, [order.items]);
  const linkedExchanges = exchanges.filter((ex) => ex.returnRequestId === returnReq.id);

  async function handleWithdraw() {
    if (!returnReq.id || busy) {
      return;
    }
    setBusy(true);
    setFeedback(null);
    try {
      const csrf = await client.getCsrfToken();
      const updated = await client.withdrawReturn(returnReq.id, requireCsrfToken(csrf.csrfToken));
      setReturnReq(updated);
      setWithdrawOpen(false);
      setFeedback({
        tone: "success",
        title: "Return request withdrawn",
        message: "This unreviewed return request has been withdrawn.",
      });
      router.refresh();
    } catch (error) {
      setFeedback({
        tone: "danger",
        title: "Could not withdraw return request",
        message:
          error instanceof StorefrontApiError ? error.detail : "Please refresh and try again.",
      });
    } finally {
      setBusy(false);
    }
  }

  const sessionEvidenceIds = new Set(evidenceEntries.map((e) => e.evidenceId));
  const persistedEvidence = (returnReq.evidence ?? []).filter(
    (ev) => ev.id && !sessionEvidenceIds.has(ev.id),
  );

  async function handlePersistedDownload(evidenceId: string) {
    setDownloadingId(evidenceId);
    try {
      const dl = await client.downloadEvidence(evidenceId);
      const safeUrl = sanitizeSignedDocumentUrl(dl.url, allowLoopbackHttpDownload);
      if (!safeUrl) {
        throw new Error("Unsafe download destination.");
      }
      window.open(safeUrl, "_blank", "noopener,noreferrer");
    } catch (error) {
      setFeedback({
        tone: "warning",
        title: "Evidence download unavailable",
        message:
          error instanceof StorefrontApiError
            ? error.detail
            : "This evidence file could not be opened right now.",
      });
    } finally {
      setDownloadingId(null);
    }
  }

  async function handleEvidenceFileChange(event: React.ChangeEvent<HTMLInputElement>) {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file || !returnReq.id || uploading) {
      return;
    }
    if (!ALLOWED_EVIDENCE_TYPES.has(file.type)) {
      setFeedback({
        tone: "danger",
        title: "Unsupported file type",
        message: "Upload a JPEG, PNG, or PDF file (max 10 MB).",
      });
      return;
    }
    if (file.size <= 0 || file.size > MAX_EVIDENCE_BYTES) {
      setFeedback({
        tone: "danger",
        title: "File size not allowed",
        message: "Evidence file must be between 1 byte and 10 MB.",
      });
      return;
    }

    setUploading(true);
    setFeedback(null);
    let evidenceId = "";
    try {
      const csrf = await client.getCsrfToken();
      const csrfToken = requireCsrfToken(csrf.csrfToken);
      const auth = await client.initiateEvidenceUpload(
        returnReq.id,
        { contentType: file.type, sizeBytes: file.size },
        csrfToken,
      );
      evidenceId = auth.evidenceId ?? "";
      setEvidenceEntries((prev) => [
        {
          evidenceId,
          fileName: file.name,
          status: "UPLOADING",
          message: "Uploading to private quarantine storage...",
        },
        ...prev,
      ]);

      await client.uploadEvidenceToPresignedUrl(auth, file);

      setEvidenceEntries((prev) =>
        prev.map((e) =>
          e.evidenceId === evidenceId
            ? { ...e, status: "SCANNING", message: "Running malware scan..." }
            : e,
        ),
      );
      await client.completeEvidenceUpload(evidenceId, csrfToken);

      const dl = await client.downloadEvidence(evidenceId);
      const safeUrl = sanitizeSignedDocumentUrl(dl.url, allowLoopbackHttpDownload) ?? undefined;
      setEvidenceEntries((prev) =>
        prev.map((e) =>
          e.evidenceId === evidenceId
            ? {
                ...e,
                status: "APPROVED",
                message: "Scan passed. Private file approved.",
                downloadUrl: safeUrl,
              }
            : e,
        ),
      );
    } catch (error) {
      const msg =
        error instanceof StorefrontApiError
          ? error.detail
          : "Evidence could not be verified by the malware scanner. Unscanned files are never downloadable.";
      if (evidenceId) {
        setEvidenceEntries((prev) =>
          prev.map((e) =>
            e.evidenceId === evidenceId ? { ...e, status: "SCAN_FAILED", message: msg } : e,
          ),
        );
      }
      setFeedback({
        tone: "warning",
        title: "Evidence not approved",
        message: msg,
      });
    } finally {
      setUploading(false);
    }
  }

  return (
    <div className="space-y-6" data-slot="return-detail-view">
      <div className="flex flex-wrap items-start justify-between gap-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone={badge.tone}>{badge.label}</Badge>
            <span className="text-sm font-semibold text-ink">Order {order.orderNumber}</span>
          </div>
          <Text variant="muted" className="text-xs">
            {formatReturnReasonLabel(returnReq.reason)} ·{" "}
            {returnReq.requestedResolution === "EXCHANGE"
              ? "Exchange requested"
              : "Refund requested"}{" "}
            · Submitted {formatOrderTimestamp(returnReq.createdAt)}
          </Text>
        </div>
        <div className="flex flex-wrap gap-2">
          {canWithdraw ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => setWithdrawOpen(true)}
              data-slot="open-withdraw-return-btn"
            >
              Withdraw request
            </Button>
          ) : null}
          <Button asChild variant="outline" size="sm">
            <Link href={`/account/orders/${order.orderId}`} prefetch={false}>
              Back to order
            </Link>
          </Button>
        </div>
      </div>

      {feedback ? (
        <Alert tone={feedback.tone} title={feedback.title} data-slot="return-detail-feedback">
          {feedback.message}
        </Alert>
      ) : null}

      <section className="space-y-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <Heading as="h2" variant="section">
          Return items &amp; inspection status
        </Heading>
        <ul className="divide-y divide-border text-sm">
          {(returnReq.items ?? []).map((li, idx) => {
            const matched = li.orderItemId ? orderItemsById.get(li.orderItemId) : undefined;
            return (
              <li key={li.id ?? idx} className="space-y-1 py-3 first:pt-0 last:pb-0">
                <p className="font-medium text-ink">{matched?.title ?? "Order item"}</p>
                <div className="flex flex-wrap gap-x-4 gap-y-1 text-xs text-ink-muted">
                  <span>Requested: {li.requestedQuantity ?? 0}</span>
                  <span>Approved: {li.approvedQuantity ?? 0}</span>
                  <span>Received: {li.receivedQuantity ?? 0}</span>
                  <span>Inspected: {li.inspectedQuantity ?? 0}</span>
                  {(li.restockQuantity ?? 0) > 0 ? (
                    <span>Restocked: {li.restockQuantity}</span>
                  ) : null}
                  {(li.quarantineQuantity ?? 0) > 0 ? (
                    <span>Quarantined: {li.quarantineQuantity}</span>
                  ) : null}
                </div>
              </li>
            );
          })}
        </ul>
      </section>

      <section className="space-y-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <Heading as="h2" variant="section">
          Private return evidence
        </Heading>
        <Text variant="muted" className="text-xs">
          Upload photos or PDFs (JPEG, PNG, PDF up to 10 MB). Files enter private quarantine storage
          and become downloadable only after passing automated malware scanning.
        </Text>
        <Field label="Add evidence file" disabled={uploading}>
          <div className="flex flex-wrap items-center gap-3">
            <Input
              type="file"
              accept="image/jpeg,image/png,application/pdf"
              disabled={uploading}
              onChange={handleEvidenceFileChange}
              data-slot="return-evidence-input"
            />
            {uploading ? (
              <span className="inline-flex items-center gap-1.5 text-xs text-ink-muted">
                <Upload className="h-3.5 w-3.5" aria-hidden="true" />
                Processing...
              </span>
            ) : null}
          </div>
        </Field>
        {persistedEvidence.length > 0 ? (
          <ul className="space-y-2 text-xs" data-slot="return-persisted-evidence">
            {persistedEvidence.map((ev) => (
              <li
                key={ev.id}
                className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface-subtle p-3"
              >
                <div className="min-w-0 space-y-0.5">
                  <p className="font-medium text-ink">
                    {formatEvidenceTypeLabel(ev.contentType)}
                    {ev.sizeBytes ? ` · ${formatEvidenceSize(ev.sizeBytes)}` : ""}
                  </p>
                  <p className="text-ink-muted">
                    {formatEvidenceStatusMessage(ev.status)}
                    {ev.createdAt ? ` · Uploaded ${formatOrderTimestamp(ev.createdAt)}` : ""}
                  </p>
                </div>
                {ev.downloadable ? (
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={downloadingId === ev.id}
                    onClick={() => ev.id && void handlePersistedDownload(ev.id)}
                    data-slot="persisted-evidence-download-btn"
                  >
                    <Download className="h-3.5 w-3.5" aria-hidden="true" />
                    <span>Get secure download</span>
                  </Button>
                ) : (
                  <Badge tone={ev.status === "REJECTED" ? "warning" : "neutral"}>
                    {ev.status === "REJECTED" ? "Not approved" : "Awaiting scan"}
                  </Badge>
                )}
              </li>
            ))}
          </ul>
        ) : null}
        {evidenceEntries.length > 0 ? (
          <ul className="space-y-2 text-xs">
            {evidenceEntries.map((ev, idx) => (
              <li
                key={ev.evidenceId || idx}
                className="flex flex-wrap items-center justify-between gap-2 rounded-[6px] border border-border bg-surface-subtle p-3"
              >
                <div className="min-w-0 space-y-0.5">
                  <p className="truncate font-medium text-ink">{ev.fileName}</p>
                  <p className="text-ink-muted">{ev.message}</p>
                </div>
                {ev.status === "APPROVED" && ev.downloadUrl ? (
                  <Button asChild variant="outline" size="sm">
                    <a href={ev.downloadUrl} target="_blank" rel="noopener noreferrer">
                      <Download className="h-3.5 w-3.5" aria-hidden="true" />
                      <span>Download</span>
                    </a>
                  </Button>
                ) : (
                  <Badge tone={ev.status === "SCAN_FAILED" ? "warning" : "neutral"}>
                    {ev.status === "SCAN_FAILED" ? "Not approved" : ev.status}
                  </Badge>
                )}
              </li>
            ))}
          </ul>
        ) : null}
      </section>

      {linkedExchanges.length > 0 ? (
        <section className="space-y-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
          <Heading as="h2" variant="section">
            Linked exchanges
          </Heading>
          <ul className="space-y-2 text-xs">
            {linkedExchanges.map((ex) => {
              const exBadge = formatExchangeStatusBadge(ex.status);
              return (
                <li
                  key={ex.id}
                  className="rounded-[6px] border border-border bg-surface-subtle p-3"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <Badge tone={exBadge.tone}>{exBadge.label}</Badge>
                    <span>Qty {ex.quantity}</span>
                  </div>
                  {ex.replacementOrderId && ex.replacementOrderDisplayNumber ? (
                    <p className="mt-1">
                      Replacement order:{" "}
                      <Link
                        href={`/account/orders/${ex.replacementOrderId}`}
                        prefetch={false}
                        className="font-medium underline underline-offset-2"
                      >
                        {ex.replacementOrderDisplayNumber}
                      </Link>
                    </p>
                  ) : null}
                </li>
              );
            })}
          </ul>
        </section>
      ) : null}

      <Dialog
        open={withdrawOpen}
        onClose={() => {
          if (!busy) setWithdrawOpen(false);
        }}
        title="Withdraw return request?"
        description="Withdrawing cancels this unreviewed return request. You may submit a new request later while within the policy window."
      >
        <div className="flex flex-wrap justify-end gap-2">
          <Button
            type="button"
            variant="outline"
            disabled={busy}
            onClick={() => setWithdrawOpen(false)}
          >
            Keep request
          </Button>
          <Button
            type="button"
            variant="destructive"
            loading={busy}
            loadingText="Withdrawing"
            onClick={handleWithdraw}
            data-slot="confirm-withdraw-return-btn"
          >
            Confirm withdraw
          </Button>
        </div>
      </Dialog>
    </div>
  );
}
