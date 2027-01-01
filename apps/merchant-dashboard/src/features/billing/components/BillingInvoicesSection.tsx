import type { BillingInvoiceView } from "@commerceos/api-client";
import { Download } from "lucide-react";
import { Badge, Button, EmptyState, ErrorState, Skeleton } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  formatBillingPeriod,
  formatBillingTimestamp,
  formatInrPaise,
  formatInvoiceState,
  formatTaxRateBps,
} from "../billing-format";

export interface BillingInvoicesSectionProps {
  readonly invoices: readonly BillingInvoiceView[];
  readonly loading: boolean;
  readonly errorMessage: string | null;
  readonly downloadingInvoiceId: string | null;
  readonly onRetry: () => void;
  readonly onDownload: (invoice: BillingInvoiceView) => void;
}

export function BillingInvoicesSection({
  invoices,
  loading,
  errorMessage,
  downloadingInvoiceId,
  onRetry,
  onDownload,
}: BillingInvoicesSectionProps) {
  return (
    <SurfaceCard
      title="SaaS billing invoices"
      description="Immutable platform subscription invoices stored in private storage. Download links are short-lived and never cached in browser storage."
    >
      {loading ? (
        <div className="space-y-3" aria-label="Loading billing invoices">
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-10 w-full" />
          <Skeleton className="h-10 w-full" />
        </div>
      ) : errorMessage ? (
        <ErrorState
          title="Could not load billing invoices"
          description={errorMessage}
          action={
            <Button variant="secondary" size="sm" onClick={onRetry}>
              Retry
            </Button>
          }
        />
      ) : invoices.length === 0 ? (
        <EmptyState
          title="No SaaS billing invoices issued yet"
          description="Invoices are issued automatically after verified recurring payments settle. Trial workspaces do not have paid invoices."
        />
      ) : (
        <div
          role="region"
          aria-label="SaaS billing invoices table"
          tabIndex={0}
          className="w-full overflow-x-auto rounded-[6px] border border-border focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
        >
          <table className="w-full min-w-[760px] border-collapse text-left text-sm">
            <caption className="sr-only">
              Immutable SaaS subscription billing invoices for this workspace
            </caption>
            <thead className="border-b border-border bg-surface-subtle text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-muted">
              <tr>
                <th scope="col" className="px-4 py-3">
                  Invoice
                </th>
                <th scope="col" className="px-4 py-3">
                  Issued
                </th>
                <th scope="col" className="px-4 py-3">
                  Cycle period
                </th>
                <th scope="col" className="px-4 py-3 text-right">
                  Base
                </th>
                <th scope="col" className="px-4 py-3 text-right">
                  GST
                </th>
                <th scope="col" className="px-4 py-3 text-right">
                  Total
                </th>
                <th scope="col" className="px-4 py-3">
                  Status
                </th>
                <th scope="col" className="px-4 py-3 text-right">
                  PDF
                </th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border bg-surface">
              {invoices.map((invoice) => {
                const stateMeta = formatInvoiceState(invoice.state);
                const isDownloading = Boolean(invoice.id && downloadingInvoiceId === invoice.id);
                const taxBreakdown = buildTaxBreakdown(invoice);
                return (
                  <tr key={invoice.id ?? invoice.invoiceNumber} className="align-top">
                    <td className="px-4 py-3">
                      <p className="whitespace-nowrap font-mono text-xs font-semibold text-ink">
                        {invoice.invoiceNumber ?? "—"}
                      </p>
                      <p className="mt-0.5 whitespace-nowrap text-xs text-ink-muted">
                        {invoice.planCode ?? "Plan"}
                        {invoice.planVersion ? ` v${invoice.planVersion}` : ""}
                        {invoice.fiscalSeries ? ` · ${invoice.fiscalSeries}` : ""}
                      </p>
                      {invoice.gstProvisional ? (
                        <div className="mt-1">
                          <Badge tone="warning" className="whitespace-nowrap">
                            Provisional (R-05)
                          </Badge>
                        </div>
                      ) : null}
                    </td>
                    <td className="px-4 py-3 text-xs text-ink-muted">
                      {formatBillingTimestamp(invoice.issuedAt)}
                    </td>
                    <td className="px-4 py-3 text-xs text-ink-muted">
                      {formatBillingPeriod(invoice.periodStart, invoice.periodEnd)}
                    </td>
                    <td className="cos-tabular px-4 py-3 text-right text-xs text-ink">
                      {formatInrPaise(invoice.baseAmountPaise, invoice.currency)}
                    </td>
                    <td className="cos-tabular px-4 py-3 text-right text-xs text-ink">
                      <div>{formatInrPaise(invoice.taxPaise, invoice.currency)}</div>
                      <div className="mt-0.5 text-[11px] text-ink-muted">{taxBreakdown}</div>
                    </td>
                    <td className="cos-tabular px-4 py-3 text-right text-xs font-semibold text-ink">
                      {formatInrPaise(invoice.totalAmountPaise, invoice.currency)}
                    </td>
                    <td className="px-4 py-3">
                      <Badge tone={stateMeta.tone}>{stateMeta.label}</Badge>
                    </td>
                    <td className="px-4 py-3 text-right">
                      {invoice.pdfAvailable && invoice.id ? (
                        <Button
                          variant="secondary"
                          size="sm"
                          loading={isDownloading}
                          disabled={Boolean(downloadingInvoiceId)}
                          onClick={() => onDownload(invoice)}
                          aria-label={`Download PDF for invoice ${invoice.invoiceNumber ?? invoice.id}`}
                        >
                          <Download className="h-3.5 w-3.5" aria-hidden="true" />
                          Download
                        </Button>
                      ) : (
                        <span className="text-xs text-ink-muted">Unavailable</span>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </SurfaceCard>
  );
}

function buildTaxBreakdown(invoice: BillingInvoiceView): string {
  const rateLabel = formatTaxRateBps(invoice.taxRateBps, Boolean(invoice.gstProvisional));
  if ((invoice.supplyType ?? "").toUpperCase() === "INTRA_STATE") {
    return `${rateLabel} · CGST ${formatInrPaise(invoice.cgstPaise, invoice.currency)} + SGST ${formatInrPaise(invoice.sgstPaise, invoice.currency)}`;
  }
  if ((invoice.supplyType ?? "").toUpperCase() === "INTER_STATE") {
    return `${rateLabel} · IGST ${formatInrPaise(invoice.igstPaise, invoice.currency)}`;
  }
  return rateLabel;
}
