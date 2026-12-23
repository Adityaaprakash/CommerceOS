"use client";

import * as React from "react";
import Link from "next/link";
import { Download, FileText, RefreshCw } from "lucide-react";
import type {
  OrderCreditNoteListResponse,
  OrderInvoiceResponse,
  ShopperOrderDetailResponse,
  ShopperOrderPaymentSummaryResponse,
  ShopperShipmentResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Divider, Heading, Text, formatMinorCurrency } from "@commerceos/ui";
import { formatShopperVariantLabel } from "../../lib/cart/cart-media";
import {
  createBrowserOrdersClient,
  type BrowserOrdersClient,
} from "../../lib/orders/orders-client";
import {
  formatOrderStatusBadge,
  formatOrderTimestamp,
  formatPaymentStatusBadge,
  safeMinor,
  sanitizeSignedDocumentUrl,
} from "../../lib/orders/orders-format";
import { OrderShipmentsSection } from "./OrderShipmentsSection";

export interface OrderDetailViewProps {
  readonly order: ShopperOrderDetailResponse;
  readonly shipments: readonly ShopperShipmentResponse[];
  readonly paymentSummary: ShopperOrderPaymentSummaryResponse | null;
  readonly initialInvoices?: readonly OrderInvoiceResponse[];
  readonly initialCreditNotes?: OrderCreditNoteListResponse | null;
  readonly showFinancialDocuments?: boolean;
  readonly allowLoopbackHttpDownload?: boolean;
  readonly backHref?: string;
  readonly backLabel?: string;
  readonly afterSalesSlot?: React.ReactNode;
  readonly clientFactory?: () => BrowserOrdersClient;
}

