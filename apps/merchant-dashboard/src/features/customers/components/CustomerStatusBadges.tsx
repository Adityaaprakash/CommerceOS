import { Badge } from "@commerceos/ui";
import {
  getCustomerStatusMeta,
  getPrivacyDecisionMeta,
  getPrivacyStatusMeta,
  getPrivacyTypeMeta,
} from "../customer-format";

export function CustomerStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getCustomerStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function PrivacyRequestStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getPrivacyStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function PrivacyRequestTypeBadge({ type }: { readonly type: string | undefined }) {
  const meta = getPrivacyTypeMeta(type);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}

export function PrivacyDecisionBadge({ decision }: { readonly decision: string | undefined }) {
  const meta = getPrivacyDecisionMeta(decision);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}
