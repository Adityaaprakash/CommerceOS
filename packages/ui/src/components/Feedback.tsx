import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { AlertCircle, CheckCircle2, Info, Loader2, TriangleAlert, X } from "lucide-react";
import { cn } from "../lib/cn";
import { Button } from "./Button";

const alertVariants = cva("flex items-start gap-3 rounded-[8px] border p-4 text-sm", {
  variants: {
    tone: {
      neutral: "bg-surface-subtle border-border text-ink",
      info: "bg-info-bg border-info/25 text-ink",
      success: "bg-success-bg border-success/25 text-ink",
      warning: "bg-warning-bg border-warning/25 text-ink",
      danger: "bg-danger-bg border-danger/25 text-ink",
    },
  },
  defaultVariants: {
    tone: "neutral",
  },
});

const ALERT_ICONS = {
  neutral: Info,
  info: Info,
  success: CheckCircle2,
  warning: TriangleAlert,
  danger: AlertCircle,
} as const;

const ALERT_ICON_COLORS = {
  neutral: "text-ink-muted",
  info: "text-info",
  success: "text-success",
  warning: "text-warning",
  danger: "text-danger",
} as const;

export interface AlertProps
  extends Omit<React.HTMLAttributes<HTMLDivElement>, "title">, VariantProps<typeof alertVariants> {
  readonly title?: React.ReactNode;
  readonly action?: React.ReactNode;
}

export function Alert({
  tone = "neutral",
  title,
  action,
  children,
  className,
  ...props
}: AlertProps): React.JSX.Element {
  const resolvedTone = tone ?? "neutral";
  const Icon = ALERT_ICONS[resolvedTone];
  const role = resolvedTone === "danger" || resolvedTone === "warning" ? "alert" : "status";

  return (
    <div
      data-slot="alert"
      role={role}
      className={cn(alertVariants({ tone: resolvedTone }), className)}
      {...props}
    >
      <Icon
        className={cn("mt-0.5 h-4 w-4 shrink-0", ALERT_ICON_COLORS[resolvedTone])}
        aria-hidden="true"
      />
      <div className="min-w-0 flex-1 space-y-1">
        {title ? <p className="font-medium leading-snug text-ink">{title}</p> : null}
        {children ? <div className="text-sm text-ink-muted">{children}</div> : null}
      </div>
      {action ? <div className="shrink-0">{action}</div> : null}
    </div>
  );
}

export interface ToastProps {
  readonly title: React.ReactNode;
  readonly description?: React.ReactNode;
  readonly tone?: "neutral" | "info" | "success" | "warning" | "danger";
  readonly onDismiss?: () => void;
  readonly dismissLabel?: string;
  readonly className?: string;
}

export function Toast({
  title,
  description,
  tone = "neutral",
  onDismiss,
  dismissLabel = "Dismiss notification",
  className,
}: ToastProps): React.JSX.Element {
  return (
    <div
      data-slot="toast"
      role="status"
      aria-live="polite"
      className={cn(
        "flex w-full max-w-sm items-start gap-3 rounded-[8px] border border-border bg-surface p-4 shadow-lg",
        className,
      )}
    >
      <div className="min-w-0 flex-1 space-y-0.5">
        <p className="text-sm font-medium text-ink">
          <span
            className={cn(
              "mr-2 inline-block h-2 w-2 rounded-full align-middle",
              tone === "success" && "bg-success",
              tone === "warning" && "bg-warning",
              tone === "danger" && "bg-danger",
              tone === "info" && "bg-info",
              tone === "neutral" && "bg-ink-muted",
            )}
            aria-hidden="true"
          />
          {title}
        </p>
        {description ? <p className="text-xs text-ink-muted">{description}</p> : null}
      </div>
      {onDismiss ? (
        <Button variant="ghost" size="icon" aria-label={dismissLabel} onClick={onDismiss}>
          <X className="h-4 w-4" aria-hidden="true" />
        </Button>
      ) : null}
    </div>
  );
}

export type SkeletonProps = React.HTMLAttributes<HTMLDivElement>;

export function Skeleton({ className, ...props }: SkeletonProps): React.JSX.Element {
  return (
    <div
      data-slot="skeleton"
      aria-hidden="true"
      className={cn("rounded-[6px] bg-surface-subtle motion-safe:animate-pulse", className)}
      {...props}
    />
  );
}

export interface LoadingIndicatorProps {
  readonly label?: string;
  readonly className?: string;
}

export function LoadingIndicator({
  label = "Loading content",
  className,
}: LoadingIndicatorProps): React.JSX.Element {
  return (
    <div
      data-slot="loading-indicator"
      role="status"
      aria-live="polite"
      className={cn("inline-flex items-center gap-2 text-sm text-ink-muted", className)}
    >
      <Loader2 className="h-4 w-4 shrink-0 motion-safe:animate-spin" aria-hidden="true" />
      <span>{label}</span>
    </div>
  );
}

export interface StateCardProps {
  readonly title: React.ReactNode;
  readonly description: React.ReactNode;
  readonly action?: React.ReactNode;
  readonly secondaryAction?: React.ReactNode;
  readonly icon?: React.ReactNode;
  readonly className?: string;
}

export function EmptyState({
  title,
  description,
  action,
  secondaryAction,
  icon,
  className,
}: StateCardProps): React.JSX.Element {
  return (
    <section
      data-slot="empty-state"
      className={cn(
        "flex flex-col items-start gap-4 rounded-[8px] border border-border bg-surface p-6 md:p-8",
        className,
      )}
    >
      {icon ? <div className="text-ink-muted">{icon}</div> : null}
      <div className="space-y-1.5">
        <h2 className="text-lg font-semibold text-ink">{title}</h2>
        <p className="max-w-prose text-sm leading-relaxed text-ink-muted">{description}</p>
      </div>
      {action || secondaryAction ? (
        <div className="flex flex-wrap items-center gap-3">
          {action}
          {secondaryAction}
        </div>
      ) : null}
    </section>
  );
}

export function ErrorState({
  title,
  description,
  action,
  secondaryAction,
  className,
}: Omit<StateCardProps, "icon">): React.JSX.Element {
  return (
    <section
      data-slot="error-state"
      role="alert"
      className={cn(
        "flex flex-col items-start gap-4 rounded-[8px] border border-danger/30 bg-danger-bg p-6 md:p-8",
        className,
      )}
    >
      <div className="flex items-start gap-3">
        <AlertCircle className="mt-0.5 h-5 w-5 shrink-0 text-danger" aria-hidden="true" />
        <div className="space-y-1.5">
          <h2 className="text-lg font-semibold text-ink">{title}</h2>
          <p className="max-w-prose text-sm leading-relaxed text-ink-muted">{description}</p>
        </div>
      </div>
      {action || secondaryAction ? (
        <div className="flex flex-wrap items-center gap-3 pl-8">
          {action}
          {secondaryAction}
        </div>
      ) : null}
    </section>
  );
}
