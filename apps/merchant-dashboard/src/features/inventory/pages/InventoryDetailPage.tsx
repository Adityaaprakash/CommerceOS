import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { ArrowLeft, RefreshCw } from "lucide-react";
import { Alert, Badge, Button, EmptyState, ErrorState } from "@commerceos/ui";
import type { StockMovementResponse } from "@commerceos/api-client";
import { Link, useParams } from "react-router";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { getInventoryItem, listInventoryMovements } from "../api/inventory-api";
import { StockAdjustmentDialog } from "../components/StockAdjustmentDialog";
import {
  formatInventoryTimestamp,
  formatMovementType,
  formatSignedQuantity,
  inventoryStatus,
} from "../inventory-format";

const MOVEMENT_PAGE_SIZE = 20;

function Balance({
  label,
  value,
  hint,
}: {
  readonly label: string;
  readonly value: number | undefined;
  readonly hint: string;
}) {
  return (
    <div className="rounded-[6px] border border-border bg-surface-subtle p-3">
      <p className="text-xs font-medium text-ink-muted">{label}</p>
      <p className="cos-tabular mt-1 text-xl font-semibold text-ink">{value ?? "—"}</p>
      <p className="mt-1 text-xs text-ink-muted">{hint}</p>
    </div>
  );
}

function MovementChanges({ movement }: { readonly movement: StockMovementResponse }) {
  const changes = [
    ["On hand", movement.deltaOnHand] as const,
    ["Reserved", movement.deltaReserved] as const,
    ["Allocated", movement.deltaAllocated] as const,
    ["Quarantine", movement.deltaQuarantine] as const,
  ].filter((entry) => entry[1] !== undefined && entry[1] !== 0);
  return changes.length ? (
    <div className="space-y-0.5 text-xs">
      {changes.map(([label, value]) => (
        <span key={label} className="mr-2 inline-block whitespace-nowrap">
          <span className="text-ink-muted">{label}: </span>
          <span className={(value ?? 0) < 0 ? "text-danger" : "text-success"}>
            {formatSignedQuantity(value)}
          </span>
        </span>
      ))}
    </div>
  ) : (
    <span className="text-xs text-ink-muted">No bucket change recorded</span>
  );
}

