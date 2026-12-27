import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Archive, Edit2, Eye, Plus, RefreshCw } from "lucide-react";
import type { ProductTaxClass, TaxRuleResponse, TaxRuleStatus } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatMinorInr } from "../../catalog/validation/catalog-money";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listTaxRules, updateTaxRule } from "../api/settings-api";
import {
  formatGstRateBps,
  formatTaxClassLabel,
  formatTaxRuleStatusLabel,
  formatTaxTimestampIst,
  formatTaxTimestampUtc,
  TAX_CLASS_OPTIONS,
  TAX_RULE_STATUS_OPTIONS,
} from "../validation/settings-validation";
import { TaxRuleDialog } from "./TaxRuleDialog";

const PAGE_SIZE = 20;

export function TaxRulesSection() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const queryClient = useQueryClient();
  const tenantId = activeTenantId ?? "";

  const [taxClassFilter, setTaxClassFilter] = useState<ProductTaxClass | "">("");
  const [statusFilter, setStatusFilter] = useState<TaxRuleStatus | "">("");
  const [hsnDraft, setHsnDraft] = useState("");
  const [appliedHsn, setAppliedHsn] = useState("");

  const scopeKey = `${tenantId}|${taxClassFilter}|${statusFilter}|${appliedHsn}`;
  const [pagination, setPagination] = useState<{
    readonly scopeKey: string;
    readonly cursorStack: readonly (string | undefined)[];
  }>({ scopeKey, cursorStack: [undefined] });
  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];

  const [dialogOpen, setDialogOpen] = useState(false);
  const [editingRule, setEditingRule] = useState<TaxRuleResponse | null>(null);
  const [archivingRule, setArchivingRule] = useState<TaxRuleResponse | null>(null);
  const [archiving, setArchiving] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const scopedBanner = banner && banner.tenantId === tenantId ? banner : null;

  const rulesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).settings(),
      "tax-rules",
      taxClassFilter,
      statusFilter,
      appliedHsn,
      currentCursor ?? "FIRST",
    ] as const,
    queryFn: ({ signal }) =>
      listTaxRules(
        apiClient,
        {
          ...(taxClassFilter ? { taxClass: taxClassFilter } : {}),
          ...(statusFilter ? { status: statusFilter } : {}),
          ...(appliedHsn ? { hsnCode: appliedHsn } : {}),
          ...(currentCursor ? { cursor: currentCursor } : {}),
          limit: PAGE_SIZE,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
  });

  function applyHsnSearch(raw: string) {
    const digitsOnly = raw.replace(/\D/g, "").slice(0, 8);
    setHsnDraft(digitsOnly);
    if (
      digitsOnly === "" ||
      digitsOnly.length === 4 ||
      digitsOnly.length === 6 ||
      digitsOnly.length === 8
    ) {
      setAppliedHsn(digitsOnly);
    }
  }

  function invalidateRules() {
    void queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).settings(), "tax-rules"],
    });
  }

  async function handleConfirmArchive() {
    if (!archivingRule?.id) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setArchiving(true);
    try {
      await updateTaxRule(apiClient, archivingRule.id, archivingRule.version ?? 1, {
        status: "ARCHIVED",
      });
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "success",
        title: "Tax rule archived",
        message: "The rule is now immutable and excluded from new checkout quotes.",
      });
      setArchivingRule(null);
      invalidateRules();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "danger",
        title: "Could not archive tax rule",
        message: getMerchantErrorMessage(err),
      });
      setArchivingRule(null);
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setArchiving(false);
    }
  }

  const items = rulesQuery.data?.items ?? [];

  return (
    <SurfaceCard
      title="GST tax rules"
      description="Prospective rate schedule by tax class, optional HSN code, INR unit price slab, and effective window. Historical orders keep their order-time tax snapshots."
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Button
            variant="outline"
            size="sm"
            onClick={() => void rulesQuery.refetch()}
            disabled={rulesQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
          <Button
            variant="primary"
            size="sm"
            onClick={() => {
              setEditingRule(null);
              setDialogOpen(true);
            }}
          >
            <Plus className="h-4 w-4" aria-hidden="true" />
            New tax rule
          </Button>
        </div>
      }
    >
      <div className="space-y-4">
        {scopedBanner ? (
          <Alert tone={scopedBanner.tone} title={scopedBanner.title}>
            {scopedBanner.message}
          </Alert>
        ) : null}

        <Alert tone="info" title="Prospective application & non-statutory notice">
          Active rules are checked on the server to prevent overlapping tax class, HSN, price band,
          and effective periods. When GST-registered and charging shipping or COD fees, reference an
          applicable active tax rule from Shipping &amp; zones. Confirm rate slabs with a chartered
          accountant; CommerceOS does not validate GST statutory applicability.
        </Alert>

        {rulesQuery.isError ? (
          <ErrorState
            title="Unable to load tax rules"
            description={getMerchantErrorMessage(rulesQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void rulesQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : !rulesQuery.isLoading && items.length === 0 ? (
          <div className="min-w-0 overflow-hidden rounded-[8px] border border-border bg-surface">
            <DataTableToolbar
              searchValue={hsnDraft}
              onSearchChange={applyHsnSearch}
              searchLabel="Filter by HSN code"
              searchPlaceholder="HSN code (4, 6, or 8 digits)"
              filterSlot={
                <div className="flex flex-wrap items-center gap-2">
                  <label htmlFor="tax-filter-class-empty" className="sr-only">
                    Filter by tax class
                  </label>
                  <Select
                    id="tax-filter-class-empty"
                    value={taxClassFilter}
                    onChange={(e) => setTaxClassFilter(e.target.value as ProductTaxClass | "")}
                    className="min-h-10 w-auto min-w-[140px]"
                  >
                    <option value="">All tax classes</option>
                    {TAX_CLASS_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>

                  <label htmlFor="tax-filter-status-empty" className="sr-only">
                    Filter by status
                  </label>
                  <Select
                    id="tax-filter-status-empty"
                    value={statusFilter}
                    onChange={(e) => setStatusFilter(e.target.value as TaxRuleStatus | "")}
                    className="min-h-10 w-auto min-w-[130px]"
                  >
                    <option value="">All statuses</option>
                    {TAX_RULE_STATUS_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>

                  {taxClassFilter || statusFilter || hsnDraft ? (
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => {
                        setTaxClassFilter("");
                        setStatusFilter("");
                        setHsnDraft("");
                        setAppliedHsn("");
                      }}
                    >
                      Clear filters
                    </Button>
                  ) : null}
                </div>
              }
            />
            <div className="px-4 py-10 text-center">
              <p className="text-sm font-medium text-ink">No tax rules found</p>
              <p className="mx-auto mt-1 max-w-md text-xs text-ink-muted">
                {taxClassFilter || statusFilter || appliedHsn
                  ? "No rules match the current filters. Adjust filters or clear them."
                  : "Create your first GST tax rule to configure checkout tax calculation."}
              </p>
            </div>
          </div>
        ) : (
          <DataTableContainer
            caption="GST tax rules"
            toolbar={
              <DataTableToolbar
                searchValue={hsnDraft}
                onSearchChange={applyHsnSearch}
                searchLabel="Filter by HSN code"
                searchPlaceholder="HSN code (4, 6, or 8 digits)"
                filterSlot={
                  <div className="flex flex-wrap items-center gap-2">
                    <label htmlFor="tax-filter-class" className="sr-only">
                      Filter by tax class
                    </label>
                    <Select
                      id="tax-filter-class"
                      value={taxClassFilter}
                      onChange={(e) => setTaxClassFilter(e.target.value as ProductTaxClass | "")}
                      className="min-h-10 w-auto min-w-[140px]"
                    >
                      <option value="">All tax classes</option>
                      {TAX_CLASS_OPTIONS.map((opt) => (
                        <option key={opt.value} value={opt.value}>
                          {opt.label}
                        </option>
                      ))}
                    </Select>

                    <label htmlFor="tax-filter-status" className="sr-only">
                      Filter by status
                    </label>
                    <Select
                      id="tax-filter-status"
                      value={statusFilter}
                      onChange={(e) => setStatusFilter(e.target.value as TaxRuleStatus | "")}
                      className="min-h-10 w-auto min-w-[130px]"
                    >
                      <option value="">All statuses</option>
                      {TAX_RULE_STATUS_OPTIONS.map((opt) => (
                        <option key={opt.value} value={opt.value}>
                          {opt.label}
                        </option>
                      ))}
                    </Select>

                    {taxClassFilter || statusFilter || hsnDraft ? (
                      <Button
                        variant="ghost"
                        size="sm"
                        onClick={() => {
                          setTaxClassFilter("");
                          setStatusFilter("");
                          setHsnDraft("");
                          setAppliedHsn("");
                        }}
                      >
                        Clear filters
                      </Button>
                    ) : null}
                  </div>
                }
              />
            }
            pagination={
              items.length > 0 || cursorStack.length > 1
                ? {
                    hasPrevious: cursorStack.length > 1,
                    hasNext: Boolean(rulesQuery.data?.hasMore && rulesQuery.data?.nextCursor),
                    pageLabel: `Page ${cursorStack.length}`,
                    onPrevious: () => {
                      if (cursorStack.length <= 1) return;
                      setPagination({
                        scopeKey,
                        cursorStack: cursorStack.slice(0, -1),
                      });
                    },
                    onNext: () => {
                      const next = rulesQuery.data?.nextCursor;
                      if (!next) return;
                      setPagination({
                        scopeKey,
                        cursorStack: [...cursorStack, next],
                      });
                    },
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Tax class / HSN</DataTableHeaderCell>
                <DataTableHeaderCell>Unit price band</DataTableHeaderCell>
                <DataTableHeaderCell align="right">GST rate</DataTableHeaderCell>
                <DataTableHeaderCell>Effective window</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
              </tr>
            </thead>

            {rulesQuery.isLoading ? (
              <DataTableLoadingRows columns={6} rows={4} />
            ) : items.length === 0 ? (
              <tbody>
                <tr>
                  <td colSpan={6} className="px-4 py-8 text-left sm:text-center">
                    <p className="text-sm font-medium text-ink">No tax rules found</p>
                    <p className="mt-1 text-xs text-ink-muted">
                      {taxClassFilter || statusFilter || appliedHsn
                        ? "No rules match the current filters. Adjust filters or clear them."
                        : "Create your first GST tax rule to configure checkout tax calculation."}
                    </p>
                  </td>
                </tr>
              </tbody>
            ) : (
              <tbody>
                {items.map((rule) => {
                  const isArchived = rule.status === "ARCHIVED";
                  const minPaise = rule.minUnitPricePaise ?? 0;
                  const bandLabel =
                    rule.maxUnitPricePaise !== undefined && rule.maxUnitPricePaise !== null
                      ? `${formatMinorInr(minPaise)} – ${formatMinorInr(rule.maxUnitPricePaise)}`
                      : `${formatMinorInr(minPaise)} and above`;
                  return (
                    <tr key={rule.id} className="border-b border-border last:border-b-0">
                      <td className="px-4 py-3 align-top">
                        <p className="font-medium text-ink">{formatTaxClassLabel(rule.taxClass)}</p>
                        <p className="mt-0.5 font-mono text-xs text-ink-muted">
                          {rule.hsnCode ? `HSN ${rule.hsnCode}` : "All HSN (class default)"}
                        </p>
                      </td>
                      <td className="cos-tabular whitespace-nowrap px-4 py-3 align-top text-ink">
                        {bandLabel}
                      </td>
                      <td className="cos-tabular whitespace-nowrap px-4 py-3 text-right align-top font-semibold text-ink">
                        <span>{formatGstRateBps(rule.gstRateBps)}</span>
                        <span className="block text-[11px] font-normal text-ink-muted">
                          {rule.gstRateBps ?? 0} bps
                        </span>
                      </td>
                      <td className="px-4 py-3 align-top text-xs text-ink">
                        <p title={formatTaxTimestampUtc(rule.effectiveFrom)}>
                          From: {formatTaxTimestampIst(rule.effectiveFrom)}
                        </p>
                        <p
                          className="mt-0.5 text-ink-muted"
                          title={formatTaxTimestampUtc(rule.effectiveTo)}
                        >
                          To: {formatTaxTimestampIst(rule.effectiveTo)}
                        </p>
                      </td>
                      <td className="px-4 py-3 align-top">
                        <Badge
                          tone={
                            rule.status === "ACTIVE"
                              ? "success"
                              : rule.status === "ARCHIVED"
                                ? "neutral"
                                : "warning"
                          }
                        >
                          {formatTaxRuleStatusLabel(rule.status)}
                        </Badge>
                      </td>
                      <td className="px-4 py-3 text-right align-top">
                        <div className="inline-flex flex-wrap items-center justify-end gap-1.5">
                          <Button
                            variant="outline"
                            size="sm"
                            onClick={() => {
                              setEditingRule(rule);
                              setDialogOpen(true);
                            }}
                          >
                            {isArchived ? (
                              <>
                                <Eye className="h-3.5 w-3.5" aria-hidden="true" />
                                View
                              </>
                            ) : (
                              <>
                                <Edit2 className="h-3.5 w-3.5" aria-hidden="true" />
                                Edit
                              </>
                            )}
                          </Button>
                          {!isArchived ? (
                            <Button
                              variant="outline"
                              size="sm"
                              onClick={() => setArchivingRule(rule)}
                            >
                              <Archive className="h-3.5 w-3.5" aria-hidden="true" />
                              Archive
                            </Button>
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

        <TaxRuleDialog
          open={dialogOpen}
          rule={editingRule}
          onClose={() => setDialogOpen(false)}
          onSaved={(_, mode) => {
            setDialogOpen(false);
            setBanner({
              tenantId,
              tone: "success",
              title: mode === "created" ? "Tax rule created" : "Tax rule updated",
              message:
                mode === "created"
                  ? "The new GST rule is saved and will apply prospectively to matching checkout quotes."
                  : "Changes saved using optimistic version control.",
            });
            invalidateRules();
          }}
        />

        <ConfirmDialog
          open={Boolean(archivingRule)}
          onClose={() => setArchivingRule(null)}
          onConfirm={() => void handleConfirmArchive()}
          title="Archive tax rule?"
          description="Archived tax rules become immutable historical records and are no longer applied to new checkout quotes. Existing orders keep their snapshots."
          confirmLabel="Archive rule"
          destructive
          loading={archiving}
        />
      </div>
    </SurfaceCard>
  );
}
