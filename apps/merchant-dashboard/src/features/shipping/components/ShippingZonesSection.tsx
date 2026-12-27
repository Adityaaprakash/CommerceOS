import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Edit2, Plus, Power, PowerOff, RefreshCw } from "lucide-react";
import type { ShippingZoneResponse, TaxRuleResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { listTaxRules } from "../../settings/api/settings-api";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listShippingZones, updateShippingZone } from "../api/shipping-api";
import {
  getZonePinsCount,
  summarizeShippingCod,
  summarizeShippingRate,
} from "../validation/shipping-validation";
import { ShippingZoneDialog } from "./ShippingZoneDialog";

export interface ShippingZonesSectionProps {
  readonly canManageTax: boolean;
}

export function ShippingZonesSection({ canManageTax }: ShippingZonesSectionProps) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const queryClient = useQueryClient();
  const tenantId = activeTenantId ?? "";

  const [cursorStack, setCursorStack] = useState<readonly (string | undefined)[]>([undefined]);
  const currentCursor = cursorStack[cursorStack.length - 1];

  const [dialogOpen, setDialogOpen] = useState(false);
  const [editingZone, setEditingZone] = useState<ShippingZoneResponse | null>(null);
  const [togglingZone, setTogglingZone] = useState<ShippingZoneResponse | null>(null);
  const [toggling, setToggling] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "danger";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const scopedBanner = banner && banner.tenantId === tenantId ? banner : null;

  const zonesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).shipping(),
      "zones",
      currentCursor ?? "FIRST",
    ] as const,
    queryFn: ({ signal }) =>
      listShippingZones(apiClient, { cursor: currentCursor, limit: 20 }, signal),
    enabled: Boolean(tenantId),
  });

  const taxRulesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).settings(),
      "tax-rules-active-lookup",
    ] as const,
    queryFn: ({ signal }) => listTaxRules(apiClient, { status: "ACTIVE", limit: 100 }, signal),
    enabled: Boolean(tenantId) && canManageTax,
  });

  function invalidateZones() {
    void queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).shipping(), "zones"],
    });
  }

  async function handleConfirmToggle() {
    if (!togglingZone?.id) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    const nextActive = !togglingZone.active;
    setToggling(true);
    try {
      await updateShippingZone(apiClient, togglingZone.id, togglingZone.version ?? 1, {
        active: nextActive,
      });
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "success",
        title: nextActive ? "Shipping zone activated" : "Shipping zone deactivated",
        message: nextActive
          ? "This zone is now eligible for checkout serviceability quotes."
          : "Inactive zones no longer match new checkout quotes. Historical orders keep their snapshots.",
      });
      setTogglingZone(null);
      invalidateZones();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "danger",
        title: "Could not update shipping zone",
        message: getMerchantErrorMessage(err),
      });
      setTogglingZone(null);
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setToggling(false);
    }
  }

  const items = zonesQuery.data?.items ?? [];
  const activeTaxRules: readonly TaxRuleResponse[] = taxRulesQuery.data?.items ?? [];

  return (
    <SurfaceCard
      title="Shipping zones & rates"
      description="Exact 6-digit Indian PIN serviceability, flat or contiguous weight-slab rates, COD fees/limits, and ancillary GST rule references. Historical orders preserve order-time shipping snapshots."
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Button
            variant="outline"
            size="sm"
            onClick={() => void zonesQuery.refetch()}
            disabled={zonesQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
          <Button
            variant="primary"
            size="sm"
            onClick={() => {
              setEditingZone(null);
              setDialogOpen(true);
            }}
          >
            <Plus className="h-4 w-4" aria-hidden="true" />
            New shipping zone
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

        <Alert tone="info" title="Server-authoritative checkout quotes">
          Active zones cannot share the same Indian PIN code. Shipping fees and COD eligibility are
          always computed by the backend checkout quote engine—never trusted from browser inputs.
        </Alert>

        {zonesQuery.isError ? (
          <ErrorState
            title="Unable to load shipping zones"
            description={getMerchantErrorMessage(zonesQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void zonesQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : !zonesQuery.isLoading && items.length === 0 ? (
          <div className="rounded-[8px] border border-dashed border-border bg-surface-subtle px-4 py-10 text-center">
            <p className="text-sm font-medium text-ink">No shipping zones configured</p>
            <p className="mx-auto mt-1 max-w-md text-xs text-ink-muted">
              Create your first Indian PIN shipping zone to enable checkout serviceability and
              authoritative shipping quotes.
            </p>
          </div>
        ) : (
          <DataTableContainer
            caption="Shipping zones"
            pagination={
              items.length > 0 || cursorStack.length > 1
                ? {
                    hasPrevious: cursorStack.length > 1,
                    hasNext: Boolean(zonesQuery.data?.hasMore && zonesQuery.data?.nextCursor),
                    pageLabel: `Page ${cursorStack.length}`,
                    onPrevious: () => {
                      if (cursorStack.length <= 1) return;
                      setCursorStack((prev) => prev.slice(0, -1));
                    },
                    onNext: () => {
                      const next = zonesQuery.data?.nextCursor;
                      if (!next) return;
                      setCursorStack((prev) => [...prev, next]);
                    },
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Zone</DataTableHeaderCell>
                <DataTableHeaderCell>PIN coverage</DataTableHeaderCell>
                <DataTableHeaderCell>Rate rule</DataTableHeaderCell>
                <DataTableHeaderCell>COD policy</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
              </tr>
            </thead>
            {zonesQuery.isLoading ? (
              <DataTableLoadingRows columns={6} rows={3} />
            ) : (
              <tbody>
                {items.map((zone) => (
                  <tr key={zone.id} className="border-b border-border last:border-b-0">
                    <td className="px-4 py-3 align-top">
                      <p className="font-medium text-ink">{zone.name}</p>
                      <p className="cos-tabular mt-0.5 text-xs text-ink-muted">
                        v{zone.version ?? 1} ·{" "}
                        {zone.method === "WEIGHT_SLAB" ? "Weight slab" : "Flat"}
                      </p>
                    </td>
                    <td className="cos-tabular whitespace-nowrap px-4 py-3 align-top text-ink">
                      {getZonePinsCount(zone)} PIN{getZonePinsCount(zone) === 1 ? "" : "s"}
                    </td>
                    <td className="px-4 py-3 align-top text-xs text-ink">
                      {summarizeShippingRate(zone)}
                    </td>
                    <td className="px-4 py-3 align-top text-xs text-ink">
                      {summarizeShippingCod(zone)}
                    </td>
                    <td className="px-4 py-3 align-top">
                      <Badge tone={zone.active ? "success" : "neutral"}>
                        {zone.active ? "Active" : "Inactive"}
                      </Badge>
                    </td>
                    <td className="px-4 py-3 text-right align-top">
                      <div className="inline-flex flex-wrap items-center justify-end gap-1.5">
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() => {
                            setEditingZone(zone);
                            setDialogOpen(true);
                          }}
                        >
                          <Edit2 className="h-3.5 w-3.5" aria-hidden="true" />
                          Edit
                        </Button>
                        <Button variant="outline" size="sm" onClick={() => setTogglingZone(zone)}>
                          {zone.active ? (
                            <>
                              <PowerOff className="h-3.5 w-3.5" aria-hidden="true" />
                              Deactivate
                            </>
                          ) : (
                            <>
                              <Power className="h-3.5 w-3.5" aria-hidden="true" />
                              Activate
                            </>
                          )}
                        </Button>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            )}
          </DataTableContainer>
        )}

        <ShippingZoneDialog
          open={dialogOpen}
          zone={editingZone}
          taxRules={activeTaxRules}
          canSelectTaxRule={canManageTax}
          onClose={() => setDialogOpen(false)}
          onSaved={(_, mode) => {
            setDialogOpen(false);
            setBanner({
              tenantId,
              tone: "success",
              title: mode === "created" ? "Shipping zone created" : "Shipping zone updated",
              message:
                "Changes apply prospectively to new checkout quotes. Historical orders keep their snapshots.",
            });
            invalidateZones();
          }}
        />

        <ConfirmDialog
          open={Boolean(togglingZone)}
          onClose={() => setTogglingZone(null)}
          onConfirm={() => void handleConfirmToggle()}
          title={togglingZone?.active ? "Deactivate shipping zone?" : "Activate shipping zone?"}
          description={
            togglingZone?.active
              ? "PIN codes covered by this zone will stop matching checkout serviceability unless covered by another active zone."
              : "Activating fails cleanly if any PIN code overlaps another active shipping zone."
          }
          confirmLabel={togglingZone?.active ? "Deactivate zone" : "Activate zone"}
          destructive={Boolean(togglingZone?.active)}
          loading={toggling}
        />
      </div>
    </SurfaceCard>
  );
}