export function InventoryDetailPage() {
  const { inventoryId = "" } = useParams();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const [adjustmentTenant, setAdjustmentTenant] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{
    readonly tenantId: string;
    readonly message: string;
  } | null>(null);
  const scopeKey = `${tenantId}|${inventoryId}`;
  const [pagination, setPagination] = useState<{
    readonly scopeKey: string;
    readonly cursors: readonly (string | undefined)[];
  }>({ scopeKey, cursors: [undefined] });
  const cursors = pagination.scopeKey === scopeKey ? pagination.cursors : [undefined];
  const cursor = cursors[cursors.length - 1];
  const itemQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).inventoryDetail(inventoryId),
    queryFn: ({ signal }) => getInventoryItem(apiClient, inventoryId, signal),
    enabled: Boolean(tenantId && inventoryId),
  });
  const movementsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).inventoryMovements(inventoryId),
      { cursor: cursor ?? null },
    ] as const,
    queryFn: ({ signal }) =>
      listInventoryMovements(apiClient, inventoryId, { cursor, limit: MOVEMENT_PAGE_SIZE }, signal),
    enabled: Boolean(tenantId && inventoryId && itemQuery.isSuccess),
  });
  const movements = useMemo(() => movementsQuery.data?.items ?? [], [movementsQuery.data?.items]);
  const item = itemQuery.data;
  const status = item ? inventoryStatus(item) : null;
  const invalidCursor =
    Boolean(cursor) &&
    isMerchantApiError(movementsQuery.error) &&
    (movementsQuery.error.status === 400 || movementsQuery.error.kind === "VALIDATION");

  if (!inventoryId)
    return (
      <ErrorState
        title="Inventory record unavailable"
        description="The route is missing an inventory identifier."
        action={
          <Button asChild variant="outline">
            <Link to="/inventory">Return to inventory</Link>
          </Button>
        }
      />
    );
  if (itemQuery.isError)
    return (
      <ErrorState
        title="Unable to load inventory record"
        description={getMerchantErrorMessage(itemQuery.error)}
        action={
          <Button asChild variant="outline">
            <Link to="/inventory">Return to inventory</Link>
          </Button>
        }
      />
    );

  return (
    <div className="space-y-6">
      <PageHeader
        title={item?.productTitle || "Inventory record"}
        description={`SKU ${item?.sku || "—"} · ${activeWorkspace?.name ?? "active workspace"}`}
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Inventory", to: "/inventory" },
          { label: item?.sku || "Details" },
        ]}
        actions={
          <div className="flex flex-wrap gap-2">
            <Button asChild variant="outline">
              <Link to="/inventory">
                <ArrowLeft className="h-4 w-4" aria-hidden="true" />
                All inventory
              </Link>
            </Button>
            <Button
              variant="outline"
              onClick={() => {
                void itemQuery.refetch();
                void movementsQuery.refetch();
              }}
              loading={itemQuery.isFetching || movementsQuery.isFetching}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
            <PermissionGate anyOf={["INVENTORY_MANAGE", "INVENTORY_FULFILMENT_ADJUST"]}>
              {item ? (
                <Button onClick={() => setAdjustmentTenant(tenantId)}>Adjust stock</Button>
              ) : null}
            </PermissionGate>
          </div>
        }
      />
      {feedback?.tenantId === tenantId ? (
        <Alert
          tone="success"
          title="Stock adjusted"
          action={
            <Button variant="ghost" onClick={() => setFeedback(null)}>
              Dismiss
            </Button>
          }
        >
          {feedback.message}
        </Alert>
      ) : null}
      {itemQuery.isLoading || !item ? (
        <SurfaceCard>
          <p className="py-10 text-sm text-ink-muted" role="status">
            Loading authoritative inventory balance…
          </p>
        </SurfaceCard>
      ) : (
        <>
          <SurfaceCard
            title="Current balance"
            description={`Version ${item.version ?? "—"} · Updated ${formatInventoryTimestamp(item.updatedAt)}`}
            headerAction={<Badge tone={status?.tone}>{status?.label}</Badge>}
          >
            <div className="grid grid-cols-2 gap-3 lg:grid-cols-5">
              <Balance
                label="On hand"
                value={item.onHand}
                hint="Sellable physical stock before commitments"
              />
              <Balance label="Reserved" value={item.reserved} hint="Held for reservations" />
              <Balance label="Allocated" value={item.allocated} hint="Committed to fulfilment" />
              <Balance
                label="Quarantine"
                value={item.quarantine}
                hint="Separate non-sellable stock"
              />
              <Balance
                label="Available"
                value={item.available}
                hint="Authoritative sellable stock"
              />
            </div>
            <p className="mt-4 text-sm text-ink-muted">
              Location:{" "}
              <span className="font-medium text-ink">
                {item.locationName || item.locationCode || "—"}
              </span>{" "}
              · Low-stock threshold:{" "}
              <span className="cos-tabular font-medium text-ink">{item.threshold ?? "—"}</span>
            </p>
            <PermissionGate anyOf={["CATALOG_READ"]}>
              {item.productId ? (
                <Button asChild variant="outline" className="mt-4">
                  <Link to={`/products/${encodeURIComponent(item.productId)}`}>View product</Link>
                </Button>
              ) : null}
            </PermissionGate>
          </SurfaceCard>
          <SurfaceCard
            title="Movement history"
            description="Read-only stock changes, newest first. Each entry shows the buckets affected and their resulting balances."
          >
            {movementsQuery.isError ? (
              <ErrorState
                title="Unable to load movement history"
                description={getMerchantErrorMessage(movementsQuery.error)}
                action={
                  <Button
                    variant="outline"
                    onClick={() =>
                      invalidCursor
                        ? setPagination({ scopeKey, cursors: [undefined] })
                        : void movementsQuery.refetch()
                    }
                  >
                    {invalidCursor ? "Reset to first page" : "Retry"}
                  </Button>
                }
              />
            ) : (
              <DataTableContainer
                caption="Immutable stock movement history"
                pagination={
                  movements.length || cursors.length > 1
                    ? {
                        hasPrevious: cursors.length > 1 && !movementsQuery.isFetching,
                        hasNext:
                          Boolean(movementsQuery.data?.hasMore) && !movementsQuery.isFetching,
                        onPrevious: () =>
                          setPagination({ scopeKey, cursors: cursors.slice(0, -1) }),
                        onNext: () => {
                          const next = movementsQuery.data?.nextCursor;
                          if (next) setPagination({ scopeKey, cursors: [...cursors, next] });
                        },
                        pageLabel: `Page ${cursors.length} (${movements.length} entries)`,
                      }
                    : undefined
                }
              >
                <thead>
                  <tr>
                    <DataTableHeaderCell>When</DataTableHeaderCell>
                    <DataTableHeaderCell>Movement</DataTableHeaderCell>
                    <DataTableHeaderCell>Bucket change</DataTableHeaderCell>
                    <DataTableHeaderCell>Resulting balances</DataTableHeaderCell>
                    <DataTableHeaderCell>Reason</DataTableHeaderCell>
                    <DataTableHeaderCell>Reference</DataTableHeaderCell>
                    <DataTableHeaderCell>Actor</DataTableHeaderCell>
                  </tr>
                </thead>
                {movementsQuery.isLoading ? (
                  <DataTableLoadingRows columns={7} rows={5} />
                ) : movements.length === 0 ? (
                  <tbody>
                    <tr>
                      <td colSpan={7} className="p-6">
                        <EmptyState
                          title="No movement history"
                          description="No immutable ledger entries are available for this record."
                        />
                      </td>
                    </tr>
                  </tbody>
                ) : (
                  <tbody>
                    {movements.map((movement) => (
                      <tr
                        key={movement.id}
                        className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                      >
                        <td className="whitespace-nowrap px-4 py-3 text-xs text-ink-muted">
                          {formatInventoryTimestamp(movement.occurredAt)}
                        </td>
                        <td className="px-4 py-3">
                          <span className="font-medium text-ink">
                            {formatMovementType(movement.type)}
                          </span>
                        </td>
                        <td className="min-w-[220px] px-4 py-3">
                          <MovementChanges movement={movement} />
                        </td>
                        <td className="min-w-[220px] px-4 py-3 text-xs text-ink-muted">
                          On hand: {movement.resultingOnHand ?? "—"} · Reserved:{" "}
                          {movement.resultingReserved ?? "—"} · Allocated:{" "}
                          {movement.resultingAllocated ?? "—"} · Quarantine:{" "}
                          {movement.resultingQuarantine ?? "—"}
                        </td>
                        <td className="min-w-[180px] px-4 py-3 text-sm text-ink-muted">
                          {movement.reason || "—"}
                        </td>
                        <td className="px-4 py-3 text-xs text-ink-muted">
                          <span className="block">{movement.referenceType || "—"}</span>
                        </td>
                        <td className="whitespace-nowrap px-4 py-3 text-xs text-ink-muted">
                          {movement.actorType || "—"}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                )}
              </DataTableContainer>
            )}
          </SurfaceCard>
        </>
      )}
      {adjustmentTenant === tenantId && tenantId ? (
        <StockAdjustmentDialog
          key={`${tenantId}|${inventoryId}`}
          inventoryId={inventoryId}
          onClose={() => setAdjustmentTenant(null)}
          onSuccess={(message) => setFeedback({ tenantId, message })}
        />
      ) : null}
    </div>
  );
}
