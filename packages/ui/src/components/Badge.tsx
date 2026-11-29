import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "../lib/cn";

const badgeVariants = cva(
  "inline-flex items-center gap-1.5 rounded-[4px] border px-2.5 py-0.5 text-xs font-medium",
  {
    variants: {
      tone: {
        neutral: "bg-surface-subtle text-ink-muted border-border",
        success: "bg-success-bg text-success border-success/25",
        warning: "bg-warning-bg text-warning border-warning/25",
        danger: "bg-danger-bg text-danger border-danger/25",
        info: "bg-info-bg text-info border-info/25",
      },
    },
    defaultVariants: {
      tone: "neutral",
    },
  },
);

export interface BadgeProps
  extends React.HTMLAttributes<HTMLSpanElement>, VariantProps<typeof badgeVariants> {}

export function Badge({ className, tone, ...props }: BadgeProps): React.JSX.Element {
  return <span data-slot="badge" className={cn(badgeVariants({ tone }), className)} {...props} />;
}
