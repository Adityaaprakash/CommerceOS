import { useCallback, useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import type { MerchantSettingsResponse } from "@commerceos/api-client";
import { Alert, Button, EmptyState, ErrorState, Skeleton, cn } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getMerchantSettings } from "../api/settings-api";
import { GstSettingsSection } from "../components/GstSettingsSection";
import { StoreSettingsSection } from "../components/StoreSettingsSection";
import { TaxRulesSection } from "../components/TaxRulesSection";

type SettingsTabId = "store" | "tax-rules";

export function SettingsPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const queryClient = useQueryClient();
  const tenantId = activeTenantId ?? "";

  const evaluator = useMemo(
    () => createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready"),
    [activeWorkspace, workspaceStatus],
  );
  const canManageStore = evaluator.hasPermission("STORE_SETTINGS_MANAGE");
  const canManageTax = evaluator.hasPermission("TAX_MANAGE");
  const canEditGst = canManageStore && canManageTax;
  const canAccessPayments = evaluator.canAccessRoute("payments");
  const canAccessShipping = evaluator.canAccessRoute("shipping");
  const canAccessDomains = evaluator.canAccessRoute("domains");

  const defaultTab: SettingsTabId = canManageStore ? "store" : "tax-rules";
  const [selectedTab, setSelectedTab] = useState<SettingsTabId>(defaultTab);
  const activeTab: SettingsTabId =
    selectedTab === "store" && !canManageStore
      ? "tax-rules"
      : selectedTab === "tax-rules" && !canManageTax
        ? "store"
        : selectedTab;

  const [storeDirty, setStoreDirty] = useState(false);
  const [gstDirty, setGstDirty] = useState(false);
  const [pendingTab, setPendingTab] = useState<SettingsTabId | null>(null);
  const hasUnsavedSettings = storeDirty || gstDirty;

  useEffect(() => {
    if (!hasUnsavedSettings) return;
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = "";
    };
    window.addEventListener("beforeunload", onBeforeUnload);
    return () => window.removeEventListener("beforeunload", onBeforeUnload);
  }, [hasUnsavedSettings]);

  const settingsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).settings(), "detail"] as const,
    queryFn: ({ signal }) => getMerchantSettings(apiClient, signal),
    enabled: Boolean(tenantId) && canManageStore,
  });

  const handleStoreDirty = useCallback((dirty: boolean) => setStoreDirty(dirty), []);
  const handleGstDirty = useCallback((dirty: boolean) => setGstDirty(dirty), []);

  const handleSavedSettings = useCallback(
    (updated: MerchantSettingsResponse) => {
      queryClient.setQueryData(
        [...merchantQueryKeys.tenant(tenantId).settings(), "detail"],
        updated,
      );
    },
    [queryClient, tenantId],
  );

  const handleReloadSettings = useCallback(async () => {
    const result = await settingsQuery.refetch();
    return result.data;
  }, [settingsQuery]);

  function requestTabChange(nextTab: SettingsTabId) {
    if (nextTab === activeTab) return;
    if (activeTab === "store" && hasUnsavedSettings) {
      setPendingTab(nextTab);
      return;
    }
    setSelectedTab(nextTab);
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Settings"
        description="Manage store contact details, operational preferences, India GST registration, and prospective GST tax rules."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Settings" }]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {canAccessPayments ? (
              <Link
                to="/payments"
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                Payment integrations
              </Link>
            ) : null}
            {canAccessShipping ? (
              <Link
                to="/shipping"
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                Shipping &amp; zones
              </Link>
            ) : null}
            {canAccessDomains ? (
              <Link
                to="/domains"
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                Domains
              </Link>
            ) : null}
          </div>
        }
      />

      {!canManageStore && !canManageTax ? (
        <SurfaceCard title="Settings access scope">
          <EmptyState
            title="Store and tax configuration require additional permissions"
            description="Your current role can access theme publishing, which is deferred to a later release. Contact your workspace owner for Store Settings Manage or Tax Manage access."
          />
        </SurfaceCard>
      ) : (
        <>
          <div
            role="tablist"
            aria-label="Settings sections"
            className="flex flex-wrap gap-2 border-b border-border pb-3"
          >
            {canManageStore ? (
              <button
                type="button"
                role="tab"
                id="settings-tab-store"
                aria-selected={activeTab === "store"}
                aria-controls="settings-panel-store"
                onClick={() => requestTabChange("store")}
                className={cn(
                  "min-h-10 rounded-[6px] border px-4 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                  activeTab === "store"
                    ? "border-accent bg-accent text-on-accent"
                    : "border-border bg-surface text-ink hover:bg-surface-subtle",
                )}
              >
                Store &amp; GST
                {hasUnsavedSettings ? " •" : ""}
              </button>
            ) : null}
            {canManageTax ? (
              <button
                type="button"
                role="tab"
                id="settings-tab-tax-rules"
                aria-selected={activeTab === "tax-rules"}
                aria-controls="settings-panel-tax-rules"
                onClick={() => requestTabChange("tax-rules")}
                className={cn(
                  "min-h-10 rounded-[6px] border px-4 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                  activeTab === "tax-rules"
                    ? "border-accent bg-accent text-on-accent"
                    : "border-border bg-surface text-ink hover:bg-surface-subtle",
                )}
              >
                Tax rules
              </button>
            ) : null}
          </div>

          {activeTab === "store" && canManageStore ? (
            <div
              id="settings-panel-store"
              role="tabpanel"
              aria-labelledby="settings-tab-store"
              className="space-y-6"
            >
              {settingsQuery.isLoading ? (
                <SurfaceCard title="Loading store settings">
                  <div className="space-y-3">
                    <Skeleton className="h-5 w-48" />
                    <Skeleton className="h-10 w-full" />
                    <Skeleton className="h-10 w-full" />
                  </div>
                </SurfaceCard>
              ) : settingsQuery.isError ? (
                <SurfaceCard title="Store settings unavailable">
                  <ErrorState
                    title="Could not load store settings"
                    description={getMerchantErrorMessage(settingsQuery.error)}
                    action={
                      <Button
                        variant="outline"
                        size="sm"
                        onClick={() => void settingsQuery.refetch()}
                      >
                        Retry
                      </Button>
                    }
                  />
                </SurfaceCard>
              ) : settingsQuery.data ? (
                <>
                  <StoreSettingsSection
                    key={`store-${tenantId}`}
                    settings={settingsQuery.data}
                    workspaceSlug={activeWorkspace?.slug ?? ""}
                    onReload={handleReloadSettings}
                    onSaved={handleSavedSettings}
                    onDirtyChange={handleStoreDirty}
                  />
                  <GstSettingsSection
                    key={`gst-${tenantId}`}
                    settings={settingsQuery.data}
                    canEdit={canEditGst}
                    onReload={handleReloadSettings}
                    onSaved={handleSavedSettings}
                    onDirtyChange={handleGstDirty}
                  />
                </>
              ) : (
                <Alert tone="warning" title="No settings record found">
                  Store settings could not be retrieved for this workspace.
                </Alert>
              )}
            </div>
          ) : null}

          {activeTab === "tax-rules" && canManageTax ? (
            <div
              id="settings-panel-tax-rules"
              role="tabpanel"
              aria-labelledby="settings-tab-tax-rules"
            >
              <TaxRulesSection key={`tax-rules-${tenantId}`} />
            </div>
          ) : null}

          <ConfirmDialog
            open={pendingTab !== null}
            onClose={() => setPendingTab(null)}
            onConfirm={() => {
              const target = pendingTab;
              setPendingTab(null);
              setStoreDirty(false);
              setGstDirty(false);
              if (target) setSelectedTab(target);
            }}
            title="Discard unsaved settings changes?"
            description="You have unsaved changes in Store & GST settings. Switching tabs will discard them."
            confirmLabel="Discard changes"
            destructive
          />
          {hasUnsavedSettings ? (
            <div className="sr-only" aria-live="polite">
              You have unsaved settings changes.
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}
