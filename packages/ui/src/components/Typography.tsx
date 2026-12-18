import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "../lib/cn";

const headingVariants = cva("font-display text-ink tracking-tight", {
  variants: {
    variant: {
      display: "text-[28px] leading-[1.12] font-semibold md:text-[40px] lg:text-[48px]",
      page: "text-[24px] leading-[1.18] font-semibold md:text-[32px]",
      section: "text-[20px] leading-[1.22] font-semibold md:text-[24px]",
      card: "text-base leading-[1.3] font-semibold md:text-lg",
    },
  },
  defaultVariants: {
    variant: "section",
  },
});

export type HeadingElement = "h1" | "h2" | "h3" | "h4" | "p" | "span" | "div";

export interface HeadingProps
  extends React.HTMLAttributes<HTMLElement>, VariantProps<typeof headingVariants> {
  as?: HeadingElement;
}

export function Heading({
  as = "h2",
  variant,
  className,
  ...props
}: HeadingProps): React.JSX.Element {
  const Component = as;
  return (
    <Component
      data-slot="heading"
      className={cn(headingVariants({ variant }), className)}
      {...props}
    />
  );
}

const textVariants = cva("font-sans", {
  variants: {
    variant: {
      body: "text-base leading-relaxed text-ink",
      bodySm: "text-sm leading-relaxed text-ink",
      muted: "text-sm leading-relaxed text-ink-muted",
      subtle: "text-xs leading-normal text-ink-subtle",
      label: "text-sm leading-snug font-medium text-ink",
      caption: "text-xs leading-normal font-medium uppercase tracking-wider text-ink-muted",
    },
    tabular: {
      true: "cos-tabular",
      false: "",
    },
  },
  defaultVariants: {
    variant: "body",
    tabular: false,
  },
});

export type TextElement = "p" | "span" | "div" | "strong" | "em" | "small";

export interface TextProps
  extends React.HTMLAttributes<HTMLElement>, VariantProps<typeof textVariants> {
  as?: TextElement;
}

export function Text({
  as = "p",
  variant,
  tabular,
  className,
  ...props
}: TextProps): React.JSX.Element {
  const Component = as;
  return (
    <Component
      data-slot="text"
      className={cn(textVariants({ variant, tabular }), className)}
      {...props}
    />
  );
}
