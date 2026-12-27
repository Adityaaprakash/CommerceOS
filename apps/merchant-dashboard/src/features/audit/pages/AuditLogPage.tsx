import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { RefreshCw, RotateCcw } from "lucide-react";
import type { MerchantAuditEntryView } from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatIstTimestamp } from "../../staff/validation/staff-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listMerchantAuditLogs } from "../api/audit-api";

interface AppliedAuditFilters {
  readonly action: string;
  readonly actorId: string;
  readonly resource: string;
  readonly result: "" | "SUCCESS" | "FAILURE" | "DENIED";
  readonly fromDate: string;
  readonly toDate: string;
}

const EMPTY_FILTERS: AppliedAuditFilters = {
  action: "",
  actorId: "",
  resource: "",
  result: "",
  fromDate: "",
  toDate: "",
};

function resultBadgeTone(result?: string): "success" | "warning" | "danger" | "neutral" {
  switch (result) {
    case "SUCCESS":
      return "success";
    case "DENIED":
      return "danger";
    case "FAILURE":
      return "warning";
    default:
      return "neutral";
  }
}

function toIsoBoundary(dateStr: string, endOfDay: boolean): string | undefined {
  if (!dateStr) return undefined;
  return `${dateStr}T${endOfDay ? "23:59:59.999Z" : "00:00:00.000Z"}`;
}

function renderSummaryPairs(entry: MerchantAuditEntryView) {
  const entries = Object.entries(entry.summaryFields ?? {});
  if (entries.length === 0) {
    return <span className="text-xs text-ink-muted">—</span>;
  }
  return (
    <dl className="flex flex-wrap gap-x-3 gap-y-1 text-xs">
      {entries.map(([key, value]) => (
        <div key={key} className="min-w-0 break-all">
          <dt className="inline font-medium text-ink-muted">{key}: </dt>
          <dd className="inline font-mono text-ink">{value}</dd>
        </div>
      ))}
    </dl>
  );
}

