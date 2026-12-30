import { Badge, resolveSafeStorefrontTheme } from "@commerceos/ui";
import type { ThemeFormState } from "../validation/theme-validation";

/**
 * Representative editor-local token preview using shared safe theme resolution.
 * Distinct from the signed full storefront preview scheduled for Phase 10B.4.
 */
export function ThemeLocalPreview({ state }: { readonly state: ThemeFormState }) {
  const resolved = resolveSafeStorefrontTheme({
    brandName: state.brandName,
    accentColor: state.accentColor,
    onAccentColor: state.onAccentColor,
    fontPreset: state.fontPreset,
    layoutPreset: state.layoutPreset,
  });

  const displayBrand = state.brandName.trim() || "Your Store";
  const displayTagline = state.tagline.trim() || "Curated commerce storefront";
  const navItems = state.navigation.slice(0, 4);

  return (
    <div className="space-y-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-xs font-semibold text-ink">Representative local preview</p>
        <Badge tone="neutral">Editor sample (not Phase 10B.4 signed preview)</Badge>
      </div>
      <div
        className="overflow-hidden rounded-[8px] border border-border bg-canvas text-ink"
        style={{
          ...resolved.cssVariables,
          fontFamily: resolved.fontFamily,
        }}
        data-testid="theme-local-preview"
      >
        <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-surface px-4 py-3">
          <div className="flex min-w-0 items-center gap-2">
            <span
              className="inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-[6px] text-xs font-semibold"
              style={{
                backgroundColor: resolved.accentColor,
                color: resolved.onAccentColor,
              }}
              aria-hidden="true"
            >
              {displayBrand.slice(0, 1).toUpperCase()}
            </span>
            <span className="truncate text-sm font-semibold">{displayBrand}</span>
          </div>
          <nav aria-label="Sample storefront navigation" className="flex flex-wrap gap-3 text-xs">
            {navItems.length > 0 ? (
              navItems.map((item, idx) => (
                <span key={`${item.label}-${idx}`} className="text-ink-muted">
                  {item.label.trim() || "Link"}
                </span>
              ))
            ) : (
              <span className="text-ink-muted">Collections</span>
            )}
          </nav>
        </div>

        <div className="space-y-4 p-4">
          <div className="rounded-[6px] border border-border bg-surface p-4">
            <p className="text-[11px] font-medium uppercase tracking-wide text-ink-muted">
              {resolved.layoutPreset.replaceAll("_", " ")} · {resolved.fontPreset}
            </p>
            <h3 className="mt-1 text-lg font-semibold text-ink">{displayBrand}</h3>
            <p className="mt-1 text-xs text-ink-muted">{displayTagline}</p>
            <div className="mt-3 flex flex-wrap gap-2">
              <span
                className="inline-flex min-h-9 items-center rounded-[6px] px-3.5 text-xs font-medium"
                style={{
                  backgroundColor: resolved.accentColor,
                  color: resolved.onAccentColor,
                }}
              >
                Explore collections
              </span>
              <span
                className="inline-flex min-h-9 items-center rounded-[6px] border border-border-strong bg-surface px-3.5 text-xs font-medium"
                style={{ color: resolved.accentInkColor }}
              >
                Secondary link
              </span>
            </div>
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="rounded-[6px] border border-border bg-surface p-3">
              <div className="aspect-[4/3] rounded-[4px] bg-surface-subtle" aria-hidden="true" />
              <p className="mt-2 text-xs font-semibold text-ink">Sample product card</p>
              <p className="cos-tabular text-xs text-ink-muted">₹1,499.00</p>
            </div>
            <div className="space-y-2 rounded-[6px] border border-border bg-surface p-3">
              <p className="text-xs font-semibold text-ink">Input & feedback tokens</p>
              <div className="rounded-[4px] border border-border-strong bg-surface px-2.5 py-1.5 text-xs text-ink-muted">
                Search catalog…
              </div>
              <div className="flex flex-wrap gap-1.5">
                <Badge tone="success">Saved</Badge>
                <Badge tone="danger">Error</Badge>
              </div>
            </div>
          </div>
        </div>

        <div className="border-t border-border bg-surface px-4 py-2.5 text-[11px] text-ink-muted">
          <p className="truncate">{displayTagline}</p>
          {state.showPolicyLinks ? (
            <p className="mt-1 text-ink-muted">About · Shipping · Returns · Privacy</p>
          ) : null}
        </div>
      </div>
    </div>
  );
}
