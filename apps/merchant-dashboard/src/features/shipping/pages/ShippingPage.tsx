import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { ShippingConnectionView, ShippingMode } from "@commerceos/api-client";
import { Alert, Button, EmptyState, ErrorState, Skeleton, cn } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useStepUp } from "../../mfa/StepUpContext";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  disableShippingConnection,
  listShippingConnections,
  testShippingConnection,
} from "../api/shipping-api";
import { ShippingConnectionCard } from "../components/ShippingConnectionCard";
import { ShippingConnectionDialog } from "../components/ShippingConnectionDialog";
import { ShippingZonesSection } from "../components/ShippingZonesSection";

type ShippingTabId = "zones" | "shiprocket";

export function ShippingPage() {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const queryClient = useQueryClient();
  const {
    activeTenantId,
    activeWorkspace,
    status: workspaceStatus,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const evaluator = useMemo(
    () => createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready"),
    [activeWorkspace, workspaceStatus],
  );
  const canManageZones = evaluator.hasPermission("INVENTORY_MANAGE");
  const canManageIntegrations = evaluator.hasPermission("INTEGRATIONS_MANAGE");
  const canManageTax = evaluator.hasPermission("TAX_MANAGE");
  const canAccessSettings = evaluator.canAccessRoute("settings");

  const defaultTab: ShippingTabId = canManageZones ? "zones" : "shiprocket";
  const [selectedTab, setSelectedTab] = useState<ShippingTabId>(defaultTab);
  const activeTab: ShippingTabId =
    selectedTab === "zones" && !canManageZones
      ? "shiprocket"
      : selectedTab === "shiprocket" && !canManageIntegrations
        ? "zones"
        : selectedTab;

  const [dialogState, setDialogState] = useState<{
    readonly mode: ShippingMode;
    readonly existing: ShippingConnectionView | null;
  } | null>(null);
  const [testingMode, setTestingMode] = useState<ShippingMode | null>(null);
  const [disablingConn, setDisablingConn] = useState<ShippingConnectionView | null>(null);
  const [disableLoading, setDisableLoading] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const scopedBanner = banner && banner.tenantId === tenantId ? banner : null;

  const connectionsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).shipping(), "connections"] as const,
    queryFn: ({ signal }) => listShippingConnections(apiClient, signal),
    enabled: Boolean(tenantId) && canManageIntegrations,
  });

  function pickByMode(
    conns: readonly ShippingConnectionView[],
    mode: ShippingMode,
  ): ShippingConnectionView | null {
    const matching = conns.filter((c) => c.provider === "SHIPROCKET" && c.mode === mode);
    return matching.find((c) => c.status === "ACTIVE") ?? matching[0] ?? null;
  }

  function invalidateConnections() {
    void queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).shipping(), "connections"],
    });
  }

  async function handleTestConnection(mode: ShippingMode) {
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setTestingMode(mode);
    setBanner(null);
    try {
      let result;
      try {
        result = await testShippingConnection(apiClient, mode);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const stepUp = await requestStepUp({
            reason: `Confirm your identity to test the Shiprocket ${mode} connection.`,
            requiredPermission: "INTEGRATIONS_MANAGE",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!stepUp.ok) {
            setBanner({
              tenantId,
              tone: "info",
              title: "Connection test cancelled",
              message: "Step-up verification was cancelled before contacting Shiprocket.",
            });
            return;
          }
          result = await testShippingConnection(apiClient, mode);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      const valid = result.validationStatus === "VERIFIED";
      setBanner({
        tenantId,
        tone: valid ? "success" : "danger",
        title: valid
          ? `Shiprocket ${mode} credentials verified`
          : `Shiprocket ${mode} validation failed`,
        message:
          result.message ?? (valid ? "Shipping credentials verified." : "Validation failed."),
      });
      invalidateConnections();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "danger",
        title: `Could not test Shiprocket ${mode} connection`,
        message: getMerchantErrorMessage(err),
      });
      invalidateConnections();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setTestingMode(null);
    }
  }

  async function handleConfirmDisable() {
    if (!disablingConn?.id) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setDisableLoading(true);
    setBanner(null);
    try {
      try {
        await disableShippingConnection(apiClient, disablingConn.id, disablingConn.version ?? 1);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const stepUp = await requestStepUp({
            reason: `Confirm your identity to disable the Shiprocket ${disablingConn.mode} connection.`,
            requiredPermission: "INTEGRATIONS_MANAGE",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!stepUp.ok) {
            setDisablingConn(null);
            setBanner({
              tenantId,
              tone: "info",
              title: "Disable action cancelled",
              message: "Step-up verification was cancelled. The connection remains active.",
            });
            return;
          }
          await disableShippingConnection(apiClient, disablingConn.id, disablingConn.version ?? 1);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "success",
        title: `Shiprocket ${disablingConn.mode} connection disabled`,
        message: "New courier bookings will no longer use this connection until reconfigured.",
      });
      setDisablingConn(null);
      invalidateConnections();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setDisablingConn(null);
      setBanner({
        tenantId,
        tone: "danger",
        title: "Could not disable Shiprocket connection",
        message: getMerchantErrorMessage(err),
      });
      invalidateConnections();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setDisableLoading(false);
    }
  }

  const allConnections = connectionsQuery.data?.connections ?? [];
  const testConn = pickByMode(allConnections, "TEST");
  const liveConn = pickByMode(allConnections, "LIVE");

  return (
    <div className="space-y-6">
      <PageHeader
        title="Shipping & courier integrations"
        description="Configure Indian PIN shipping zones, flat or weight-slab rates, COD policies, and encrypted Shiprocket courier credentials."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Shipping" }]}
        actions={
          canAccessSettings ? (
            <Link
              to="/settings"
              className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              Store &amp; tax settings
            </Link>
          ) : undefined
        }
      />

      {!canManageZones && !canManageIntegrations ? (
        <SurfaceCard title="Shipping access restricted">
          <EmptyState
            title="Shipping configuration requires Inventory Manage or Integrations Manage"
            description="Contact your workspace owner to manage shipping zones or Shiprocket credentials."
          />
        </SurfaceCard>
      ) : (
        <>
          <div
            role="tablist"
            aria-label="Shipping sections"
            className="flex flex-wrap gap-2 border-b border-border pb-3"
          >
            {canManageZones ? (
              <button
                type="button"
                role="tab"
                id="shipping-tab-zones"
                aria-selected={activeTab === "zones"}
                aria-controls="shipping-panel-zones"
                onClick={() => setSelectedTab("zones")}
                className={cn(
                  "min-h-10 rounded-[6px] border px-4 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                  activeTab === "zones"
                    ? "border-accent bg-accent text-on-accent"
                    : "border-border bg-surface text-ink hover:bg-surface-subtle",
                )}
              >
                Shipping zones
              </button>
            ) : null}
            {canManageIntegrations ? (
              <button
                type="button"
                role="tab"
                id="shipping-tab-shiprocket"
                aria-selected={activeTab === "shiprocket"}
                aria-controls="shipping-panel-shiprocket"
                onClick={() => setSelectedTab("shiprocket")}
                className={cn(
                  "min-h-10 rounded-[6px] border px-4 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                  activeTab === "shiprocket"
                    ? "border-accent bg-accent text-on-accent"
                    : "border-border bg-surface text-ink hover:bg-surface-subtle",
                )}
              >
                Shiprocket integration
              </button>
            ) : null}
          </div>

          {activeTab === "zones" && canManageZones ? (
            <div id="shipping-panel-zones" role="tabpanel" aria-labelledby="shipping-tab-zones">
              <ShippingZonesSection key={`zones-${tenantId}`} canManageTax={canManageTax} />
            </div>
          ) : null}

          {activeTab === "shiprocket" && canManageIntegrations ? (
            <div
              id="shipping-panel-shiprocket"
              role="tabpanel"
              aria-labelledby="shipping-tab-shiprocket"
              className="space-y-6"
            >
              {scopedBanner ? (
                <Alert tone={scopedBanner.tone} title={scopedBanner.title}>
                  {scopedBanner.message}
                </Alert>
              ) : null}

              <Alert tone="info" title="External courier verification status">
                Local and CI environments validate connections against a synthetic provider double.
                Live Shiprocket verification remains externally pending (
                <span className="break-all font-mono text-xs">
                  REAL_SHIPROCKET_VERIFICATION_PENDING
                </span>
                ). Do not create real shipments, pickups, or AWBs during testing.
              </Alert>

              {connectionsQuery.isLoading ? (
                <SurfaceCard title="Loading Shiprocket connections">
                  <div className="space-y-3">
                    <Skeleton className="h-5 w-48" />
                    <Skeleton className="h-24 w-full" />
                  </div>
                </SurfaceCard>
              ) : connectionsQuery.isError ? (
                <SurfaceCard title="Shiprocket connections unavailable">
                  <ErrorState
                    title="Could not load Shiprocket connections"
                    description={getMerchantErrorMessage(connectionsQuery.error)}
                    action={
                      <Button
                        variant="outline"
                        size="sm"
                        onClick={() => void connectionsQuery.refetch()}
                      >
                        <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                        Retry
                      </Button>
                    }
                  />
                </SurfaceCard>
              ) : (
                <>
                  <ShippingConnectionCard
                    mode="TEST"
                    connection={testConn}
                    testing={testingMode === "TEST"}
                    disabling={disableLoading && disablingConn?.id === testConn?.id}
                    busyOther={
                      testingMode === "LIVE" ||
                      (disableLoading && disablingConn?.id !== testConn?.id)
                    }
                    onConfigureOrRotate={(mode, existing) => setDialogState({ mode, existing })}
                    onTest={(mode) => void handleTestConnection(mode)}
                    onDisable={(conn) => setDisablingConn(conn)}
                  />
                  <ShippingConnectionCard
                    mode="LIVE"
                    connection={liveConn}
                    testing={testingMode === "LIVE"}
                    disabling={disableLoading && disablingConn?.id === liveConn?.id}
                    busyOther={
                      testingMode === "TEST" ||
                      (disableLoading && disablingConn?.id !== liveConn?.id)
                    }
                    onConfigureOrRotate={(mode, existing) => setDialogState({ mode, existing })}
                    onTest={(mode) => void handleTestConnection(mode)}
                    onDisable={(conn) => setDisablingConn(conn)}
                  />
                </>
              )}

              <ShippingConnectionDialog
                key={`ship-dlg-${tenantId}`}
                open={dialogState !== null}
                mode={dialogState?.mode ?? "TEST"}
                existingConnection={dialogState?.existing ?? null}
                onClose={() => setDialogState(null)}
                onSaved={(saved, action) => {
                  setDialogState(null);
                  setBanner({
                    tenantId,
                    tone: "success",
                    title:
                      action === "rotated"
                        ? `Shiprocket ${saved.mode} credentials rotated`
                        : `Shiprocket ${saved.mode} connection configured`,
                    message:
                      "Credentials are encrypted and stored as unverified. Run Test connection to verify courier access.",
                  });
                  invalidateConnections();
                }}
              />

              <ConfirmDialog
                open={Boolean(disablingConn)}
                onClose={() => setDisablingConn(null)}
                onConfirm={() => void handleConfirmDisable()}
                title={`Disable Shiprocket ${disablingConn?.mode ?? ""} connection?`}
                description="Disabling stops new courier bookings on this connection. The server blocks disablement if unresolved external shipping operations remain active. Step-up MFA is required."
                confirmLabel="Disable connection"
                destructive
                loading={disableLoading}
              />
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}
