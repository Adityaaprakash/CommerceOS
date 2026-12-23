import { Menu, Store } from "lucide-react";
import { ProfileMenu } from "../navigation/ProfileMenu";

export interface MerchantTopBarProps {
  readonly currentPageLabel: string;
  readonly workspaceLabel?: string;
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
      className="sticky top-0 z-20 flex h-[var(--cos-topbar-height)] shrink-0 items-center justify-between gap-3 border-b border-border bg-surface/95 px-4 backdrop-blur-sm sm:px-6"
    >
      <div className="flex min-w-0 items-center gap-3">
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

        <div className="min-w-0">
          <p className="truncate text-sm font-semibold text-ink">{currentPageLabel}</p>
        </div>

        <span
          className="hidden max-w-[16rem] items-center gap-1.5 rounded-[6px] border border-border bg-surface-subtle px-2.5 py-1 text-xs font-medium text-ink-muted md:inline-flex"
          title={workspaceLabel}
        >
          <Store className="h-3.5 w-3.5 shrink-0 text-ink-subtle" aria-hidden="true" />
          <span className="truncate">{workspaceLabel}</span>
        </span>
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
