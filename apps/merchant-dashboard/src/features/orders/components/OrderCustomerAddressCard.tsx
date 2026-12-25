import type { MerchantOrderDetailResponse } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { formatOrderTimestamp, formatOwnershipLabel } from "../order-format";

export function OrderCustomerAddressCard({
  order,
}: {
  readonly order: MerchantOrderDetailResponse;
}) {
  const isAnonymized =
    Boolean(order.anonymizedAt) ||
    Boolean(order.historicalCustomerExcluded) ||
    order.ownershipType === "ANONYMIZED";
  const contact = order.contact;
  const address = order.shippingAddress;

  return (
    <SurfaceCard
      title="Customer & shipping snapshot"
      description="Contact and delivery details frozen at checkout. Order detail exposes the shipping address only (billing & shipping appear on dispatch invoices)."
    >
      <div className="space-y-4 text-sm">
        <div className="space-y-1.5">
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
              Contact snapshot
            </h3>
            <Badge tone="neutral">{formatOwnershipLabel(order.ownershipType)}</Badge>
            {isAnonymized ? <Badge tone="neutral">Anonymized</Badge> : null}
          </div>
          {isAnonymized ? (
            <p className="text-sm text-ink-muted">
              Customer personal details have been anonymized
              {order.anonymizedAt ? ` (${formatOrderTimestamp(order.anonymizedAt)})` : ""}.
              Financial and tax snapshots remain preserved for compliance.
            </p>
          ) : (
            <dl className="space-y-1">
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Recipient</dt>
                <dd className="font-medium text-ink">
                  {contact?.recipientName ?? address?.recipientName ?? "—"}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Email</dt>
                <dd className="font-mono text-xs text-ink">{contact?.email ?? "—"}</dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Phone</dt>
                <dd className="font-mono text-xs text-ink">
                  {contact?.phone ?? address?.phone ?? "—"}
                </dd>
              </div>
            </dl>
          )}
        </div>

        <div className="border-t border-border pt-3 space-y-1.5">
          <h3 className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
            Shipping address snapshot
          </h3>
          {address ? (
            <address className="not-italic space-y-0.5 text-sm text-ink">
              {address.recipientName ? (
                <p className="font-medium">{address.recipientName}</p>
              ) : null}
              {address.line1 ? <p>{address.line1}</p> : null}
              {address.line2 ? <p>{address.line2}</p> : null}
              <p>
                {[address.city, address.stateCode, address.postalCode].filter(Boolean).join(", ")}
              </p>
              {address.country ? <p className="text-ink-muted">{address.country}</p> : null}
              {address.phone && !isAnonymized ? (
                <p className="font-mono text-xs text-ink-muted">{address.phone}</p>
              ) : null}
            </address>
          ) : (
            <p className="text-sm text-ink-muted">No shipping address snapshot recorded.</p>
          )}
        </div>
      </div>
    </SurfaceCard>
  );
}
