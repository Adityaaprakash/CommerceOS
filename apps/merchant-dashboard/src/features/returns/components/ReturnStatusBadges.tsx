import { Badge } from "@commerceos/ui";
import {
  getCancellationStatusMeta,
  getEvidenceScanStatusMeta,
  getExchangeStatusMeta,
  getReturnStatusMeta,
} from "../returns-format";

export function CancellationStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getCancellationStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function ReturnStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getReturnStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function EvidenceScanStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getEvidenceScanStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function ExchangeStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getExchangeStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}
