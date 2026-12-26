import type { MerchantRefundDetailResponse } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";
import { getRefundStatusMeta, getRefundUncertaintyMeta } from "../refund-format";

export function RefundStatusBadge({
  status,
}: {
  readonly status: MerchantRefundDetailResponse["status"];
}) {
  const meta = getRefundStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function RefundUncertaintyBadge({
  uncertainty,
}: {
  readonly uncertainty: MerchantRefundDetailResponse["outcomeUncertainty"];
}) {
  const meta = getRefundUncertaintyMeta(uncertainty);
  if (!meta) return null;
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}