export function AuditLogPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [draft, setDraft] = useState<AppliedAuditFilters>(EMPTY_FILTERS);
  const [applied, setApplied] = useState<AppliedAuditFilters>(EMPTY_FILTERS);
  const [cursorStack, setCursorStack] = useState<(string | undefined)[]>([undefined]);
  const [filterError, setFilterError] = useState<string | null>(null);

  const currentCursor = cursorStack[cursorStack.length - 1];

  const query = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).audit(),
      applied,
      currentCursor ?? "first",
    ] as const,
    queryFn: ({ signal }) =>
      listMerchantAuditLogs(
        apiClient,
        {
          action: applied.action || undefined,
          actorId: applied.actorId || undefined,
          resource: applied.resource || undefined,
          result: applied.result || undefined,
          from: toIsoBoundary(applied.fromDate, false),
          to: toIsoBoundary(applied.toDate, true),
          cursor: currentCursor,
          limit: 25,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
  });

  function handleApplyFilters(event: React.FormEvent) {
    event.preventDefault();
    if (draft.fromDate && draft.toDate && draft.fromDate > draft.toDate) {
      setFilterError("Start date cannot be after end date.");
      return;
    }
    setFilterError(null);
    setApplied(draft);
    setCursorStack([undefined]);
  }

  function handleResetFilters() {
    setFilterError(null);
    setDraft(EMPTY_FILTERS);
    setApplied(EMPTY_FILTERS);
    setCursorStack([undefined]);
  }

  const items = query.data?.items ?? [];
  const scopeLabel =
    query.data?.scope === "FULL" ? "Full tenant audit" : "Scoped operational audit";

  return (
    <div className="space-y-6">
      <PageHeader
        title="Audit log"
        description="Read-only, append-only workspace security and operational events. Raw secrets, tokens, and platform-internal feeds are never exposed."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Audit" }]}
        actions={
          query.data?.scope ? (
            <Badge tone={query.data.scope === "FULL" ? "info" : "neutral"}>{scopeLabel}</Badge>
          ) : undefined
        }
      />

      <Alert tone="info" title="Immutable audit history">
        Entries are append-only in PostgreSQL and scoped strictly to the active workspace. Only
        allowlisted summary fields are displayed. Platform-wide audit events remain inaccessible to
        merchant accounts.
      </Alert>

      <SurfaceCard
        title="Filter events"
        description="All filters are enforced server-side with tamper-evident cursor pagination."
      >
        <form onSubmit={handleApplyFilters} noValidate className="space-y-4">
          {filterError ? (
            <Alert tone="danger" title="Invalid date range">
              {filterError}
            </Alert>
          ) : null}
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
            <Field
              label="Action"
              id="audit-filter-action"
              description="Exact event name (e.g. STAFF_ROLE_UPDATED)"
            >
              <Input
                value={draft.action}
                onChange={(e) => setDraft((prev) => ({ ...prev, action: e.target.value }))}
                placeholder="STAFF_INVITATION_CREATED"
                maxLength={128}
                className="font-mono"
              />
            </Field>
            <Field
              label="Resource prefix"
              id="audit-filter-resource"
              description="Prefix match (e.g. membership: or order:)"
            >
              <Input
                value={draft.resource}
                onChange={(e) => setDraft((prev) => ({ ...prev, resource: e.target.value }))}
                placeholder="membership:"
                maxLength={128}
                className="font-mono"
              />
            </Field>
            <Field label="Actor ID" id="audit-filter-actor">
              <Input
                value={draft.actorId}
                onChange={(e) => setDraft((prev) => ({ ...prev, actorId: e.target.value }))}
                placeholder="Exact actor UUID or system ID"
                maxLength={128}
                className="font-mono"
              />
            </Field>
            <Field label="Result" id="audit-filter-result">
              <Select
                value={draft.result}
                onChange={(e) =>
                  setDraft((prev) => ({
                    ...prev,
                    result: e.target.value as AppliedAuditFilters["result"],
                  }))
                }
              >
                <option value="">All results</option>
                <option value="SUCCESS">Success</option>
                <option value="DENIED">Denied</option>
                <option value="FAILURE">Failure</option>
              </Select>
            </Field>
            <Field label="From date (UTC)" id="audit-filter-from">
              <Input
                type="date"
                value={draft.fromDate}
                onChange={(e) => setDraft((prev) => ({ ...prev, fromDate: e.target.value }))}
              />
            </Field>
            <Field label="To date (UTC)" id="audit-filter-to">
              <Input
                type="date"
                value={draft.toDate}
                onChange={(e) => setDraft((prev) => ({ ...prev, toDate: e.target.value }))}
              />
            </Field>
          </div>
          <div className="flex flex-wrap items-center justify-end gap-2">
            <Button type="button" variant="outline" size="sm" onClick={handleResetFilters}>
              <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
              Reset
            </Button>
            <Button type="submit" variant="primary" size="sm">
              Apply filters
            </Button>
          </div>
        </form>
      </SurfaceCard>

      <SurfaceCard
        title="Audit events"
        description={
          query.data?.scope === "SCOPED"
            ? "Scoped visibility excludes staff security, credentials, settings, and platform-support actions."
            : "Ordered newest first by UTC event timestamp."
        }
        headerAction={
          <Button
            variant="outline"
            size="sm"
            onClick={() => void query.refetch()}
            disabled={query.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
        }
      >
        {query.isLoading ? (
          <div className="space-y-3">
            <Skeleton className="h-12 w-full" />
            <Skeleton className="h-12 w-full" />
          </div>
        ) : query.isError ? (
          <ErrorState
            title="Could not load audit events"
            description={getMerchantErrorMessage(query.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void query.refetch()}>
                Retry
              </Button>
            }
          />
        ) : items.length === 0 ? (
          <EmptyState
            title="No audit events match your filters"
            description="Adjust filters or clear the date window to inspect older workspace activity."
          />
        ) : (
          <>
            <div className="overflow-x-auto">
              <table className="w-full min-w-[780px] border-collapse text-left text-sm">
                <thead>
                  <tr className="border-b border-border text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                    <th scope="col" className="py-2.5 pr-4">
                      Timestamp
                    </th>
                    <th scope="col" className="py-2.5 pr-4">
                      Action &amp; resource
                    </th>
                    <th scope="col" className="py-2.5 pr-4">
                      Actor
                    </th>
                    <th scope="col" className="py-2.5 pr-4">
                      Result
                    </th>
                    <th scope="col" className="py-2.5">
                      Summary
                    </th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-border">
                  {items.map((entry) => (
                    <tr key={entry.id} className="align-top">
                      <td className="whitespace-nowrap py-3 pr-4 text-xs text-ink-muted">
                        {formatIstTimestamp(entry.occurredAt)}
                      </td>
                      <td className="py-3 pr-4">
                        <div className="break-all font-mono text-xs font-semibold text-ink">
                          {entry.action}
                        </div>
                        <div className="mt-0.5 break-all font-mono text-xs text-ink-muted">
                          {entry.resource}
                        </div>
                      </td>
                      <td className="py-3 pr-4">
                        <div className="text-xs font-medium text-ink">{entry.actorType}</div>
                        <div className="break-all font-mono text-xs text-ink-muted">
                          {entry.actorId ?? "—"}
                        </div>
                        {entry.supportAccessUsed ? (
                          <div className="mt-1">
                            <Badge tone="warning">Support access</Badge>
                          </div>
                        ) : null}
                      </td>
                      <td className="py-3 pr-4">
                        <Badge tone={resultBadgeTone(entry.result)}>{entry.result}</Badge>
                      </td>
                      <td className="py-3">{renderSummaryPairs(entry)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="mt-4 flex flex-wrap items-center justify-between gap-2 border-t border-border pt-4">
              <span className="text-xs text-ink-muted">
                Page {cursorStack.length} · {items.length} event(s) shown
              </span>
              <div className="flex items-center gap-2">
                <Button
                  variant="outline"
                  size="sm"
                  disabled={cursorStack.length <= 1 || query.isFetching}
                  onClick={() => setCursorStack((prev) => prev.slice(0, -1))}
                >
                  Previous
                </Button>
                <Button
                  variant="outline"
                  size="sm"
                  disabled={!query.data?.hasMore || !query.data?.nextCursor || query.isFetching}
                  onClick={() => {
                    const next = query.data?.nextCursor;
                    if (next) setCursorStack((prev) => [...prev, next]);
                  }}
                >
                  Next
                </Button>
              </div>
            </div>
          </>
        )}
      </SurfaceCard>
    </div>
  );
}
