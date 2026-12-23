import * as React from "react";
import { useLocation } from "react-router";
import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import { Alert, cn, Drawer } from "@commerceos/ui";
import { MerchantTopBar } from "../../components/layout/MerchantTopBar";
import { MerchantSidebar } from "../../components/navigation/MerchantSidebar";
import { findActiveMerchantRoute } from "../../components/navigation/nav-config";
import type { MerchantModuleRoute } from "../routing/routes";

export interface MerchantShellProps {
  readonly children: React.ReactNode;
  readonly workspaceLabel?: string;
  readonly workspaces?: readonly MerchantWorkspaceSummary[];
  readonly activeWorkspace?: MerchantWorkspaceSummary | null;
  readonly switchingWorkspace?: boolean;
  readonly onSelectWorkspace?: (tenantId: string) => void;
  readonly switchError?: string | null;
  readonly onDismissSwitchError?: () => void;
  readonly displayName?: string;
  readonly emailMasked?: string;
  readonly mfaEnabled?: boolean;
  readonly onSignOut?: () => void;
  readonly signingOut?: boolean;
  readonly logoutError?: string | null;
  readonly onDismissLogoutError?: () => void;
  readonly canAccessRoute?: (route: MerchantModuleRoute) => boolean;
}

export function MerchantShell({
  children,
  workspaceLabel,
  workspaces,
  activeWorkspace,
  switchingWorkspace,
  onSelectWorkspace,
  switchError,
  onDismissSwitchError,
  displayName,
  emailMasked,
  mfaEnabled,
  onSignOut,
  signingOut,
  logoutError,
  onDismissLogoutError,
  canAccessRoute,
}: MerchantShellProps) {
  const { pathname } = useLocation();
  const [sidebarCollapsed, setSidebarCollapsed] = React.useState(false);
  const [mobileNavOpen, setMobileNavOpen] = React.useState(false);

  const activeRoute = findActiveMerchantRoute(pathname);
  const currentPageLabel = activeRoute?.label ?? "Merchant workspace";

  const closeMobileNav = React.useCallback(() => {
    setMobileNavOpen(false);
  }, []);

  return (
    <div
      data-slot="merchant-shell"
      className="flex min-h-screen w-full min-w-0 bg-surface-subtle text-ink"
    >
      <a
        href="#main-content"
        className="sr-only focus:not-sr-only focus:fixed focus:top-3 focus:left-3 focus:z-50 focus:rounded-[4px] focus:bg-accent focus:px-3 focus:py-2 focus:text-sm focus:font-medium focus:text-on-accent focus:outline-2 focus:outline-offset-2 focus:outline-focus"
      >
        Skip to main content
      </a>

      <aside
        aria-label="Primary sidebar"
        className={cn(
          "sticky top-0 hidden h-screen shrink-0 transition-[width] duration-150 ease-out motion-reduce:transition-none lg:block",
          sidebarCollapsed
            ? "w-[var(--cos-sidebar-collapsed-width)]"
            : "w-[var(--cos-sidebar-width)]",
        )}
      >
        <MerchantSidebar
          collapsed={sidebarCollapsed}
          onToggleCollapse={() => setSidebarCollapsed((prev) => !prev)}
          canAccessRoute={canAccessRoute}
          variant="desktop"
        />
      </aside>

      <Drawer
        open={mobileNavOpen}
        onClose={closeMobileNav}
        side="left"
        title="CommerceOS Merchant"
        description={workspaceLabel ?? "Workspace navigation"}
        closeLabel="Close navigation menu"
        className="max-w-[18rem]"
      >
        <div id="merchant-mobile-nav" className="-mx-5 -my-4 h-[calc(100%+2rem)]">
          <MerchantSidebar
            collapsed={false}
            onNavigate={closeMobileNav}
            canAccessRoute={canAccessRoute}
            variant="drawer"
          />
        </div>
      </Drawer>

      <div className="flex min-w-0 flex-1 flex-col">
        <MerchantTopBar
          currentPageLabel={currentPageLabel}
          workspaceLabel={workspaceLabel}
          workspaces={workspaces}
          activeWorkspace={activeWorkspace}
          switchingWorkspace={switchingWorkspace}
          onSelectWorkspace={onSelectWorkspace}
          mobileNavOpen={mobileNavOpen}
          onOpenMobileNav={() => setMobileNavOpen(true)}
          displayName={displayName}
          emailMasked={emailMasked}
          mfaEnabled={mfaEnabled}
          onSignOut={onSignOut}
          signingOut={signingOut}
        />

        <main
          id="main-content"
          tabIndex={-1}
          className="mx-auto w-full min-w-0 max-w-7xl flex-1 px-4 py-6 focus:outline-none sm:px-6 lg:px-8"
        >
          {logoutError ? (
            <div className="mb-4">
              <Alert tone="danger" title="Sign-out could not be completed">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span>{logoutError}</span>
                  {onDismissLogoutError ? (
                    <button
                      type="button"
                      onClick={onDismissLogoutError}
                      className="text-xs font-medium underline underline-offset-4"
                    >
                      Dismiss
                    </button>
                  ) : null}
                </div>
              </Alert>
            </div>
          ) : null}
          {switchError ? (
            <div className="mb-4">
              <Alert tone="warning" title="Workspace notice">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span>{switchError}</span>
                  {onDismissSwitchError ? (
                    <button
                      type="button"
                      onClick={onDismissSwitchError}
                      className="text-xs font-medium underline underline-offset-4"
                    >
                      Dismiss
                    </button>
                  ) : null}
                </div>
              </Alert>
            </div>
          ) : null}
          {children}
        </main>
      </div>
    </div>
  );
}
