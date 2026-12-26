import { useState } from "react";
import { Download, RefreshCw } from "lucide-react";
import type { OrderCreditNoteListResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { getCreditNoteById } from "../api/refunds-api";
import {
  formatOrderMoney,
  formatOrderTimestamp,
  getSafeInvoiceDownloadHref,
} from "../order-format";

function getPdfTone(status: string | undefined): "success" | "warning" | "danger" | "neutral" {
  if (status === "READY") return "success";
  if (status === "PENDING") return "warning";
  if (status === "FAILED") return "danger";
  return "neutral";
}

export function CreditNotesSection({
  canViewFinancials,
  creditNoteList,
  isLoading,
  isError,
  error,
  onRetry,
}: {
  readonly canViewFinancials: boolean;
  readonly creditNoteList: OrderCreditNoteListResponse | undefined;
  readonly isLoading: boolean;
  readonly isError: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  const { apiClient, config } = useMerchantRuntime();
  const [downloadingId, setDownloadingId] = useState<string | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);

  async function handleDownload(creditNoteId: string) {
    if (downloadingId) return;
    setDownloadingId(creditNoteId);
    setDownloadError(null);
    try {
      const fresh = await getCreditNoteById(apiClient, creditNoteId);
      const isLoopbackOrigin =
        typeof window !== "undefined" &&
        (window.location.hostname === "localhost" || window.location.hostname === "127.0.0.1");
      const href = getSafeInvoiceDownloadHref(
        fresh.downloadUrl,
        !config.isProduction || isLoopbackOrigin,
      );
      if (!href) {
        setDownloadError(
          fresh.pdfStatus === "PENDING"
            ? "Credit note PDF is still generating. Retry shortly."
            : fresh.pdfStatus === "FAILED"
              ? "Credit note PDF rendering failed on the server. Retry or contact support."
              : "A valid short-lived download URL was not returned for this credit note.",
        );
        return;
      }
      // Open signed URL immediately without storing bearer links in React state or Web Storage
      window.open(href, "_blank", "noopener,noreferrer");
    } catch (caught) {
      setDownloadError(getMerchantErrorMessage(caught));
    } finally {
      setDownloadingId(null);
    }
  }

  const creditNotes = creditNoteList?.creditNotes ?? [];
  const invoiceBalances = creditNoteList?.invoiceBalances ?? [];
  const refundLinks = creditNoteList?.refundLinks ?? [];
  const linkByCreditNoteId = new Map(refundLinks.map((lnk) => [lnk.creditNoteId, lnk]));

  return (
    <SurfaceCard
      title="Credit notes & invoice reconciliation"
      description="GST-reconciled sequential credit notes linked to original immutable dispatch invoices. Signed PDF URLs expire after 5 minutes."
    >
      {!canViewFinancials ? (
        <Alert tone="info" title="Credit notes restricted">
          Viewing or downloading credit notes requires ORDER_VIEW permission. Fulfilment roles do
          not access financial PDFs.
        </Alert>
      ) : isLoading ? (
        <Skeleton className="h-14 w-full" />
      ) : isError || !creditNoteList ? (
        <Alert
          tone="danger"
          title="Unable to load credit notes"
          action={
            <Button variant="outline" size="sm" onClick={onRetry}>
              <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
              Retry
            </Button>
          }
        >
          {getMerchantErrorMessage(error)}
        </Alert>
      ) : (
        <div className="space-y-4">
          <dl className="grid grid-cols-1 gap-3 sm:grid-cols-3">
            <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
              <dt className="text-xs text-ink-muted">Total invoiced</dt>
              <dd className="mt-1 font-mono text-sm font-semibold tabular-nums text-ink">
                {formatOrderMoney(creditNoteList.totalInvoicedPaise ?? 0, "INR")}
              </dd>
            </div>
            <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
              <dt className="text-xs text-ink-muted">Total credited</dt>
              <dd className="mt-1 font-mono text-sm font-semibold tabular-nums text-ink">
                {formatOrderMoney(creditNoteList.totalCreditedPaise ?? 0, "INR")}
              </dd>
            </div>
            <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
              <dt className="text-xs text-ink-muted">Remaining creditable</dt>
              <dd className="mt-1 font-mono text-sm font-semibold tabular-nums text-ink">
                {formatOrderMoney(creditNoteList.remainingCreditablePaise ?? 0, "INR")}
              </dd>
            </div>
          </dl>

          {downloadError ? (
            <Alert tone="danger" title="Credit note download unavailable">
              {downloadError}
            </Alert>
          ) : null}

          {invoiceBalances.length > 0 ? (
            <div className="overflow-x-auto rounded-[8px] border border-border">
              <table className="w-full text-left text-xs">
                <thead className="border-b border-border bg-surface-subtle/60 text-ink-muted">
                  <tr>
                    <th className="px-3 py-2">Original invoice</th>
                    <th className="px-3 py-2 text-right">Original total</th>
                    <th className="px-3 py-2 text-right">Credited</th>
                    <th className="px-3 py-2 text-right">Remaining creditable</th>
                  </tr>
                </thead>
                <tbody>
                  {invoiceBalances.map((bal) => (
                    <tr key={bal.invoiceId} className="border-b border-border/60 last:border-b-0">
                      <td className="px-3 py-2 font-mono font-medium text-ink">
                        {bal.invoiceNumber ?? bal.invoiceId?.slice(0, 8)}
                      </td>
                      <td className="px-3 py-2 text-right font-mono tabular-nums">
                        {formatOrderMoney(bal.originalGrandTotalPaise ?? 0, "INR")}
                      </td>
                      <td className="px-3 py-2 text-right font-mono tabular-nums">
                        {formatOrderMoney(bal.totalCreditedPaise ?? 0, "INR")}
                      </td>
                      <td className="px-3 py-2 text-right font-mono font-semibold tabular-nums">
                        {formatOrderMoney(bal.remainingCreditablePaise ?? 0, "INR")}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : null}

          {creditNotes.length === 0 ? (
            <p className="text-sm text-ink-muted">
              No credit notes issued yet. Credit notes are created automatically for SUCCEEDED
              refunds against dispatched invoices (pre-dispatch cancellations remain unallocated
              without issuing credit notes).
            </p>
          ) : (
            <ul className="space-y-3">
              {creditNotes.map((cn) => {
                const currency = cn.currency ?? "INR";
                const link = cn.id ? linkByCreditNoteId.get(cn.id) : undefined;
                const taxComponents = [
                  cn.cgstPaise ? `CGST ${formatOrderMoney(cn.cgstPaise, currency)}` : null,
                  cn.sgstPaise ? `SGST ${formatOrderMoney(cn.sgstPaise, currency)}` : null,
                  cn.utgstPaise ? `UTGST ${formatOrderMoney(cn.utgstPaise, currency)}` : null,
                  cn.igstPaise ? `IGST ${formatOrderMoney(cn.igstPaise, currency)}` : null,
                ]
                  .filter(Boolean)
                  .join(" · ");

                return (
                  <li
                    key={cn.id ?? cn.invoiceNumber}
                    className="flex flex-col gap-3 rounded-[8px] border border-border bg-surface p-4 sm:flex-row sm:items-center sm:justify-between"
                  >
                    <div className="min-w-0 space-y-1">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="font-mono text-sm font-semibold text-ink">
                          {cn.invoiceNumber ?? "Credit note"}
                        </span>
                        <Badge tone="neutral">Credit note</Badge>
                        <Badge tone={getPdfTone(cn.pdfStatus)}>
                          PDF: {cn.pdfStatus ?? "UNKNOWN"}
                        </Badge>
                        {cn.fiscalSeries ? (
                          <Badge tone="neutral">Series {cn.fiscalSeries}</Badge>
                        ) : null}
                      </div>
                      <p className="text-xs text-ink-muted">
                        Issued {formatOrderTimestamp(cn.issuedAt)}
                        {link?.originalInvoiceNumber
                          ? ` · Against ${link.originalInvoiceNumber}`
                          : cn.originalInvoiceId
                            ? ` · Against ${cn.originalInvoiceId.slice(0, 8)}…`
                            : ""}
                        {link?.refundId ? ` · Refund ${link.refundId.slice(0, 8)}…` : ""}
                      </p>
                      <p className="font-mono text-xs tabular-nums text-ink-muted">
                        Taxable {formatOrderMoney(cn.taxablePaise, currency)} · Tax{" "}
                        {formatOrderMoney(cn.taxPaise, currency)}
                        {taxComponents ? ` (${taxComponents})` : ""} · Credited{" "}
                        <span className="font-semibold text-ink">
                          {formatOrderMoney(cn.grandTotalPaise, currency)}
                        </span>
                      </p>
                    </div>
                    {cn.id ? (
                      <Button
                        variant="outline"
                        size="sm"
                        className="shrink-0"
                        loading={downloadingId === cn.id}
                        disabled={Boolean(downloadingId) && downloadingId !== cn.id}
                        onClick={() => void handleDownload(cn.id!)}
                      >
                        <Download className="h-4 w-4" aria-hidden="true" />
                        Download PDF
                      </Button>
                    ) : null}
                  </li>
                );
              })}
            </ul>
          )}

          <p className="text-xs text-ink-muted">
            Original dispatch invoices remain immutable. Clicking Download PDF requests a fresh
            5-minute signed link directly from the server without saving signed bearer URLs in
            browser storage.
          </p>
        </div>
      )}
    </SurfaceCard>
  );
}