export function OrderDetailView({
  order,
  shipments,
  paymentSummary,
  initialInvoices = [],
  initialCreditNotes = null,
  showFinancialDocuments = false,
  allowLoopbackHttpDownload = false,
  backHref = "/account/orders",
  backLabel = "Back to orders",
  afterSalesSlot,
  clientFactory,
}: OrderDetailViewProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserOrdersClient()),
    [clientFactory],
  );
  const [invoices, setInvoices] = React.useState<readonly OrderInvoiceResponse[]>(initialInvoices);
  const [creditNotes, setCreditNotes] = React.useState<OrderCreditNoteListResponse | null>(
    initialCreditNotes,
  );
  const [refreshingDocs, setRefreshingDocs] = React.useState(false);
  const [docError, setDocError] = React.useState<string | null>(null);

  const orderBadge = formatOrderStatusBadge(order.status);
  const paymentBadge = paymentSummary
    ? formatPaymentStatusBadge(paymentSummary.paymentStatus)
    : null;
  const items = order.items ?? [];
  const address = order.deliveryAddress;
  const history = order.statusHistory ?? [];
  const refunds = paymentSummary?.refunds ?? [];
  const creditNoteDocs = creditNotes?.creditNotes ?? [];

  async function refreshFinancialDocs() {
    if (!order.orderId || refreshingDocs) {
      return;
    }
    setRefreshingDocs(true);
    setDocError(null);
    try {
      const [invRes, cnRes] = await Promise.all([
        client.listOrderInvoices(order.orderId),
        client.listOrderCreditNotes(order.orderId),
      ]);
      setInvoices(invRes.items ?? []);
      setCreditNotes(cnRes);
    } catch {
      setDocError("Could not refresh signed document links right now. Please try again.");
    } finally {
      setRefreshingDocs(false);
    }
  }

  return (
    <div className="space-y-6" data-slot="order-detail-view">
      <div className="flex flex-wrap items-start justify-between gap-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <div className="space-y-1">
          <p className="text-lg font-semibold text-ink">{order.orderNumber}</p>
          <Text variant="muted" className="text-xs">
            Placed {formatOrderTimestamp(order.createdAt)} ·{" "}
            {order.paymentMethod === "COD" ? "Cash on Delivery" : "Prepaid"}
          </Text>
          <div className="flex flex-wrap gap-2 pt-2">
            <Badge tone={orderBadge.tone}>Order: {orderBadge.label}</Badge>
            {paymentBadge ? (
              <Badge tone={paymentBadge.tone}>Payment: {paymentBadge.label}</Badge>
            ) : null}
            {order.exceptionFlag ? <Badge tone="danger">Attention needed</Badge> : null}
          </div>
        </div>
        {backHref ? (
          <Button asChild variant="outline" size="sm">
            <Link href={backHref} prefetch={false}>
              {backLabel}
            </Link>
          </Button>
        ) : null}
      </div>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-[minmax(0,1fr)_340px]">
        <div className="min-w-0 space-y-6">
          <section
            aria-labelledby="order-items-heading"
            className="space-y-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
          >
            <Heading as="h2" variant="section" id="order-items-heading">
              Items ordered
            </Heading>
            <ul className="divide-y divide-border">
              {items.map((item, idx) => {
                const addons = item.addons ?? [];
                return (
                  <li key={item.itemId ?? idx} className="space-y-2 py-4 first:pt-0 last:pb-0">
                    <div className="flex flex-wrap items-start justify-between gap-3">
                      <div className="min-w-0 space-y-0.5">
                        <p className="break-words font-medium text-ink">{item.title}</p>
                        <Text variant="muted" className="break-words text-xs">
                          {formatShopperVariantLabel(item.optionSignature)
                            ? `${formatShopperVariantLabel(item.optionSignature)} · `
                            : ""}
                          SKU {item.sku} · Qty {item.orderedQty}
                        </Text>
                        <div className="flex flex-wrap gap-x-3 gap-y-0.5 text-xs text-ink-muted">
                          {(item.shippedQty ?? 0) > 0 ? (
                            <span>Shipped: {item.shippedQty}</span>
                          ) : null}
                          {(item.deliveredQty ?? 0) > 0 ? (
                            <span>Delivered: {item.deliveredQty}</span>
                          ) : null}
                          {(item.cancelledQty ?? 0) > 0 ? (
                            <span>Cancelled: {item.cancelledQty}</span>
                          ) : null}
                          {(item.returnedQty ?? 0) > 0 ? (
                            <span>Returned: {item.returnedQty}</span>
                          ) : null}
                          {(item.refundedQty ?? 0) > 0 ? (
                            <span>Refunded: {item.refundedQty}</span>
                          ) : null}
                        </div>
                      </div>
                      <span className="shrink-0 text-sm font-medium text-ink tabular-nums">
                        {formatMinorCurrency(safeMinor(item.lineTotalPaise), "INR")}
                      </span>
                    </div>

                    {addons.length > 0 ? (
                      <ul className="space-y-1 pl-3 text-xs text-ink-muted">
                        {addons.map((addon, aIdx) => (
                          <li key={addon.addonId ?? aIdx} className="break-words">
                            <span className="font-medium text-ink">{addon.label}:</span>{" "}
                            {addon.inputValue}
                            {safeMinor(addon.pricePaise) > 0
                              ? ` (+${formatMinorCurrency(safeMinor(addon.pricePaise), "INR")})`
                              : ""}
                          </li>
                        ))}
                      </ul>
                    ) : null}
                  </li>
                );
              })}
            </ul>
          </section>

          <OrderShipmentsSection shipments={shipments} orderItems={items} />

          {afterSalesSlot}

          {history.length > 0 ? (
            <section
              aria-labelledby="order-history-heading"
              className="space-y-3 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
            >
              <Heading as="h2" variant="section" id="order-history-heading">
                Order timeline
              </Heading>
              <ol className="space-y-2 text-xs">
                {history.map((ev, idx) => {
                  const evBadge = formatOrderStatusBadge(ev.newStatus);
                  return (
                    <li
                      key={`${ev.occurredAt}-${idx}`}
                      className="flex flex-wrap items-start justify-between gap-2"
                    >
                      <div className="min-w-0">
                        <span className="font-medium text-ink">{evBadge.label}</span>
                        {ev.reason ? <span className="text-ink-muted"> — {ev.reason}</span> : null}
                      </div>
                      <span className="shrink-0 text-ink-muted">
                        {formatOrderTimestamp(ev.occurredAt)}
                      </span>
                    </li>
                  );
                })}
              </ol>
            </section>
          ) : null}
        </div>

        <aside className="space-y-6">
          <section
            aria-labelledby="order-payment-summary-heading"
            className="space-y-3 rounded-[8px] border border-border bg-surface p-5"
          >
            <Heading as="h2" variant="section" id="order-payment-summary-heading">
              Amount summary
            </Heading>
            <dl className="space-y-2 text-sm">
              <div className="flex justify-between gap-2">
                <dt className="text-ink-muted">Subtotal</dt>
                <dd className="tabular-nums text-ink">
                  {formatMinorCurrency(safeMinor(order.subtotalPaise), "INR")}
                </dd>
              </div>
              {safeMinor(order.discountPaise) > 0 ? (
                <div className="flex justify-between gap-2 text-success">
                  <dt>Discount {order.couponCode ? `(${order.couponCode})` : ""}</dt>
                  <dd className="tabular-nums">
                    −{formatMinorCurrency(safeMinor(order.discountPaise), "INR")}
                  </dd>
                </div>
              ) : null}
              <div className="flex justify-between gap-2">
                <dt className="text-ink-muted">Shipping</dt>
                <dd className="tabular-nums text-ink">
                  {safeMinor(order.shippingPaise) === 0
                    ? "Free"
                    : formatMinorCurrency(safeMinor(order.shippingPaise), "INR")}
                </dd>
              </div>
              {safeMinor(order.shippingDiscountPaise) > 0 ? (
                <div className="flex justify-between gap-2 text-success">
                  <dt>Shipping discount</dt>
                  <dd className="tabular-nums">
                    −{formatMinorCurrency(safeMinor(order.shippingDiscountPaise), "INR")}
                  </dd>
                </div>
              ) : null}
              {safeMinor(order.codFeePaise) > 0 ? (
                <div className="flex justify-between gap-2">
                  <dt className="text-ink-muted">COD handling fee</dt>
                  <dd className="tabular-nums text-ink">
                    {formatMinorCurrency(safeMinor(order.codFeePaise), "INR")}
                  </dd>
                </div>
              ) : null}
              {safeMinor(order.taxPaise) > 0 ? (
                <>
                  {safeMinor(order.cgstPaise) > 0 ? (
                    <div className="flex justify-between gap-2 text-xs text-ink-muted">
                      <dt>CGST</dt>
                      <dd className="tabular-nums">
                        {formatMinorCurrency(safeMinor(order.cgstPaise), "INR")}
                      </dd>
                    </div>
                  ) : null}
                  {safeMinor(order.sgstPaise) > 0 ? (
                    <div className="flex justify-between gap-2 text-xs text-ink-muted">
                      <dt>SGST</dt>
                      <dd className="tabular-nums">
                        {formatMinorCurrency(safeMinor(order.sgstPaise), "INR")}
                      </dd>
                    </div>
                  ) : null}
                  {safeMinor(order.utgstPaise) > 0 ? (
                    <div className="flex justify-between gap-2 text-xs text-ink-muted">
                      <dt>UTGST</dt>
                      <dd className="tabular-nums">
                        {formatMinorCurrency(safeMinor(order.utgstPaise), "INR")}
                      </dd>
                    </div>
                  ) : null}
                  {safeMinor(order.igstPaise) > 0 ? (
                    <div className="flex justify-between gap-2 text-xs text-ink-muted">
                      <dt>IGST</dt>
                      <dd className="tabular-nums">
                        {formatMinorCurrency(safeMinor(order.igstPaise), "INR")}
                      </dd>
                    </div>
                  ) : null}
                </>
              ) : null}
              <Divider />
              <div className="flex justify-between gap-2 font-semibold text-ink">
                <dt>Grand total</dt>
                <dd className="tabular-nums">
                  {formatMinorCurrency(safeMinor(order.grandTotalPaise), "INR")}
                </dd>
              </div>
            </dl>

            {paymentSummary ? (
              <div className="space-y-2 border-t border-border pt-3 text-xs">
                {safeMinor(paymentSummary.capturedAmountPaise) > 0 ? (
                  <div className="flex justify-between">
                    <span className="text-ink-muted">Confirmed paid</span>
                    <span className="font-medium tabular-nums text-ink">
                      {formatMinorCurrency(safeMinor(paymentSummary.capturedAmountPaise), "INR")}
                    </span>
                  </div>
                ) : null}
                {paymentSummary.codExpectedAmountPaise !== undefined &&
                paymentSummary.codExpectedAmountPaise !== null ? (
                  <div className="flex justify-between">
                    <span className="text-ink-muted">COD payable</span>
                    <span className="font-medium tabular-nums text-ink">
                      {formatMinorCurrency(safeMinor(paymentSummary.codExpectedAmountPaise), "INR")}
                    </span>
                  </div>
                ) : null}
                {safeMinor(paymentSummary.pendingRefundAmountPaise) > 0 ? (
                  <div className="flex justify-between text-warning">
                    <span>Refund pending</span>
                    <span className="font-medium tabular-nums">
                      {formatMinorCurrency(
                        safeMinor(paymentSummary.pendingRefundAmountPaise),
                        "INR",
                      )}
                    </span>
                  </div>
                ) : null}
                {safeMinor(paymentSummary.refundedAmountPaise) > 0 ? (
                  <div className="flex justify-between text-ink">
                    <span>Confirmed refunded</span>
                    <span className="font-medium tabular-nums">
                      {formatMinorCurrency(safeMinor(paymentSummary.refundedAmountPaise), "INR")}
                    </span>
                  </div>
                ) : null}
              </div>
            ) : null}

            {refunds.length > 0 ? (
              <div className="space-y-2 border-t border-border pt-3" data-slot="order-refunds-list">
                <Text variant="caption" className="text-ink-muted">
                  Refund records
                </Text>
                <ul className="space-y-2 text-xs">
                  {refunds.map((rf) => (
                    <li
                      key={rf.id}
                      className="rounded-[6px] border border-border bg-surface-subtle p-2.5"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="font-medium tabular-nums text-ink">
                          {formatMinorCurrency(safeMinor(rf.amountPaise), "INR")}
                        </span>
                        <Badge
                          tone={
                            rf.status === "SUCCEEDED"
                              ? "success"
                              : rf.status === "FAILED"
                                ? "danger"
                                : "warning"
                          }
                        >
                          {rf.status === "SUCCEEDED"
                            ? "Refunded"
                            : rf.status === "FAILED"
                              ? "Failed"
                              : "Pending"}
                        </Badge>
                      </div>
                      {rf.reference ? (
                        <p className="mt-1 break-all text-ink-muted">Ref: {rf.reference}</p>
                      ) : null}
                    </li>
                  ))}
                </ul>
              </div>
            ) : null}
          </section>

          {address ? (
            <section
              aria-labelledby="order-address-heading"
              className="space-y-2 rounded-[8px] border border-border bg-surface p-5"
            >
              <Heading as="h2" variant="section" id="order-address-heading">
                Delivery address
              </Heading>
              <address className="not-italic text-sm leading-relaxed text-ink-muted">
                <p className="font-medium text-ink">{address.recipientName}</p>
                <p>{address.line1}</p>
                {address.line2 ? <p>{address.line2}</p> : null}
                <p>
                  {address.city}, {address.stateCode} {address.postalCode}
                </p>
                <p>{address.country || "IN"}</p>
                {address.phone ? <p className="mt-1">Mobile: {address.phone}</p> : null}
              </address>
            </section>
          ) : null}

          {showFinancialDocuments ? (
            <section
              aria-labelledby="order-documents-heading"
              data-slot="order-documents-section"
              className="space-y-3 rounded-[8px] border border-border bg-surface p-5"
            >
              <div className="flex items-center justify-between gap-2">
                <Heading as="h2" variant="section" id="order-documents-heading">
                  Invoices &amp; credit notes
                </Heading>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  loading={refreshingDocs}
                  loadingText="Refreshing"
                  onClick={refreshFinancialDocs}
                  aria-label="Refresh document download links"
                >
                  <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                </Button>
              </div>

              {docError ? <Alert tone="warning">{docError}</Alert> : null}

              {invoices.length === 0 && creditNoteDocs.length === 0 ? (
                <Text variant="muted" className="text-xs">
                  Invoices are generated when shipments are dispatched. No financial documents are
                  available yet.
                </Text>
              ) : (
                <ul className="space-y-2 text-xs">
                  {invoices.map((inv) => {
                    const dlUrl = sanitizeSignedDocumentUrl(
                      inv.downloadUrl,
                      allowLoopbackHttpDownload,
                    );
                    return (
                      <li
                        key={inv.id}
                        data-slot="order-invoice-item"
                        className="flex flex-col gap-2 rounded-[6px] border border-border bg-surface-subtle p-3"
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div className="flex items-center gap-1.5 font-medium text-ink">
                            <FileText className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
                            <span>{inv.invoiceNumber}</span>
                          </div>
                          <span className="tabular-nums text-ink">
                            {formatMinorCurrency(safeMinor(inv.grandTotalPaise), "INR")}
                          </span>
                        </div>
                        {dlUrl && inv.pdfStatus === "READY" ? (
                          <Button asChild variant="outline" size="sm" className="w-full">
                            <a href={dlUrl} target="_blank" rel="noopener noreferrer">
                              <Download className="h-3.5 w-3.5" aria-hidden="true" />
                              <span>Download invoice PDF</span>
                            </a>
                          </Button>
                        ) : (
                          <Text variant="muted" className="text-xs">
                            PDF {inv.pdfStatus === "FAILED" ? "temporarily unavailable" : "pending"}
                            . Use refresh to retry.
                          </Text>
                        )}
                      </li>
                    );
                  })}

                  {creditNoteDocs.map((cn) => {
                    const dlUrl = sanitizeSignedDocumentUrl(
                      cn.downloadUrl,
                      allowLoopbackHttpDownload,
                    );
                    return (
                      <li
                        key={cn.id}
                        data-slot="order-credit-note-item"
                        className="flex flex-col gap-2 rounded-[6px] border border-border bg-surface-subtle p-3"
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div className="space-y-0.5">
                            <p className="font-medium text-ink">Credit note {cn.invoiceNumber}</p>
                          </div>
                          <span className="tabular-nums text-ink">
                            {formatMinorCurrency(safeMinor(cn.grandTotalPaise), "INR")}
                          </span>
                        </div>
                        {dlUrl && cn.pdfStatus === "READY" ? (
                          <Button asChild variant="outline" size="sm" className="w-full">
                            <a href={dlUrl} target="_blank" rel="noopener noreferrer">
                              <Download className="h-3.5 w-3.5" aria-hidden="true" />
                              <span>Download credit note PDF</span>
                            </a>
                          </Button>
                        ) : (
                          <Text variant="muted" className="text-xs">
                            PDF {cn.pdfStatus === "FAILED" ? "temporarily unavailable" : "pending"}.
                          </Text>
                        )}
                      </li>
                    );
                  })}
                </ul>
              )}
              <Text variant="muted" className="text-[11px]">
                Download links are private and expire after 5 minutes.
              </Text>
            </section>
          ) : null}
        </aside>
      </div>
    </div>
  );
}
