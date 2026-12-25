import * as React from "react";
import { PanelLeftClose, PanelLeftOpen, Store } from "lucide-react";
import { Link, useLocation } from "react-router";
import { cn } from "@commerceos/ui";
import { MERCHANT_NAV_GROUPS, type MerchantModuleRoute } from "../../app/routing/routes";
import { getMerchantNavRoutes, isMerchantRouteActive, MERCHANT_ROUTE_ICONS } from "./nav-config";

export interface MerchantSidebarProps {
  readonly collapsed: boolean;
  readonly onToggleCollapse?: () => void;
  readonly onNavigate?: () => void;
  readonly canAccessRoute?: (route: MerchantModuleRoute) => boolean;
  readonly brandName?: string;
  readonly variant?: "desktop" | "drawer";
  readonly className?: string;
}

interface FloatingLabel {
  readonly label: string;
  readonly top: number;
  readonly left: number;
}

export function MerchantSidebar({
  collapsed,
  onToggleCollapse,
  onNavigate,
  canAccessRoute,
  brandName = "CommerceOS",
  variant = "desktop",
  className,
}: MerchantSidebarProps) {
  const { pathname } = useLocation();
  const [floatingLabel, setFloatingLabel] = React.useState<FloatingLabel | null>(null);
  const visibleRoutes = React.useMemo(() => getMerchantNavRoutes(canAccessRoute), [canAccessRoute]);
  const isCompact = variant === "desktop" && collapsed;

  const showFloatingLabel = React.useCallback(
    (event: React.MouseEvent<HTMLElement> | React.FocusEvent<HTMLElement>, label: string) => {
      if (!isCompact) {
        return;
      }
      const rect = event.currentTarget.getBoundingClientRect();
      setFloatingLabel({
        label,
        top: rect.top + rect.height / 2,
        left: rect.right + 10,
      });
    },
    [isCompact],
  );

  const hideFloatingLabel = React.useCallback(() => {
    setFloatingLabel(null);
  }, []);

  return (
    <div
      data-slot="merchant-sidebar"
      data-collapsed={isCompact ? "true" : "false"}
      className={cn(
        "flex h-full flex-col bg-surface",
        variant === "desktop" && "border-r border-border",
        className,
      )}
    >
      {variant === "desktop" ? (
        <div
          className={cn(
            "flex h-[var(--cos-topbar-height)] shrink-0 items-center border-b border-border px-3",
            isCompact ? "justify-center" : "justify-between gap-2",
          )}
        >
          <Link
            to="/"
            onClick={onNavigate}
            aria-label={isCompact ? `${brandName} Merchant overview` : undefined}
            className="flex min-w-0 items-center gap-2.5 rounded-[4px] py-1 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-[6px] bg-accent text-on-accent">
              <Store className="h-4 w-4" aria-hidden="true" />
            </span>
            {!isCompact ? (
              <span className="min-w-0">
                <span className="block truncate text-sm font-semibold tracking-tight text-ink">
                  {brandName}
                </span>
                <span className="block truncate text-[11px] font-medium uppercase tracking-[0.06em] text-ink-muted">
                  Merchant
                </span>
              </span>
            ) : null}
          </Link>
        </div>
      ) : null}

      <nav
        aria-label="Merchant workspace navigation"
        className="flex-1 overflow-y-auto px-2.5 py-4"
        onScroll={hideFloatingLabel}
      >
        <div className="space-y-5">
          {MERCHANT_NAV_GROUPS.map((group) => {
            const routes = visibleRoutes.filter((route) => route.group === group.id);
            if (routes.length === 0) {
              return null;
            }
            return (
              <div key={group.id} role="group" aria-label={group.label}>
                {!isCompact ? (
                  <p className="mb-1.5 px-2.5 text-[11px] font-semibold uppercase tracking-[0.06em] text-ink-muted">
                    {group.label}
                  </p>
                ) : (
                  <div className="mb-2 border-t border-border first:hidden" aria-hidden="true" />
                )}
                <ul className="space-y-0.5">
                  {routes.map((route) => {
                    const Icon = MERCHANT_ROUTE_ICONS[route.id] ?? Store;
                    const active = isMerchantRouteActive(pathname, route.path);
                    return (
                      <li key={route.id}>
                        <Link
                          to={route.path}
                          onClick={() => {
                            hideFloatingLabel();
                            onNavigate?.();
                          }}
                          onMouseEnter={(event) => showFloatingLabel(event, route.label)}
                          onMouseLeave={hideFloatingLabel}
                          onFocus={(event) => showFloatingLabel(event, route.label)}
                          onBlur={hideFloatingLabel}
                          aria-current={active ? "page" : undefined}
                          aria-label={isCompact ? route.label : undefined}
                          title={isCompact ? route.label : undefined}
                          className={cn(
                            "group flex min-h-9 items-center rounded-[6px] text-sm transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus",
                            isCompact ? "justify-center px-2" : "gap-2.5 px-2.5",
                            active
                              ? "bg-surface-subtle font-semibold text-ink shadow-[inset_2px_0_0_var(--cos-accent)]"
                              : "font-medium text-ink-muted hover:bg-surface-subtle hover:text-ink",
                          )}
                        >
                          <Icon
                            className={cn(
                              "h-4 w-4 shrink-0",
                              active ? "text-ink" : "text-ink-subtle group-hover:text-ink",
                            )}
                            aria-hidden="true"
                          />
                          {!isCompact ? <span className="truncate">{route.label}</span> : null}
                        </Link>
                      </li>
                    );
                  })}
                </ul>
              </div>
            );
          })}
        </div>
      </nav>

      {variant === "desktop" && onToggleCollapse ? (
        <div className="shrink-0 border-t border-border p-2.5">
          <button
            type="button"
            onClick={() => {
              hideFloatingLabel();
              onToggleCollapse();
            }}
            aria-expanded={!isCompact}
            aria-label={isCompact ? "Expand sidebar navigation" : "Collapse sidebar navigation"}
            title={isCompact ? "Expand sidebar" : "Collapse sidebar"}
            className={cn(
              "flex min-h-9 w-full items-center rounded-[6px] text-xs font-medium text-ink-muted transition-colors hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
              isCompact ? "justify-center px-2" : "gap-2 px-2.5",
            )}
          >
            {isCompact ? (
              <PanelLeftOpen className="h-4 w-4 shrink-0" aria-hidden="true" />
            ) : (
              <>
                <PanelLeftClose className="h-4 w-4 shrink-0" aria-hidden="true" />
                <span className="truncate">Collapse sidebar</span>
              </>
            )}
          </button>
        </div>
      ) : null}

      {isCompact && floatingLabel ? (
        <div
          role="tooltip"
          style={{ top: floatingLabel.top, left: floatingLabel.left }}
          className="pointer-events-none fixed z-50 -translate-y-1/2 whitespace-nowrap rounded-[4px] bg-ink px-2.5 py-1 text-xs font-medium text-surface shadow-md"
        >
          {floatingLabel.label}
        </div>
      ) : null}
    </div>
  );
}
