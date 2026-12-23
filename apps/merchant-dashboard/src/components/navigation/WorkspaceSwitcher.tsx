import * as React from "react";
import { Check, ChevronDown, Loader2, Store } from "lucide-react";
import type { MerchantWorkspaceSummary } from "@commerceos/api-client";
import { cn } from "@commerceos/ui";
import { formatWorkspaceDisplayName } from "../../features/workspace/workspace-routing";

export interface WorkspaceSwitcherProps {
  readonly workspaces: readonly MerchantWorkspaceSummary[];
  readonly activeWorkspace: MerchantWorkspaceSummary | null;
  readonly fallbackLabel?: string;
  readonly switching?: boolean;
  readonly onSelectWorkspace?: (tenantId: string) => void;
  readonly className?: string;
}

function formatRoleSubtitle(role: string | undefined): string {
  if (!role) return "Member";
  return role.charAt(0) + role.slice(1).toLowerCase();
}

/**
 * Accessible multi-tenant workspace switcher. Never displays raw tenant UUIDs as user-facing
 * labels and supports keyboard navigation (ArrowDown/ArrowUp/Home/End/Enter/Space/Escape) with
 * focus restoration back to the trigger.
 */
export function WorkspaceSwitcher({
  workspaces,
  activeWorkspace,
  fallbackLabel = "Workspace pending",
  switching = false,
  onSelectWorkspace,
  className,
}: WorkspaceSwitcherProps) {
  const [open, setOpen] = React.useState(false);
  const containerRef = React.useRef<HTMLDivElement | null>(null);
  const triggerRef = React.useRef<HTMLButtonElement | null>(null);
  const menuRef = React.useRef<HTMLDivElement | null>(null);
  const menuId = React.useId();

  const currentLabel = activeWorkspace
    ? formatWorkspaceDisplayName(activeWorkspace)
    : fallbackLabel;
  const canSwitch = Boolean(onSelectWorkspace) && workspaces.length > 1;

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

    const activeItem =
      menuRef.current?.querySelector<HTMLElement>('[aria-checked="true"]:not([disabled])') ??
      menuRef.current?.querySelector<HTMLElement>('[role="menuitemradio"]:not([disabled])');
    activeItem?.focus();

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
        menuRef.current.querySelectorAll<HTMLElement>('[role="menuitemradio"]:not([disabled])'),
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

  if (!canSwitch) {
    return (
      <span
        data-slot="workspace-label"
        className={cn(
          "inline-flex max-w-[10.5rem] items-center gap-1.5 rounded-[6px] border border-border bg-surface-subtle px-2.5 py-1 text-xs font-medium text-ink-muted sm:max-w-[16rem]",
          className,
        )}
        title={currentLabel}
      >
        {switching ? (
          <Loader2
            className="h-3.5 w-3.5 shrink-0 animate-spin text-ink-subtle"
            aria-hidden="true"
          />
        ) : (
          <Store className="h-3.5 w-3.5 shrink-0 text-ink-subtle" aria-hidden="true" />
        )}
        <span className="truncate">{currentLabel}</span>
      </span>
    );
  }

  return (
    <div ref={containerRef} className={cn("relative min-w-0 shrink", className)}>
      <button
        ref={triggerRef}
        type="button"
        disabled={switching}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={open ? menuId : undefined}
        aria-label={`Switch workspace (current: ${currentLabel})`}
        onClick={() => setOpen((prev) => !prev)}
        className="inline-flex min-h-9 w-full max-w-[9.75rem] items-center gap-1.5 overflow-hidden rounded-[6px] border border-border bg-surface-subtle px-2.5 text-xs font-medium text-ink transition-colors hover:border-border-hover hover:bg-surface focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus disabled:cursor-wait disabled:opacity-70 sm:w-auto sm:max-w-[16rem]"
      >
        {switching ? (
          <Loader2
            className="h-3.5 w-3.5 shrink-0 animate-spin text-ink-subtle"
            aria-hidden="true"
          />
        ) : (
          <Store className="h-3.5 w-3.5 shrink-0 text-ink-subtle" aria-hidden="true" />
        )}
        <span className="truncate">{currentLabel}</span>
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
          aria-label="Authorized workspaces"
          className="absolute left-0 z-30 mt-2 w-64 max-w-[calc(100vw-2rem)] rounded-[8px] border border-border bg-surface p-1.5 shadow-lg"
        >
          <p className="px-2.5 py-1.5 text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-muted">
            Switch workspace
          </p>
          <div className="space-y-0.5">
            {workspaces.map((ws) => {
              const id = ws.tenantId ?? "";
              const name = formatWorkspaceDisplayName(ws);
              const isSelected = Boolean(
                activeWorkspace?.tenantId && id === activeWorkspace.tenantId,
              );
              return (
                <button
                  key={id}
                  type="button"
                  role="menuitemradio"
                  aria-checked={isSelected}
                  disabled={!id || switching}
                  onClick={() => {
                    closeMenu(true);
                    if (id && !isSelected) {
                      onSelectWorkspace?.(id);
                    }
                  }}
                  className={cn(
                    "flex min-h-10 w-full items-center justify-between gap-2 rounded-[4px] px-2.5 py-1.5 text-left transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus disabled:cursor-not-allowed disabled:opacity-50",
                    isSelected ? "bg-surface-subtle text-ink" : "text-ink hover:bg-surface-subtle",
                  )}
                >
                  <span className="min-w-0">
                    <span className="block truncate text-sm font-medium">{name}</span>
                    <span className="block truncate text-[11px] text-ink-muted">
                      {formatRoleSubtitle(ws.systemRole)}
                    </span>
                  </span>
                  {isSelected ? (
                    <Check className="h-4 w-4 shrink-0 text-ink" aria-hidden="true" />
                  ) : null}
                </button>
              );
            })}
          </div>
        </div>
      ) : null}
    </div>
  );
}
