import * as React from "react";
import { ChevronDown, LogOut, ShieldCheck, UserRound } from "lucide-react";
import { cn } from "@commerceos/ui";

export interface ProfileMenuProps {
  readonly displayName?: string;
  readonly emailMasked?: string;
  readonly mfaEnabled?: boolean;
  readonly onSignOut?: () => void;
  readonly signingOut?: boolean;
  readonly className?: string;
}

export function ProfileMenu({
  displayName = "Merchant session",
  emailMasked,
  mfaEnabled,
  onSignOut,
  signingOut = false,
  className,
}: ProfileMenuProps) {
  const [open, setOpen] = React.useState(false);
  const triggerRef = React.useRef<HTMLButtonElement | null>(null);
  const menuRef = React.useRef<HTMLDivElement | null>(null);
  const containerRef = React.useRef<HTMLDivElement | null>(null);
  const menuId = React.useId();

  const closeMenu = React.useCallback((restoreFocus: boolean) => {
    setOpen(false);
    if (restoreFocus && triggerRef.current?.isConnected) {
      triggerRef.current.focus();
    }
  }, []);

  React.useEffect(() => {
    if (!open) {
      return;
    }

    const firstItem = menuRef.current?.querySelector<HTMLElement>(
      '[role="menuitem"]:not([disabled])',
    );
    firstItem?.focus();

    function handlePointerDown(event: MouseEvent): void {
      if (containerRef.current && !containerRef.current.contains(event.target as Node)) {
        setOpen(false);
      }
    }

    function handleKeyDown(event: KeyboardEvent): void {
      if (event.key === "Escape") {
        event.preventDefault();
        closeMenu(true);
        return;
      }

      if (!menuRef.current) {
        return;
      }

      const items = Array.from(
        menuRef.current.querySelectorAll<HTMLElement>('[role="menuitem"]:not([disabled])'),
      );
      if (items.length === 0) {
        return;
      }

      const activeIndex = items.indexOf(document.activeElement as HTMLElement);
      if (event.key === "ArrowDown") {
        event.preventDefault();
        items[(activeIndex + 1) % items.length]?.focus();
      } else if (event.key === "ArrowUp") {
        event.preventDefault();
        items[(activeIndex - 1 + items.length) % items.length]?.focus();
      } else if (event.key === "Home") {
        event.preventDefault();
        items[0]?.focus();
      } else if (event.key === "End") {
        event.preventDefault();
        items[items.length - 1]?.focus();
      }
    }

    document.addEventListener("mousedown", handlePointerDown);
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("mousedown", handlePointerDown);
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [open, closeMenu]);

  return (
    <div ref={containerRef} className={cn("relative shrink-0", className)}>
      <button
        ref={triggerRef}
        type="button"
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={open ? menuId : undefined}
        onClick={() => setOpen((prev) => !prev)}
        className="inline-flex min-h-10 max-w-[10rem] items-center gap-2 rounded-[6px] border border-border bg-surface px-2 text-sm font-medium text-ink transition-colors hover:border-border-hover hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus sm:max-w-[16rem] sm:px-2.5"
      >
        <span className="inline-flex h-6 w-6 shrink-0 items-center justify-center rounded-full bg-surface-subtle text-ink">
          <UserRound className="h-3.5 w-3.5" aria-hidden="true" />
        </span>
        <span className="sr-only truncate sm:not-sr-only">{displayName}</span>
        <ChevronDown
          className={cn(
            "h-3.5 w-3.5 shrink-0 text-ink-muted transition-transform",
            open && "rotate-180",
          )}
          aria-hidden="true"
        />
      </button>

      {open ? (
        <div
          ref={menuRef}
          id={menuId}
          role="menu"
          aria-label="Account menu"
          className="absolute right-0 z-30 mt-2 w-64 rounded-[8px] border border-border bg-surface p-1.5 shadow-lg"
        >
          <div className="border-b border-border px-2.5 py-2">
            <p className="truncate text-sm font-semibold text-ink">{displayName}</p>
            {emailMasked ? (
              <p className="truncate text-xs text-ink-muted">{emailMasked}</p>
            ) : (
              <p className="text-xs text-ink-muted">Merchant account session</p>
            )}
            {typeof mfaEnabled === "boolean" ? (
              <p className="mt-1 inline-flex items-center gap-1 text-xs text-ink-muted">
                <ShieldCheck className="h-3.5 w-3.5 shrink-0 text-ink-subtle" aria-hidden="true" />
                {mfaEnabled ? "MFA enabled" : "MFA enrollment required"}
              </p>
            ) : null}
          </div>

          <div className="pt-1.5">
            {onSignOut ? (
              <button
                type="button"
                role="menuitem"
                disabled={signingOut}
                onClick={() => {
                  closeMenu(false);
                  onSignOut();
                }}
                className="flex min-h-9 w-full items-center gap-2 rounded-[4px] px-2.5 text-left text-sm font-medium text-ink transition-colors hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus disabled:cursor-not-allowed disabled:opacity-50"
              >
                <LogOut className="h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
                <span>{signingOut ? "Signing out…" : "Sign out"}</span>
              </button>
            ) : (
              <button
                type="button"
                role="menuitem"
                disabled
                className="flex min-h-9 w-full cursor-not-allowed items-center gap-2 rounded-[4px] px-2.5 text-left text-sm text-ink-muted opacity-70"
              >
                <LogOut className="h-4 w-4 shrink-0" aria-hidden="true" />
                <span>Sign out (Phase 9A.3)</span>
              </button>
            )}
          </div>
        </div>
      ) : null}
    </div>
  );
}
