import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { CouponResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, EmptyState, ErrorState, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatOrderMoney } from "../../orders/order-format";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  type CouponDiscountTypeValue,
  type CouponStatusValue,
  listCoupons,
  updateCoupon,
} from "../api/coupons-api";
import { CouponEditorDialog } from "../components/CouponEditorDialog";
import { CouponStatusBadge } from "../components/CouponStatusBadge";
import {
  COUPON_DISCOUNT_TYPE_OPTIONS,
  COUPON_PAGE_SIZE_OPTIONS,
  COUPON_STATUS_OPTIONS,
  formatCouponBenefit,
  formatCouponTimestamp,
  validateOptionalCodeFilterInput,
} from "../coupon-format";

interface PaginationState {
  readonly scopeKey: string;
  readonly cursorStack: readonly (string | undefined)[];
}

export function DiscountsPage() {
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

  const [statusFilter, setStatusFilter] = useState<CouponStatusValue | "">("");
  const [typeFilter, setTypeFilter] = useState<CouponDiscountTypeValue | "">("");
  const [searchInput, setSearchInput] = useState("");
  const [appliedQuery, setAppliedQuery] = useState("");
  const [searchError, setSearchError] = useState<string | null>(null);
  const [pageSize, setPageSize] = useState<number>(20);
  const [editorState, setEditorState] = useState<{
    readonly open: boolean;
    readonly coupon: CouponResponse | null;
  }>({ open: false, coupon: null });
  const [archiveTarget, setArchiveTarget] = useState<CouponResponse | null>(null);
  const [archiving, setArchiving] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tone: "success" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const scopeKey = `${tenantId}|${statusFilter}|${typeFilter}|${appliedQuery}|${pageSize}`;
  const [pagination, setPagination] = useState<PaginationState>({
    scopeKey,
    cursorStack: [undefined],
  });
  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];

  const couponsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).discounts(),
      {
        status: statusFilter || null,
        discountType: typeFilter || null,
        q: appliedQuery || null,
        cursor: currentCursor ?? null,
        limit: pageSize,
      },
    ] as const,
    queryFn: ({ signal }) =>
      listCoupons(
        apiClient,
        {
          ...(statusFilter ? { status: statusFilter } : {}),
          ...(typeFilter ? { discountType: typeFilter } : {}),
          ...(appliedQuery ? { q: appliedQuery } : {}),
          ...(currentCursor ? { cursor: currentCursor } : {}),
          limit: pageSize,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
    retry: false,
  });

  async function invalidateCoupons() {
    await queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).discounts(),
    });
  }

  function applySearch() {
    const check = validateOptionalCodeFilterInput(searchInput);
    if (!check.ok) {
      setSearchError(check.error);
      return;
    }
    setSearchError(null);
    const nextQ = check.value ?? "";
    setAppliedQuery(nextQ);
    setPagination({
      scopeKey: `${tenantId}|${statusFilter}|${typeFilter}|${nextQ}|${pageSize}`,
      cursorStack: [undefined],
    });
  }

  async function handleConfirmArchive() {
    if (!archiveTarget?.id || archiving) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setArchiving(true);
    setBanner(null);
    try {
      await updateCoupon(apiClient, archiveTarget.id, archiveTarget.version ?? 1, {
        status: "ARCHIVED",
      });
      if (!isScopeCurrent(scope)) return;
      await invalidateCoupons();
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tone: "success",
        title: "Coupon archived",
        message: `${archiveTarget.normalizedCode ?? "Coupon"} is now archived and immutable. Historical order discounts remain preserved.`,
      });
      setArchiveTarget(null);
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tone: "danger",
        title: "Archive failed",
        message: getMerchantErrorMessage(caught),
      });
      setArchiveTarget(null);
    } finally {
      release();
      if (isScopeCurrent(scope)) setArchiving(false);
    }
  }

  const items = couponsQuery.data?.items ?? [];
  const invalidCursor =
    couponsQuery.isError &&
    isMerchantApiError(couponsQuery.error) &&
    (couponsQuery.error.kind === "VALIDATION" ||
      couponsQuery.error.code === "INVALID_CURSOR" ||
      couponsQuery.error.violations.some((v) => v.pointer.toLowerCase().includes("cursor")));

  return (
    <div className="space-y-6">
      <PageHeader
        title="Discounts & coupons"
        description={`Coupon codes, promotion scope rules, schedule windows (IST), and usage counters for ${activeWorkspace?.name ?? "the active workspace"}.`}
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Discounts" }]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button
              variant="outline"
              onClick={() => void couponsQuery.refetch()}
              loading={couponsQuery.isFetching}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
            <Button variant="primary" onClick={() => setEditorState({ open: true, coupon: null })}>
              <Plus className="h-4 w-4" aria-hidden="true" />
              Create coupon
            </Button>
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

      <SurfaceCard
        title="Workspace coupons"
        description="Race-safe reservation and redemption counts are tracked authoritatively by the backend. Existing order financial snapshots never change when a coupon is edited or archived."
      >
        {couponsQuery.isError ? (
          invalidCursor ? (
            <ErrorState
              title="Pagination cursor expired"
              description="The saved cursor no longer matches the active workspace or filters."
              action={
                <Button
                  variant="outline"
                  onClick={() => setPagination({ scopeKey, cursorStack: [undefined] })}
                >
                  Reset to first page
                </Button>
              }
            />
          ) : (
            <ErrorState
              title="Unable to load coupons"
              description={getMerchantErrorMessage(couponsQuery.error)}
              action={
                <Button variant="outline" onClick={() => void couponsQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          )
        ) : (
          <DataTableContainer
            caption={`Coupons for ${activeWorkspace?.name ?? "active workspace"}`}
            toolbar={
              <div className="space-y-2 border-b border-border px-4 py-3">
                <div className="flex flex-wrap items-center gap-2">
                  <form
                    className="flex flex-1 flex-wrap items-center gap-2 sm:flex-none"
                    onSubmit={(e) => {
                      e.preventDefault();
                      applySearch();
                    }}
                  >
                    <Input
                      aria-label="Filter by coupon code"
                      className="w-full font-mono uppercase placeholder:normal-case sm:w-52"
                      placeholder="Code prefix (e.g. SAVE)"
                      value={searchInput}
                      onChange={(e) => setSearchInput(e.target.value)}
                    />
                    <Button type="submit" variant="outline" size="sm">
                      Search
                    </Button>
                  </form>
                  <Select
                    aria-label="Coupon status filter"
                    className="w-full sm:w-40"
                    value={statusFilter}
                    onChange={(e) => {
                      const next = e.target.value as CouponStatusValue | "";
                      setStatusFilter(next);
                      setPagination({
                        scopeKey: `${tenantId}|${next}|${typeFilter}|${appliedQuery}|${pageSize}`,
                        cursorStack: [undefined],
                      });
                    }}
                  >
                    <option value="">All statuses</option>
                    {COUPON_STATUS_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                  <Select
                    aria-label="Coupon discount type filter"
                    className="w-full sm:w-44"
                    value={typeFilter}
                    onChange={(e) => {
                      const next = e.target.value as CouponDiscountTypeValue | "";
                      setTypeFilter(next);
                      setPagination({
                        scopeKey: `${tenantId}|${statusFilter}|${next}|${appliedQuery}|${pageSize}`,
                        cursorStack: [undefined],
                      });
                    }}
                  >
                    <option value="">All discount types</option>
                    {COUPON_DISCOUNT_TYPE_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                  <Select
                    aria-label="Coupons per page"
                    className="w-full sm:w-32"
                    value={String(pageSize)}
                    onChange={(e) => {
                      const next = Number.parseInt(e.target.value, 10) || 20;
                      setPageSize(next);
                      setPagination({
                        scopeKey: `${tenantId}|${statusFilter}|${typeFilter}|${appliedQuery}|${next}`,
                        cursorStack: [undefined],
                      });
                    }}
                  >
                    {COUPON_PAGE_SIZE_OPTIONS.map((size) => (
                      <option key={size} value={size}>
                        {size} / page
                      </option>
                    ))}
                  </Select>
                  {statusFilter || typeFilter || appliedQuery ? (
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => {
                        setStatusFilter("");
                        setTypeFilter("");
                        setSearchInput("");
                        setAppliedQuery("");
                        setSearchError(null);
                        setPagination({
                          scopeKey: `${tenantId}||||${pageSize}`,
                          cursorStack: [undefined],
                        });
                      }}
                    >
                      Clear filters
                    </Button>
                  ) : null}
                </div>
                {searchError ? <p className="text-xs text-danger">{searchError}</p> : null}
              </div>
            }
            pagination={
              items.length > 0 || cursorStack.length > 1
                ? {
                    hasPrevious: cursorStack.length > 1 && !couponsQuery.isFetching,
                    hasNext: Boolean(couponsQuery.data?.hasMore) && !couponsQuery.isFetching,
                    onPrevious: () =>
                      setPagination({
                        scopeKey,
                        cursorStack:
                          cursorStack.length > 1 ? cursorStack.slice(0, -1) : [undefined],
                      }),
                    onNext: () => {
                      if (couponsQuery.data?.nextCursor) {
                        setPagination({
                          scopeKey,
                          cursorStack: [...cursorStack, couponsQuery.data.nextCursor],
                        });
                      }
                    },
                    pageLabel: `Page ${cursorStack.length} (${items.length} loaded)`,
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell className="px-3">Code &amp; name</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Benefit &amp; min</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Status</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Window (IST)</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Usage counters</DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Actions
                </DataTableHeaderCell>
              </tr>
            </thead>
            {couponsQuery.isLoading || (couponsQuery.isFetching && items.length === 0) ? (
              <DataTableLoadingRows columns={6} rows={4} />
            ) : items.length === 0 ? (
              <tbody>
                <tr>
                  <td colSpan={6} className="px-4 py-10">
                    <EmptyState
                      title={
                        statusFilter || typeFilter || appliedQuery
                          ? "No matching coupons"
                          : "No coupons created yet"
                      }
                      description={
                        statusFilter || typeFilter || appliedQuery
                          ? "Adjust or clear filters to inspect other promotions."
                          : "Create fixed-amount, percentage, or free-shipping coupons with explicit usage caps and IST schedules."
                      }
                      action={
                        <Button
                          variant="primary"
                          onClick={() => setEditorState({ open: true, coupon: null })}
                        >
                          Create coupon
                        </Button>
                      }
                    />
                  </td>
                </tr>
              </tbody>
            ) : (
              <tbody>
                {items.map((c) => {
                  const usage = c.usageSummary;
                  return (
                    <tr
                      key={c.id}
                      className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                    >
                      <td className="px-3 py-3 text-sm align-top">
                        <div className="space-y-0.5">
                          <Link
                            to={`/discounts/${c.id}`}
                            className="font-mono text-sm font-semibold text-ink underline-offset-4 hover:underline"
                          >
                            {c.normalizedCode}
                          </Link>
                          <p className="text-xs text-ink-muted">{c.name}</p>
                          <div className="flex flex-wrap gap-1 pt-0.5">
                            {c.verifiedCustomerRequired ? (
                              <Badge tone="neutral">Verified shoppers</Badge>
                            ) : null}
                            {!c.appliesToAll ? (
                              <Badge tone="neutral">Scoped ({c.rules?.length ?? 0} rules)</Badge>
                            ) : null}
                          </div>
                        </div>
                      </td>
                      <td className="px-3 py-3 text-xs align-top">
                        <p className="font-mono font-semibold text-ink">{formatCouponBenefit(c)}</p>
                        <p className="text-ink-muted">
                          {c.minSubtotalPaise
                            ? `Min ${formatOrderMoney(c.minSubtotalPaise, c.currency ?? "INR")}`
                            : "No min subtotal"}
                        </p>
                      </td>
                      <td className="px-3 py-3 text-xs align-top">
                        <CouponStatusBadge coupon={c} />
                      </td>
                      <td className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted align-top">
                        <p>From: {formatCouponTimestamp(c.validFrom).replace(/ IST$/, "")}</p>
                        <p>
                          Until:{" "}
                          {c.validUntil
                            ? formatCouponTimestamp(c.validUntil).replace(/ IST$/, "")
                            : "No expiry"}
                        </p>
                      </td>
                      <td className="px-3 py-3 text-xs font-mono tabular-nums align-top">
                        <p className="text-ink">
                          Redeemed {usage?.redeemedCount ?? 0} · Reserved{" "}
                          {usage?.reservedCount ?? 0}
                        </p>
                        <p className="text-ink-muted">
                          Cap: {c.usageCap ?? "Unlimited"}
                          {usage?.remainingOrdinaryCapacity !== undefined &&
                          usage?.remainingOrdinaryCapacity !== null
                            ? ` (${usage.remainingOrdinaryCapacity} left)`
                            : ""}
                          {c.perCustomerCap ? ` · ${c.perCustomerCap}/cust` : ""}
                        </p>
                      </td>
                      <td className="whitespace-nowrap px-3 py-3 text-right align-top">
                        <div className="flex justify-end gap-1.5">
                          <Button asChild variant="outline" size="sm">
                            <Link to={`/discounts/${c.id}`}>View</Link>
                          </Button>
                          {c.status !== "ARCHIVED" ? (
                            <>
                              <Button
                                variant="outline"
                                size="sm"
                                onClick={() => setEditorState({ open: true, coupon: c })}
                              >
                                Edit
                              </Button>
                              <Button variant="ghost" size="sm" onClick={() => setArchiveTarget(c)}>
                                Archive
                              </Button>
                            </>
                          ) : null}
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            )}
          </DataTableContainer>
        )}
      </SurfaceCard>

      {editorState.open ? (
        <CouponEditorDialog
          key={`${editorState.coupon?.id ?? "new"}-${editorState.coupon?.version ?? 0}`}
          open={editorState.open}
          coupon={editorState.coupon}
          onClose={() => setEditorState({ open: false, coupon: null })}
          onSaved={(saved) => {
            void invalidateCoupons();
            setBanner({
              tone: "success",
              title: editorState.coupon ? "Coupon updated" : "Coupon created",
              message: `${saved.normalizedCode ?? "Coupon"} saved cleanly (v${saved.version ?? 1}).`,
            });
          }}
          onReloadRequested={() => {
            void invalidateCoupons();
            setEditorState({ open: false, coupon: null });
          }}
        />
      ) : null}

      <ConfirmDialog
        open={Boolean(archiveTarget)}
        title={`Archive coupon ${archiveTarget?.normalizedCode ?? ""}?`}
        description="Archived coupons cannot be edited or reactivated. Existing order discount snapshots and historical redemptions remain preserved."
        confirmLabel="Archive coupon"
        destructive
        loading={archiving}
        onClose={() => {
          if (!archiving) setArchiveTarget(null);
        }}
        onConfirm={() => void handleConfirmArchive()}
      />
    </div>
  );
}
