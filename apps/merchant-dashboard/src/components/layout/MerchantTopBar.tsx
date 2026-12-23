import { Menu } from "lucide-react";
import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import { ProfileMenu } from "../navigation/ProfileMenu";
import { WorkspaceSwitcher } from "../navigation/WorkspaceSwitcher";

export interface MerchantTopBarProps {
  readonly currentPageLabel: string;
  readonly workspaceLabel?: string;
  readonly workspaces?: readonly MerchantWorkspaceSummary[];
  readonly activeWorkspace?: MerchantWorkspaceSummary | null;
  readonly switchingWorkspace?: boolean;
  readonly onSelectWorkspace?: (tenantId: string) => void;
  readonly mobileNavOpen: boolean;
  readonly onOpenMobileNav: () => void;
  readonly displayName?: string;
  readonly emailMasked?: string;
  readonly mfaEnabled?: boolean;
  readonly onSignOut?: () => void;
  readonly signingOut?: boolean;
}

export function MerchantTopBar({
  currentPageLabel,
  workspaceLabel = "Workspace pending sign-in",
  workspaces = [],
  activeWorkspace = null,
  switchingWorkspace = false,
  onSelectWorkspace,
  mobileNavOpen,
  onOpenMobileNav,
  displayName,
  emailMasked,
  mfaEnabled,
  onSignOut,
  signingOut,
}: MerchantTopBarProps) {
  return (
    <header
      data-slot="merchant-topbar"
      className="sticky top-0 z-20 flex h-[var(--cos-topbar-height)] shrink-0 items-center justify-between gap-2 border-b border-border bg-surface/95 px-3 backdrop-blur-sm sm:gap-3 sm:px-6"
    >
      <div className="flex min-w-0 items-center gap-2 sm:gap-3">
        <button
          type="button"
          onClick={onOpenMobileNav}
          aria-label="Open navigation menu"
          aria-expanded={mobileNavOpen}
          aria-controls="merchant-mobile-nav"
          className="inline-flex h-10 w-10 shrink-0 items-center justify-center rounded-[6px] border border-border bg-surface text-ink transition-colors hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus lg:hidden"
        >
          <Menu className="h-4 w-4" aria-hidden="true" />
        </button>

        <div className="hidden min-w-0 sm:block">
          <p className="truncate text-sm font-semibold text-ink">{currentPageLabel}</p>
        </div>

        <WorkspaceSwitcher
          workspaces={workspaces}
          activeWorkspace={activeWorkspace}
          fallbackLabel={workspaceLabel}
          switching={switchingWorkspace}
          onSelectWorkspace={onSelectWorkspace}
        />
      </div>

      <div className="flex shrink-0 items-center gap-2">
        <ProfileMenu
          displayName={displayName}
          emailMasked={emailMasked}
          mfaEnabled={mfaEnabled}
          onSignOut={onSignOut}
          signingOut={signingOut}
        />
      </div>
    </header>
  );
}
