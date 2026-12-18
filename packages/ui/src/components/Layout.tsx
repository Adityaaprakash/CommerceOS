import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "../lib/cn";

export interface ContainerProps extends React.HTMLAttributes<HTMLDivElement> {
  narrow?: boolean;
}

export function Container({
  narrow = false,
  className,
  ...props
}: ContainerProps): React.JSX.Element {
  return (
    <div
      data-slot="container"
      className={cn(
        "mx-auto w-full px-4 md:px-6 lg:px-10",
        narrow ? "max-w-4xl" : "max-w-[1440px]",
        className,
      )}
      {...props}
    />
  );
}

const sectionVariants = cva("w-full", {
  variants: {
    spacing: {
      none: "py-0",
      sm: "py-6 md:py-8",
      md: "py-8 md:py-12",
      lg: "py-12 md:py-16 lg:py-20",
    },
  },
  defaultVariants: {
    spacing: "md",
  },
});

export interface SectionProps
  extends React.HTMLAttributes<HTMLElement>, VariantProps<typeof sectionVariants> {}

export function Section({ spacing, className, ...props }: SectionProps): React.JSX.Element {
  return (
    <section
      data-slot="section"
      className={cn(sectionVariants({ spacing }), className)}
      {...props}
    />
  );
}

const gapVariants = {
  xs: "gap-1.5",
  sm: "gap-2.5",
  md: "gap-4",
  lg: "gap-6",
  xl: "gap-8",
} as const;

export interface StackProps extends React.HTMLAttributes<HTMLDivElement> {
  gap?: keyof typeof gapVariants;
}

export function Stack({ gap = "md", className, ...props }: StackProps): React.JSX.Element {
  return (
    <div
      data-slot="stack"
      className={cn("flex min-w-0 flex-col", gapVariants[gap], className)}
      {...props}
    />
  );
}

export interface InlineProps extends React.HTMLAttributes<HTMLDivElement> {
  gap?: keyof typeof gapVariants;
  align?: "start" | "center" | "end" | "baseline";
  justify?: "start" | "between" | "end" | "center";
  wrap?: boolean;
}

const alignMap = {
  start: "items-start",
  center: "items-center",
  end: "items-end",
  baseline: "items-baseline",
} as const;

const justifyMap = {
  start: "justify-start",
  between: "justify-between",
  end: "justify-end",
  center: "justify-center",
} as const;

export function Inline({
  gap = "sm",
  align = "center",
  justify = "start",
  wrap = true,
  className,
  ...props
}: InlineProps): React.JSX.Element {
  return (
    <div
      data-slot="inline"
      className={cn(
        "flex min-w-0",
        wrap ? "flex-wrap" : "flex-nowrap",
        alignMap[align],
        justifyMap[justify],
        gapVariants[gap],
        className,
      )}
      {...props}
    />
  );
}

const gridVariants = cva("grid min-w-0", {
  variants: {
    columns: {
      1: "grid-cols-1",
      2: "grid-cols-1 sm:grid-cols-2",
      3: "grid-cols-1 sm:grid-cols-2 lg:grid-cols-3",
      4: "grid-cols-1 sm:grid-cols-2 lg:grid-cols-4",
      commerce: "grid-cols-2 md:grid-cols-3 lg:grid-cols-4",
    },
    gap: {
      sm: "gap-3",
      md: "gap-4 md:gap-6",
      lg: "gap-6 md:gap-8",
    },
  },
  defaultVariants: {
    columns: 3,
    gap: "md",
  },
});

export interface GridProps
  extends React.HTMLAttributes<HTMLDivElement>, VariantProps<typeof gridVariants> {}

export function Grid({ columns, gap, className, ...props }: GridProps): React.JSX.Element {
  return (
    <div data-slot="grid" className={cn(gridVariants({ columns, gap }), className)} {...props} />
  );
}

export interface DividerProps extends React.HTMLAttributes<HTMLHRElement> {
  decorative?: boolean;
}

export function Divider({
  decorative = true,
  className,
  ...props
}: DividerProps): React.JSX.Element {
  return (
    <hr
      data-slot="divider"
      aria-hidden={decorative ? "true" : undefined}
      className={cn("border-0 border-t border-border", className)}
      {...props}
    />
  );
}

export type VisuallyHiddenProps = React.HTMLAttributes<HTMLSpanElement>;

export function VisuallyHidden({ className, ...props }: VisuallyHiddenProps): React.JSX.Element {
  return <span data-slot="visually-hidden" className={cn("sr-only", className)} {...props} />;
}
