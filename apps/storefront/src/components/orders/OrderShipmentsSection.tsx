"use client";

import * as React from "react";
import { ExternalLink, Truck } from "lucide-react";
import type { ShopperOrderLineView, ShopperShipmentResponse } from "@commerceos/api-client";
import { Badge, Button, Heading, Text } from "@commerceos/ui";
import {
  formatOrderTimestamp,
  formatShipmentStateBadge,
  sanitizeExternalHttpsUrl,
} from "../../lib/orders/orders-format";

export interface OrderShipmentsSectionProps {
  readonly shipments: readonly ShopperShipmentResponse[];
  readonly orderItems: readonly ShopperOrderLineView[];
}

export function OrderShipmentsSection({
  shipments,
  orderItems,
}: OrderShipmentsSectionProps): React.JSX.Element {
  const itemById = React.useMemo(() => {
    const map = new Map<string, ShopperOrderLineView>();
    for (const item of orderItems) {
      if (item.itemId) {
        map.set(item.itemId, item);
      }
    }
    return map;
  }, [orderItems]);

  return (
    <section
      aria-labelledby="order-shipments-heading"
      data-slot="order-shipments-section"
      className="space-y-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
    >
      <div className="flex items-center justify-between gap-2 border-b border-border pb-3">
        <Heading as="h2" variant="section" id="order-shipments-heading">
          Shipments &amp; tracking
        </Heading>
        {shipments.length > 1 ? (
          <Badge tone="neutral">{shipments.length} split shipments</Badge>
        ) : null}
      </div>

      {shipments.length === 0 ? (
        <div className="flex items-start gap-3 text-sm text-ink-muted">
          <Truck className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
          <p>No shipment has been created yet. Tracking updates will appear once dispatched.</p>
        </div>
      ) : (
        <div className="space-y-4">
          {shipments.map((shipment, idx) => {
            const badge = formatShipmentStateBadge(shipment.state);
            const safeUrl = sanitizeExternalHttpsUrl(shipment.trackingUrl);
            const events = shipment.trackingEvents ?? [];
            const shippedItems = shipment.items ?? [];
            return (
              <article
                key={shipment.id ?? idx}
                data-slot="order-shipment-card"
                className="space-y-3 rounded-[6px] border border-border bg-surface-subtle p-4"
              >
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="space-y-0.5">
                    <p className="text-sm font-semibold text-ink">
                      {shipments.length > 1 ? `Shipment ${idx + 1}` : "Shipment"}
                      {shipment.carrier ? ` · ${shipment.carrier}` : ""}
                    </p>
                    <Text variant="muted" className="text-xs">
                      {shipment.trackingNumber
                        ? `AWB / Tracking: ${shipment.trackingNumber}`
                        : "Tracking number pending"}
                      {shipment.invoiceNumber ? ` · Invoice ${shipment.invoiceNumber}` : ""}
                    </Text>
                  </div>
                  <Badge tone={badge.tone}>{badge.label}</Badge>
                </div>

                {shippedItems.length > 0 ? (
                  <ul className="space-y-1 text-xs text-ink-muted">
                    {shippedItems.map((si, sIdx) => {
                      const matched = si.orderItemId ? itemById.get(si.orderItemId) : undefined;
                      return (
                        <li key={`${shipment.id}-${si.orderItemId ?? sIdx}`}>
                          {matched?.title ?? "Order item"}
                          {matched?.sku ? ` (${matched.sku})` : ""} × {si.quantity}
                        </li>
                      );
                    })}
                  </ul>
                ) : null}

                <div className="flex flex-wrap gap-x-4 gap-y-1 text-xs text-ink-muted">
                  {shipment.packedAt ? (
                    <span>Packed: {formatOrderTimestamp(shipment.packedAt)}</span>
                  ) : null}
                  {shipment.shippedAt ? (
                    <span>Dispatched: {formatOrderTimestamp(shipment.shippedAt)}</span>
                  ) : null}
                  {shipment.deliveredAt ? (
                    <span>Delivered: {formatOrderTimestamp(shipment.deliveredAt)}</span>
                  ) : null}
                </div>

                {safeUrl ? (
                  <div>
                    <Button asChild variant="outline" size="sm">
                      <a href={safeUrl} target="_blank" rel="noopener noreferrer">
                        <span>Track with courier</span>
                        <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
                      </a>
                    </Button>
                  </div>
                ) : null}

                {events.length > 0 ? (
                  <ol className="space-y-2 border-t border-border pt-3 text-xs">
                    {events.map((ev, eIdx) => {
                      const evBadge = formatShipmentStateBadge(ev.mappedState);
                      return (
                        <li
                          key={`${shipment.id}-ev-${eIdx}`}
                          className="flex flex-wrap items-start justify-between gap-2"
                        >
                          <div className="min-w-0">
                            <span className="font-medium text-ink">{evBadge.label}</span>
                            {ev.activitySummary ? (
                              <span className="text-ink-muted"> — {ev.activitySummary}</span>
                            ) : null}
                          </div>
                          <span className="shrink-0 text-ink-muted">
                            {formatOrderTimestamp(ev.occurredAt)}
                          </span>
                        </li>
                      );
                    })}
                  </ol>
                ) : null}
              </article>
            );
          })}
        </div>
      )}
    </section>
  );
}
