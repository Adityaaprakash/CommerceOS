import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, RefreshCw } from "lucide-react";
import { Link, useParams } from "react-router";
import { Alert, Badge, Button, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatOrderMoney } from "../../orders/order-format";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getCoupon, updateCoupon } from "../api/coupons-api";
import { CouponEditorDialog } from "../components/CouponEditorDialog";
import { CouponStatusBadge } from "../components/CouponStatusBadge";
import {
  formatCouponBenefit,
  formatCouponDiscountType,
  formatCouponTimestamp,
} from "../coupon-format";

export function CouponDetailPage() {
  const { couponId = "" } = useParams<{ couponId: string }>();
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const {
    activeTenantId,
    activeWorkspace,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [editOpen, setEditOpen] = useState(false);
  const [confirmArchive, setConfirmArchive] = useState(false);
  const [busyStatus, setBusyStatus] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tone: "success" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const detailQuery = useQuery({
    queryKey: tenantId
      ? merchantQueryKeys.tenant(tenantId).discountDetail(couponId)
      : ["merchant", "discounts", couponId, "unselected"],
    queryFn: ({ signal }) => getCoupon(apiClient, couponId, signal),
    enabled: Boolean(tenantId && couponId),
    retry: false,
  });

  async function refreshAll() {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).discounts() }),
      detailQuery.refetch(),
    ]);
  }

  async function transitionStatus(nextStatus: "DRAFT" | "ACTIVE" | "ARCHIVED") {
    const coupon = detailQuery.data;
    if (!coupon?.id || busyStatus) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setBusyStatus(true);
    setBanner(null);
    try {
      const updated = await updateCoupon(apiClient, coupon.id, coupon.version ?? 1, {
        status: nextStatus,
      });
      if (!isScopeCurrent(scope)) return;
      await refreshAll();
      if (!isScopeCurrent(scope)) return;
      setConfirmArchive(false);
      setBanner({
        tone: "success",
        title: "Coupon status updated",
        message: `${updated.normalizedCode ?? "Coupon"} transitioned to ${updated.status} (v${updated.version}).`,
      });
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setConfirmArchive(false);
      setBanner({
        tone: "danger",
        title: "Status update failed",
        message: getMerchantErrorMessage(caught),
      });
    } finally {
      release();
      if (isScopeCurrent(scope)) setBusyStatus(false);
    }
  }

  if (detailQuery.isLoading) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="Loading coupon…"
          breadcrumbs={[{ label: "Discounts", to: "/discounts" }, { label: "Detail" }]}
        />
        <SurfaceCard title="Coupon configuration">
          <Skeleton className="h-24 w-full" />
        </SurfaceCard>
      </div>
    );
  }

  if (detailQuery.isError || !detailQuery.data) {
    const notFound = isMerchantApiError(detailQuery.error) && detailQuery.error.status === 404;
    return (
      <div className="space-y-6">
        <PageHeader
          title="Coupon detail"
          breadcrumbs={[{ label: "Discounts", to: "/discounts" }, { label: "Detail" }]}
        />
        <ErrorState
          title={notFound ? "Coupon not found" : "Unable to load coupon"}
          description={
            notFound
              ? "This coupon does not exist in the active workspace."
              : getMerchantErrorMessage(detailQuery.error)
          }
          action={
            <Button asChild variant="outline">
              <Link to="/discounts">Back to discounts</Link>
            </Button>
          }
        />
      </div>
    );
  }

  const coupon = detailQuery.data;
  const usage = coupon.usageSummary;
  const isArchived = coupon.status === "ARCHIVED";

  return (
    <div className="space-y-6">
      <PageHeader
        title={coupon.normalizedCode ?? "Coupon"}
        description={`${coupon.name ?? ""} · Workspace: ${activeWorkspace?.name ?? "Active workspace"}`}
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Discounts", to: "/discounts" },
          { label: coupon.normalizedCode ?? "Detail" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline">
              <Link to="/discounts">
                <ArrowLeft className="h-4 w-4" aria-hidden="true" />
                Back to discounts
              </Link>
            </Button>
            <Button
              variant="outline"
              loading={detailQuery.isFetching}
              onClick={() => void detailQuery.refetch()}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
            {!isArchived ? (
              <Button variant="primary" onClick={() => setEditOpen(true)}>
                Edit coupon
              </Button>
            ) : null}
          </div>
        }
      />

      {banner ? (
        <Alert
          tone={banner.tone}
          title={banner.title}
          action={
            <Button variant="ghost" size="sm" onClick={() => setBanner(null)}>
              Dismiss
            </Button>
          }
        >
          {banner.message}
        </Alert>
      ) : null}

      <div className="flex flex-wrap items-center gap-2">
        <CouponStatusBadge coupon={coupon} />
        <Badge tone="neutral">Version {coupon.version ?? 1}</Badge>
        <Badge tone="neutral">{formatCouponDiscountType(coupon.discountType)}</Badge>
      </div>

      <SurfaceCard
        title="Authoritative usage & capacity counters"
        description="Reserved checkouts hold capacity temporarily until order capture, cancellation, or reservation expiration."
      >
        <dl className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
          <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
            <dt className="text-xs text-ink-muted">Reserved (in-flight)</dt>
            <dd className="mt-1 font-mono text-lg font-semibold tabular-nums text-ink">
              {usage?.reservedCount ?? 0}
            </dd>
          </div>
          <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
            <dt className="text-xs text-ink-muted">Redeemed (finalized)</dt>
            <dd className="mt-1 font-mono text-lg font-semibold tabular-nums text-ink">
              {usage?.redeemedCount ?? 0}
            </dd>
          </div>
          <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
            <dt className="text-xs text-ink-muted">Remaining ordinary cap</dt>
            <dd className="mt-1 font-mono text-lg font-semibold tabular-nums text-ink">
              {usage?.remainingOrdinaryCapacity !== undefined &&
              usage?.remainingOrdinaryCapacity !== null
                ? usage.remainingOrdinaryCapacity
                : "Unlimited"}
            </dd>
          </div>
          <div className="rounded-[8px] border border-border bg-surface-subtle/40 p-3">
            <dt className="text-xs text-ink-muted">Overage redeemed</dt>
            <dd className="mt-1 font-mono text-lg font-semibold tabular-nums text-ink">
              {usage?.overageRedeemedCount ?? 0}
            </dd>
          </div>
        </dl>
      </SurfaceCard>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <SurfaceCard title="Benefit & eligibility configuration">
          <dl className="space-y-3 text-sm">
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Benefit</dt>
              <dd className="font-mono font-semibold text-ink">{formatCouponBenefit(coupon)}</dd>
            </div>
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Minimum subtotal</dt>
              <dd className="font-mono tabular-nums text-ink">
                {coupon.minSubtotalPaise
                  ? formatOrderMoney(coupon.minSubtotalPaise, coupon.currency ?? "INR")
                  : "None"}
              </dd>
            </div>
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Global usage cap</dt>
              <dd className="font-mono tabular-nums text-ink">{coupon.usageCap ?? "Unlimited"}</dd>
            </div>
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Per-customer cap</dt>
              <dd className="font-mono tabular-nums text-ink">
                {coupon.perCustomerCap ?? "Unlimited"}
              </dd>
            </div>
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Verified customer required</dt>
              <dd className="font-medium text-ink">
                {coupon.verifiedCustomerRequired ? "Yes (blocks guests)" : "No"}
              </dd>
            </div>
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Valid from (IST)</dt>
              <dd className="text-ink">{formatCouponTimestamp(coupon.validFrom)}</dd>
            </div>
            <div className="flex items-center justify-between gap-4">
              <dt className="text-ink-muted">Valid until (IST)</dt>
              <dd className="text-ink">
                {coupon.validUntil ? formatCouponTimestamp(coupon.validUntil) : "No expiry"}
              </dd>
            </div>
            {coupon.description ? (
              <div className="border-t border-border pt-3">
                <dt className="text-xs text-ink-muted">Description</dt>
                <dd className="mt-1 text-sm text-ink">{coupon.description}</dd>
              </div>
            ) : null}
          </dl>
        </SurfaceCard>

        <SurfaceCard
          title="Promotion scope & lifecycle"
          description="Archived coupons are immutable historical records."
        >
          <div className="space-y-4">
            <div>
              <p className="text-xs font-semibold text-ink-muted">Catalog scope</p>
              <p className="mt-1 text-sm text-ink">
                {coupon.appliesToAll
                  ? "Applies to all catalog items (subject to any exclusions below)."
                  : "Restricted to explicit include rules below."}
              </p>
              {coupon.rules && coupon.rules.length > 0 ? (
                <ul className="mt-2 space-y-1.5 text-xs">
                  {coupon.rules.map((r, i) => (
                    <li
                      key={`${r.ruleType}-${r.productId ?? r.collectionId ?? i}`}
                      className="flex flex-wrap items-center gap-2 rounded-[6px] border border-border bg-surface-subtle/40 px-2.5 py-1.5 font-mono"
                    >
                      <Badge tone="neutral">{r.ruleType.replaceAll("_", " ")}</Badge>
                      <span>{r.productId ?? r.collectionId ?? "—"}</span>
                    </li>
                  ))}
                </ul>
              ) : null}
            </div>

            {!isArchived ? (
              <div className="flex flex-wrap gap-2 border-t border-border pt-4">
                {coupon.status === "DRAFT" ? (
                  <Button
                    variant="primary"
                    size="sm"
                    loading={busyStatus}
                    onClick={() => void transitionStatus("ACTIVE")}
                  >
                    Activate coupon
                  </Button>
                ) : (
                  <Button
                    variant="outline"
                    size="sm"
                    loading={busyStatus}
                    onClick={() => void transitionStatus("DRAFT")}
                  >
                    Move to draft
                  </Button>
                )}
                <Button
                  variant="outline"
                  size="sm"
                  disabled={busyStatus}
                  onClick={() => setConfirmArchive(true)}
                >
                  Archive coupon
                </Button>
              </div>
            ) : (
              <Alert tone="info" title="Immutable historical record">
                This coupon has been archived. Historical redemptions and order discount snapshots
                remain preserved.
              </Alert>
            )}
          </div>
        </SurfaceCard>
      </div>

      {editOpen ? (
        <CouponEditorDialog
          key={`${coupon.id}-${coupon.version}`}
          open={editOpen}
          coupon={coupon}
          onClose={() => setEditOpen(false)}
          onSaved={(saved) => {
            void refreshAll();
            setBanner({
              tone: "success",
              title: "Coupon updated",
              message: `${saved.normalizedCode ?? "Coupon"} saved cleanly (v${saved.version ?? 1}).`,
            });
          }}
          onReloadRequested={() => {
            void refreshAll();
            setEditOpen(false);
          }}
        />
      ) : null}

      <ConfirmDialog
        open={confirmArchive}
        title={`Archive coupon ${coupon.normalizedCode ?? ""}?`}
        description="Archived coupons cannot be edited or reactivated. Existing order discount snapshots remain preserved."
        confirmLabel="Archive coupon"
        destructive
        loading={busyStatus}
        onClose={() => {
          if (!busyStatus) setConfirmArchive(false);
        }}
        onConfirm={() => void transitionStatus("ARCHIVED")}
      />
    </div>
  );
}
