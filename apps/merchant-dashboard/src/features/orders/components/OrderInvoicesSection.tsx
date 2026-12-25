import { useState } from "react";
import { Download, RefreshCw } from "lucide-react";
import type { OrderInvoiceResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { getInvoiceById } from "../api/orders-api";
import {
  formatOrderMoney,
  formatOrderTimestamp,
  getSafeInvoiceDownloadHref,
} from "../order-format";

function getPdfStatusTone(
  status: OrderInvoiceResponse["pdfStatus"],
): "success" | "warning" | "danger" | "neutral" {
  if (status === "READY") return "success";
  if (status === "PENDING") return "warning";
  if (status === "FAILED") return "danger";
  return "neutral";
}

function formatDocumentKind(kind: string | undefined): string {
  if (kind === "TAX_INVOICE") return "Tax invoice";
  if (kind === "BILL_OF_SUPPLY") return "Bill of supply";
  if (kind === "COMPOSITION_BILL_OF_SUPPLY") return "Composition bill of supply";
  if (kind === "CREDIT_NOTE") return "Credit note";
  return kind ? kind.replaceAll("_", " ") : "Invoice";
}

export function OrderInvoicesSection({
  canViewFinancials,
  invoices,
  isLoading,
  isError,
  error,
  onRetry,
}: {
  readonly canViewFinancials: boolean;
  readonly invoices: readonly OrderInvoiceResponse[];
  readonly isLoading: boolean;
  readonly isError: boolean;
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  const { apiClient, config } = useMerchantRuntime();
  const [downloadingId, setDownloadingId] = useState<string | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);

  async function handleDownload(invoiceId: string) {
    if (downloadingId) return;
    setDownloadingId(invoiceId);
    setDownloadError(null);
    try {
      const fresh = await getInvoiceById(apiClient, invoiceId);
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
            ? "Invoice PDF is still being generated. Retry shortly."
            : fresh.pdfStatus === "FAILED"
              ? "Invoice PDF rendering failed on the server. Retry or contact support."
              : "A valid short-lived download URL was not returned for this invoice.",
        );
        return;
      }
      // Open signed URL immediately without storing it in React state or browser storage
      window.open(href, "_blank", "noopener,noreferrer");
    } catch (caught) {
      setDownloadError(getMerchantErrorMessage(caught));
    } finally {
      setDownloadingId(null);
    }
  }

  return (
    <SurfaceCard
      title="Dispatch invoices"
      description="Sequential ADR-009 invoices generated atomically upon shipment dispatch. Short-lived signed PDF URLs expire after 5 minutes and cannot be revoked early."
    >
      {!canViewFinancials ? (
        <Alert tone="info" title="Invoices restricted">
          Viewing or downloading dispatch invoices requires ORDER_VIEW permission. Fulfilment roles
          do not access invoice PDFs.
        </Alert>
      ) : isLoading ? (
        <div className="space-y-2">
          <Skeleton className="h-12 w-full" />
        </div>
      ) : isError ? (
        <Alert
          tone="danger"
          title="Unable to load invoices"
          action={
            <Button variant="outline" size="sm" onClick={onRetry}>
              <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
              Retry
            </Button>
          }
        >
          {getMerchantErrorMessage(error)}
        </Alert>
      ) : invoices.length === 0 ? (
        <p className="text-sm text-ink-muted">
          No invoices issued yet. Invoices are issued sequentially when a packed shipment is
          dispatched (never at checkout or packing).
        </p>
      ) : (
        <div className="space-y-3">
          {downloadError ? (
            <Alert tone="danger" title="Invoice download unavailable">
              {downloadError}
            </Alert>
          ) : null}
          <ul className="space-y-3">
            {invoices.map((inv) => {
              const currency = inv.currency ?? "INR";
              const taxComponents = [
                inv.cgstPaise ? `CGST ${formatOrderMoney(inv.cgstPaise, currency)}` : null,
                inv.sgstPaise ? `SGST ${formatOrderMoney(inv.sgstPaise, currency)}` : null,
                inv.utgstPaise ? `UTGST ${formatOrderMoney(inv.utgstPaise, currency)}` : null,
                inv.igstPaise ? `IGST ${formatOrderMoney(inv.igstPaise, currency)}` : null,
              ]
                .filter(Boolean)
                .join(" · ");

              return (
                <li
                  key={inv.id ?? inv.invoiceNumber}
                  className="flex flex-col gap-3 rounded-[8px] border border-border bg-surface p-4 sm:flex-row sm:items-center sm:justify-between"
                >
                  <div className="min-w-0 space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-mono text-sm font-semibold text-ink">
                        {inv.invoiceNumber ?? "Invoice"}
                      </span>
                      <Badge tone="neutral">{formatDocumentKind(inv.documentKind)}</Badge>
                      <Badge tone={getPdfStatusTone(inv.pdfStatus)}>
                        PDF: {inv.pdfStatus ?? "UNKNOWN"}
                      </Badge>
                      {inv.fiscalSeries ? (
                        <Badge tone="neutral">Series {inv.fiscalSeries}</Badge>
                      ) : null}
                    </div>
                    <p className="text-xs text-ink-muted">
                      Issued {formatOrderTimestamp(inv.issuedAt)}
                      {inv.placeOfSupplyStateCode ? ` · PoS: ${inv.placeOfSupplyStateCode}` : ""}
                      {inv.shipmentId ? ` · Shipment: ${inv.shipmentId.slice(0, 8)}` : ""}
                    </p>
                    <p className="text-xs text-ink-muted font-mono tabular-nums">
                      Taxable {formatOrderMoney(inv.taxablePaise, currency)} · Tax{" "}
                      {formatOrderMoney(inv.taxPaise, currency)}
                      {taxComponents ? ` (${taxComponents})` : ""} · Total{" "}
                      <span className="font-semibold text-ink">
                        {formatOrderMoney(inv.grandTotalPaise, currency)}
                      </span>
                    </p>
                  </div>
                  {inv.id ? (
                    <Button
                      variant="outline"
                      size="sm"
                      className="shrink-0"
                      loading={downloadingId === inv.id}
                      disabled={Boolean(downloadingId) && downloadingId !== inv.id}
                      onClick={() => void handleDownload(inv.id!)}
                    >
                      <Download className="h-4 w-4" aria-hidden="true" />
                      Download PDF
                    </Button>
                  ) : null}
                </li>
              );
            })}
          </ul>
          <p className="text-xs text-ink-muted">
            Clicking Download PDF requests a fresh 5-minute signed link directly from the server and
            audits access. Signed bearer links are never saved in browser storage.
          </p>
        </div>
      )}
    </SurfaceCard>
  );
}
