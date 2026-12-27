import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { PaymentConnectionView, PaymentMode } from "@commerceos/api-client";
import { Alert, Button, EmptyState, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useStepUp } from "../../mfa/StepUpContext";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  disablePaymentConnection,
  listPaymentConnections,
  testPaymentConnection,
} from "../api/payments-api";
import { PaymentConnectionCard } from "../components/PaymentConnectionCard";
import { PaymentConnectionDialog } from "../components/PaymentConnectionDialog";

export function PaymentsPage() {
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
  const canManageIntegrations = evaluator.hasPermission("INTEGRATIONS_MANAGE");
  const canAccessSettings = evaluator.canAccessRoute("settings");
  const canAccessShipping = evaluator.canAccessRoute("shipping");
  const canAccessOrders = evaluator.canAccessRoute("orders");

  const [dialogState, setDialogState] = useState<{
    readonly mode: PaymentMode;
    readonly existing: PaymentConnectionView | null;
  } | null>(null);
  const [testingMode, setTestingMode] = useState<PaymentMode | null>(null);
  const [disablingConn, setDisablingConn] = useState<PaymentConnectionView | null>(null);
  const [disableLoading, setDisableLoading] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const scopedBanner = banner && banner.tenantId === tenantId ? banner : null;

  const connectionsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).payments(), "connections"] as const,
    queryFn: ({ signal }) => listPaymentConnections(apiClient, signal),
    enabled: Boolean(tenantId) && canManageIntegrations,
  });

  function pickActiveByMode(
    connections: readonly PaymentConnectionView[],
    mode: PaymentMode,
  ): PaymentConnectionView | null {
    const matching = connections.filter((c) => c.provider === "RAZORPAY" && c.mode === mode);
    const active = matching.find((c) => c.status === "ACTIVE");
    if (active) return active;
    return matching[0] ?? null;
  }

  function invalidateConnections() {
    void queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).payments(),
    });
  }

  async function handleTestConnection(mode: PaymentMode) {
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setTestingMode(mode);
    setBanner(null);
    try {
      let result;
      try {
        result = await testPaymentConnection(apiClient, mode);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const stepUp = await requestStepUp({
            reason: `Confirm your identity to test the Razorpay ${mode} connection.`,
            requiredPermission: "INTEGRATIONS_MANAGE",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!stepUp.ok) {
            setBanner({
              tenantId,
              tone: "info",
              title: "Connection test cancelled",
              message: "Step-up verification was cancelled before contacting the payment gateway.",
            });
            return;
          }
          result = await testPaymentConnection(apiClient, mode);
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
          ? `Razorpay ${mode} credentials verified`
          : `Razorpay ${mode} validation failed`,
        message: result.safeSummary ?? (valid ? "Credentials verified." : "Validation failed."),
      });
      invalidateConnections();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "danger",
        title: `Could not test Razorpay ${mode} connection`,
        message: getMerchantErrorMessage(err),
      });
      invalidateConnections();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setTestingMode(null);
      }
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
        await disablePaymentConnection(apiClient, disablingConn.id, disablingConn.version ?? 1);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const stepUp = await requestStepUp({
            reason: `Confirm your identity to disable the Razorpay ${disablingConn.mode} connection.`,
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
          await disablePaymentConnection(apiClient, disablingConn.id, disablingConn.version ?? 1);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      setBanner({
        tenantId,
        tone: "success",
        title: `Razorpay ${disablingConn.mode} connection disabled`,
        message: "New checkouts can no longer use this connection until reconfigured.",
      });
      setDisablingConn(null);
      invalidateConnections();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setDisablingConn(null);
      setBanner({
        tenantId,
        tone: "danger",
        title: "Could not disable connection",
        message: getMerchantErrorMessage(err),
      });
      invalidateConnections();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setDisableLoading(false);
      }
    }
  }

  const allConnections = connectionsQuery.data?.connections ?? [];
  const testConn = pickActiveByMode(allConnections, "TEST");
  const liveConn = pickActiveByMode(allConnections, "LIVE");

  return (
    <div className="space-y-6">
      <PageHeader
        title="Payment integrations"
        description="Manage merchant-owned Razorpay Sandbox (TEST) and Production (LIVE) connections with envelope-encrypted credentials and step-up MFA."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Payments" }]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {canManageIntegrations ? (
              <Button
                variant="outline"
                size="sm"
                onClick={() => void connectionsQuery.refetch()}
                disabled={connectionsQuery.isFetching}
              >
                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                Refresh
              </Button>
            ) : null}
            {canAccessOrders ? (
              <Link
                to="/orders/reconciliation"
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                Payment &amp; COD reconciliation
              </Link>
            ) : null}
          </div>
        }
      />

      {scopedBanner ? (
        <Alert tone={scopedBanner.tone} title={scopedBanner.title}>
          {scopedBanner.message}
        </Alert>
      ) : null}

      <Alert tone="info" title="Sandbox & external verification status">
        Non-production environments validate connections against a synthetic Razorpay provider
        double. Real merchant Razorpay TEST/LIVE verification remains externally pending (
        <span className="break-all font-mono text-xs">REAL_RAZORPAY_TEST_VERIFICATION_PENDING</span>
        ). CommerceOS never stores pooled platform merchant funds.
      </Alert>

      {!canManageIntegrations ? (
        <SurfaceCard title="Gateway credentials restricted">
          <EmptyState
            title="Managing payment credentials requires Integrations Manage permission"
            description="Only authorized workspace owners can view connection metadata, rotate Razorpay keys, test connectivity, or disable payment connections. Finance and operations teams can review captured payments and COD collections in Reconciliation."
            action={
              canAccessOrders ? (
                <Link
                  to="/orders/reconciliation"
                  className="inline-flex min-h-10 items-center rounded-[6px] bg-accent px-4 text-sm font-medium text-on-accent hover:opacity-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Open reconciliation
                </Link>
              ) : undefined
            }
          />
        </SurfaceCard>
      ) : connectionsQuery.isLoading ? (
        <SurfaceCard title="Loading payment connections">
          <div className="space-y-3">
            <Skeleton className="h-5 w-48" />
            <Skeleton className="h-24 w-full" />
          </div>
        </SurfaceCard>
      ) : connectionsQuery.isError ? (
        <SurfaceCard title="Payment connections unavailable">
          <ErrorState
            title="Could not load payment connections"
            description={getMerchantErrorMessage(connectionsQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void connectionsQuery.refetch()}>
                Retry
              </Button>
            }
          />
        </SurfaceCard>
      ) : (
        <div className="space-y-6">
          <PaymentConnectionCard
            mode="TEST"
            connection={testConn}
            testing={testingMode === "TEST"}
            disabling={disableLoading && disablingConn?.id === testConn?.id}
            busyOther={
              testingMode === "LIVE" || (disableLoading && disablingConn?.id !== testConn?.id)
            }
            onConfigureOrRotate={(mode, existing) => setDialogState({ mode, existing })}
            onTest={(mode) => void handleTestConnection(mode)}
            onDisable={(conn) => setDisablingConn(conn)}
          />

          <PaymentConnectionCard
            mode="LIVE"
            connection={liveConn}
            testing={testingMode === "LIVE"}
            disabling={disableLoading && disablingConn?.id === liveConn?.id}
            busyOther={
              testingMode === "TEST" || (disableLoading && disablingConn?.id !== liveConn?.id)
            }
            onConfigureOrRotate={(mode, existing) => setDialogState({ mode, existing })}
            onTest={(mode) => void handleTestConnection(mode)}
            onDisable={(conn) => setDisablingConn(conn)}
          />
        </div>
      )}

      <SurfaceCard
        title="Cash on Delivery (COD) configuration boundary"
        description="COD controls are separated cleanly across store settings, shipping zones, and order reconciliation."
      >
        <div className="flex flex-wrap items-center justify-between gap-4 text-sm text-ink-muted">
          <p className="max-w-prose">
            Enable or disable store-wide Cash on Delivery under <strong>Settings</strong>, configure
            PIN-level COD fees and order limits under <strong>Shipping</strong>, and reconcile COD
            remittances under <strong>Orders &rarr; Reconciliation</strong>.
          </p>
          <div className="flex flex-wrap items-center gap-2">
            {canAccessSettings ? (
              <Link
                to="/settings"
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                Open Settings
              </Link>
            ) : null}
            {canAccessShipping ? (
              <Link
                to="/shipping"
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                Open Shipping
              </Link>
            ) : null}
          </div>
        </div>
      </SurfaceCard>

      {canManageIntegrations ? (
        <>
          <PaymentConnectionDialog
            key={`pay-dlg-${tenantId}`}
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
                    ? `Razorpay ${saved.mode} credentials rotated`
                    : `Razorpay ${saved.mode} connection configured`,
                message:
                  "Credentials are encrypted and stored as unverified. Run Test connection to confirm gateway access.",
              });
              invalidateConnections();
            }}
          />

          <ConfirmDialog
            open={Boolean(disablingConn)}
            onClose={() => setDisablingConn(null)}
            onConfirm={() => void handleConfirmDisable()}
            title={`Disable Razorpay ${disablingConn?.mode ?? ""} connection?`}
            description="Disabling stops new checkouts from using this connection. The server blocks disablement if unresolved payment attempts or refunds remain active. Step-up MFA is required."
            confirmLabel="Disable connection"
            destructive
            loading={disableLoading}
          />
        </>
      ) : null}
    </div>
  );
}
