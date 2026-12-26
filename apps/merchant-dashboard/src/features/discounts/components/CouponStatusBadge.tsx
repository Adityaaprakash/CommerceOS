import type { CouponResponse } from "@commerceos/api-client";
import { Badge } from "@commerceos/ui";
import { getCouponScheduleBadge, getCouponStatusMeta } from "../coupon-format";

export function CouponStatusBadge({
  coupon,
}: {
  readonly coupon: Pick<CouponResponse, "status" | "validFrom" | "validUntil">;
}) {
  const meta = getCouponStatusMeta(coupon.status);
  const windowBadge = getCouponScheduleBadge(coupon);
  return (
    <span className="inline-flex flex-wrap items-center gap-1.5">
      <Badge tone={meta.tone}>{meta.label}</Badge>
      {windowBadge ? <Badge tone={windowBadge.tone}>{windowBadge.label}</Badge> : null}
    </span>
  );
}
