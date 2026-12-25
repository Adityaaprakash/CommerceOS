import type { MerchantOrderAddonView, MerchantOrderLineView } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { DataTableContainer, DataTableHeaderCell } from "../../../components/tables/DataTable";
import { computeRemainingUnshippedQty, formatGstRateBps, formatOrderMoney } from "../order-format";

function AddonSnapshotList({
  addons,
  currency,
}: {
  readonly addons: readonly MerchantOrderAddonView[];
  readonly currency: string;
}) {
  if (addons.length === 0) return null;
  return (
    <ul className="mt-2 space-y-1 border-l-2 border-border pl-3 text-xs text-ink-muted">
      {addons.map((addon, idx) => (
        <li key={addon.addonId ?? `${addon.addonCode ?? "addon"}-${idx}`} className="space-y-0.5">
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="font-medium text-ink">
              {addon.label ?? addon.addonCode ?? "Add-on"}
            </span>
            {addon.type ? <Badge tone="neutral">{addon.type.replaceAll("_", " ")}</Badge> : null}
            {typeof addon.pricePaise === "number" && addon.pricePaise > 0 ? (
              <span className="font-mono tabular-nums">
                +{formatOrderMoney(addon.pricePaise, currency)}
              </span>
            ) : null}
          </div>
          <div className="flex flex-wrap items-center gap-2">
            {addon.inputValue !== undefined && addon.inputValue !== "" ? (
              <span>
                Value: <span className="font-mono font-medium text-ink">{addon.inputValue}</span>
              </span>
            ) : null}
            {addon.type === "OPTION_COMPONENT" ? (
              <span className="tabular-nums">
                Component units/item: {addon.componentUnitsPerItem ?? 1}
                {typeof addon.quantity === "number" ? ` (total ${addon.quantity})` : ""}
              </span>
            ) : null}
          </div>
        </li>
      ))}
    </ul>
  );
}

