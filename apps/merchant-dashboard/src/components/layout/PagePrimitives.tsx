import * as React from "react";
import { ChevronRight } from "lucide-react";
import { Link } from "react-router";
import { cn } from "@commerceos/ui";

export interface PageBreadcrumbItem {
  readonly label: string;
  readonly to?: string;
}

export interface PageHeaderProps {
  readonly title: string;
  readonly description?: string;
  readonly breadcrumbs?: readonly PageBreadcrumbItem[];
  readonly actions?: React.ReactNode;
  readonly className?: string;
}

export function PageHeader({
  title,
  description,
  breadcrumbs,
  actions,
  className,
}: PageHeaderProps) {
  return (
    <div
      data-slot="page-header"
      className={cn(
        "flex flex-col gap-3 border-b border-border pb-5 sm:flex-row sm:items-end sm:justify-between",
        className,
      )}
    >
      <div className="min-w-0 space-y-1.5">
        {breadcrumbs && breadcrumbs.length > 0 ? (
          <nav aria-label="Breadcrumb" className="min-w-0">
            <ol className="flex flex-wrap items-center gap-1 text-xs text-ink-muted">
              {breadcrumbs.map((crumb, idx) => {
                const isLast = idx === breadcrumbs.length - 1;
                return (
                  <li
                    key={`${crumb.label}-${idx}`}
                    className="inline-flex min-w-0 items-center gap-1"
                  >
                    {idx > 0 ? (
                      <ChevronRight
                        className="h-3.5 w-3.5 shrink-0 text-ink-subtle"
                        aria-hidden="true"
                      />
                    ) : null}
                    {crumb.to && !isLast ? (
                      <Link
                        to={crumb.to}
                        className="truncate rounded-[2px] underline-offset-4 hover:text-ink hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                      >
                        {crumb.label}
                      </Link>
                    ) : (
                      <span
                        aria-current={isLast ? "page" : undefined}
                        className={cn("truncate", isLast && "font-medium text-ink")}
                      >
                        {crumb.label}
                      </span>
                    )}
                  </li>
                );
              })}
            </ol>
          </nav>
        ) : null}
        <h1 className="break-words text-2xl font-semibold tracking-tight text-ink">{title}</h1>
        {description ? (
          <p className="max-w-2xl text-sm leading-relaxed text-ink-muted">{description}</p>
        ) : null}
      </div>
      {actions ? <div className="flex shrink-0 flex-wrap items-center gap-2">{actions}</div> : null}
    </div>
  );
}

export interface SurfaceCardProps {
  readonly title?: React.ReactNode;
  readonly description?: React.ReactNode;
  readonly headerAction?: React.ReactNode;
  readonly children: React.ReactNode;
  readonly className?: string;
}

export function SurfaceCard({
  title,
  description,
  headerAction,
  children,
  className,
}: SurfaceCardProps) {
  return (
    <section
      data-slot="surface-card"
      className={cn("min-w-0 rounded-[8px] border border-border bg-surface", className)}
    >
      {title || description || headerAction ? (
        <div className="flex flex-wrap items-start justify-between gap-3 border-b border-border px-5 py-4">
          <div className="min-w-0 space-y-0.5">
            {title ? <h2 className="text-base font-semibold text-ink">{title}</h2> : null}
            {description ? <p className="text-xs text-ink-muted">{description}</p> : null}
          </div>
          {headerAction ? <div className="min-w-0 max-w-full">{headerAction}</div> : null}
        </div>
      ) : null}
      <div className="p-5">{children}</div>
    </section>
  );
}
