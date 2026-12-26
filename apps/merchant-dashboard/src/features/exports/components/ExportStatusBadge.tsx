import { Badge } from "@commerceos/ui";
import { getExportStatusMeta } from "../exports-format";

export function ExportStatusBadge({ status }: { readonly status: string | undefined }) {
  const meta = getExportStatusMeta(status);
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}
