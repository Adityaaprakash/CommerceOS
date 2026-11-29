import * as React from "react";
import { cn } from "../lib/cn";

export interface AppShellProps {
  brandName: string;
  environmentLabel: string;
  children: React.ReactNode;
  headerAction?: React.ReactNode;
  className?: string;
}

export function AppShell({
  brandName,
  environmentLabel,
  children,
  headerAction,
  className,
}: AppShellProps): React.JSX.Element {
  return (
    <div className={cn("min-h-screen bg-canvas text-ink flex flex-col", className)}>
      <a
        href="#main-content"
        className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-50 focus:rounded-[6px] focus:bg-surface focus:px-4 focus:py-2 focus:text-sm focus:font-medium focus:text-ink"
      >
        Skip to main content
      </a>

      <header className="border-b border-border bg-surface">
        <div className="mx-auto flex max-w-[1440px] items-center justify-between gap-4 px-4 py-4 md:px-6 lg:px-10">
          <div className="flex items-center gap-3">
            <span className="text-base font-semibold tracking-tight text-ink">{brandName}</span>
            <span className="text-xs font-medium text-ink-subtle">{environmentLabel}</span>
          </div>
          {headerAction ? <div>{headerAction}</div> : null}
        </div>
      </header>

      <main
        id="main-content"
        className="mx-auto w-full max-w-[1440px] flex-1 px-4 py-8 md:px-6 lg:px-10"
      >
        {children}
      </main>

      <footer className="border-t border-border bg-surface">
        <div className="mx-auto flex max-w-[1440px] items-center justify-between px-4 py-4 text-xs text-ink-subtle md:px-6 lg:px-10">
          <span>CommerceOS Platform</span>
          <span>Phase 1A Foundation Shell</span>
        </div>
      </footer>
    </div>
  );
}
