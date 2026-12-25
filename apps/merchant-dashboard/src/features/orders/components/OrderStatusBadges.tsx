import { Badge } from "@commerceos/ui";
import {
  getCodStatusMeta,
  getOrderStatusMeta,
  getPaymentMethodMeta,
  getPaymentStatusMeta,
  getShipmentStatusMeta,
} from "../order-format";

export function OrderStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getOrderStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function PaymentMethodBadge({ method }: { readonly method: string | undefined }) {
  const meta = getPaymentMethodMeta(method);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function PaymentStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getPaymentStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function CodStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getCodStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function ShipmentStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getShipmentStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}