export function OrderItemsSection({
  items,
  currency = "INR",
}: {
  readonly items: readonly MerchantOrderLineView[];
  readonly currency?: string;
}) {
  return (
    <SurfaceCard
      title="Ordered items"
      description="Immutable product, variant, SKU, tax, quantity, and customization snapshots recorded at checkout."
    >
      {items.length === 0 ? (
        <p className="text-sm text-ink-muted">No line items recorded for this order.</p>
      ) : (
        <DataTableContainer caption="Order line items snapshot">
          <thead>
            <tr>
              <DataTableHeaderCell className="px-3">Item &amp; snapshot</DataTableHeaderCell>
              <DataTableHeaderCell className="px-3">Tax</DataTableHeaderCell>
              <DataTableHeaderCell align="right" className="px-3">
                Unit price
              </DataTableHeaderCell>
              <DataTableHeaderCell align="right" className="px-3">
                Quantities
              </DataTableHeaderCell>
              <DataTableHeaderCell align="right" className="px-3">
                Discount
              </DataTableHeaderCell>
              <DataTableHeaderCell align="right" className="px-3">
                Line total
              </DataTableHeaderCell>
            </tr>
          </thead>
          <tbody>
            {items.map((item) => {
              const remaining = computeRemainingUnshippedQty(item);
              const taxTotal =
                (item.cgstPaise ?? 0) +
                (item.sgstPaise ?? 0) +
                (item.utgstPaise ?? 0) +
                (item.igstPaise ?? 0);
              return (
                <tr
                  key={item.itemId ?? item.sku}
                  className="border-b border-border last:border-b-0 align-top"
                >
                  <td className="px-3 py-3 text-sm">
                    <div className="min-w-[200px] space-y-1">
                      <p className="font-medium text-ink">{item.title ?? "Untitled item"}</p>
                      <div className="flex flex-wrap items-center gap-2 text-xs text-ink-muted">
                        <span className="font-mono">{item.sku ?? "—"}</span>
                        {item.optionSignature ? <span>{item.optionSignature}</span> : null}
                        {item.codAllowed === false ? (
                          <Badge tone="neutral">Prepaid only</Badge>
                        ) : null}
                      </div>
                      <AddonSnapshotList addons={item.addons ?? []} currency={currency} />
                    </div>
                  </td>
                  <td className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted">
                    <div className="space-y-0.5">
                      <p className="font-medium text-ink">
                        {formatGstRateBps(item.gstRateBps)} GST
                      </p>
                      {item.hsnCode ? <p className="font-mono">HSN {item.hsnCode}</p> : null}
                      {item.taxClass ? <p>{item.taxClass.replaceAll("_", " ")}</p> : null}
                      <p className="font-mono tabular-nums">
                        {formatOrderMoney(taxTotal, currency)}
                      </p>
                    </div>
                  </td>
                  <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink-muted">
                    <div>
                      <p className="text-ink">
                        {formatOrderMoney(item.configuredUnitPricePaise, currency)}
                      </p>
                      {(item.addonUnitTotalPaise ?? 0) > 0 ? (
                        <p className="text-xs text-ink-muted">
                          Base {formatOrderMoney(item.unitPricePaise, currency)} +{" "}
                          {formatOrderMoney(item.addonUnitTotalPaise, currency)}
                        </p>
                      ) : null}
                    </div>
                  </td>
                  <td className="whitespace-nowrap px-3 py-3 text-right text-xs tabular-nums">
                    <dl className="space-y-0.5">
                      <div className="flex justify-end gap-2">
                        <dt className="text-ink-muted">Ordered</dt>
                        <dd className="font-semibold text-ink">{item.orderedQty ?? 0}</dd>
                      </div>
                      <div className="flex justify-end gap-2">
                        <dt className="text-ink-muted">Allocated</dt>
                        <dd className="text-ink">{item.allocatedQty ?? 0}</dd>
                      </div>
                      <div className="flex justify-end gap-2">
                        <dt className="text-ink-muted">Shipped</dt>
                        <dd className="text-ink">{item.shippedQty ?? 0}</dd>
                      </div>
                      <div className="flex justify-end gap-2">
                        <dt className="text-ink-muted">Delivered</dt>
                        <dd className="text-ink">{item.deliveredQty ?? 0}</dd>
                      </div>
                      <div className="flex justify-end gap-2">
                        <dt className="text-ink-muted">Unshipped</dt>
                        <dd className="font-medium text-ink">{remaining}</dd>
                      </div>
                      {(item.cancelledQty ?? 0) > 0 ? (
                        <div className="flex justify-end gap-2">
                          <dt className="text-ink-muted">Cancelled</dt>
                          <dd className="text-danger">{item.cancelledQty}</dd>
                        </div>
                      ) : null}
                      {(item.returnedQty ?? 0) > 0 ? (
                        <div className="flex justify-end gap-2">
                          <dt className="text-ink-muted">Returned</dt>
                          <dd className="text-ink">{item.returnedQty}</dd>
                        </div>
                      ) : null}
                      {(item.replacementQty ?? 0) > 0 ? (
                        <div className="flex justify-end gap-2">
                          <dt className="text-ink-muted">Replacement</dt>
                          <dd className="text-ink">{item.replacementQty}</dd>
                        </div>
                      ) : null}
                      {(item.refundedQty ?? 0) > 0 ? (
                        <div className="flex justify-end gap-2">
                          <dt className="text-ink-muted">Refunded</dt>
                          <dd className="text-ink">{item.refundedQty}</dd>
                        </div>
                      ) : null}
                    </dl>
                  </td>
                  <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink-muted">
                    {(item.discountPaise ?? 0) > 0
                      ? `−${formatOrderMoney(item.discountPaise, currency)}`
                      : formatOrderMoney(0, currency)}
                  </td>
                  <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] font-semibold tabular-nums text-ink">
                    {formatOrderMoney(item.lineTotalPaise, currency)}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </DataTableContainer>
      )}
    </SurfaceCard>
  );
}
