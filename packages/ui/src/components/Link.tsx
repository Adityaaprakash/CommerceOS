import * as React from "react";
import { Slot } from "@radix-ui/react-slot";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "../lib/cn";

const linkVariants = cva(
  "inline-flex items-center gap-1.5 font-medium transition-colors duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
  {
    variants: {
      variant: {
        inline: "text-accent-ink underline underline-offset-4 hover:opacity-80",
        nav: "text-ink-muted hover:text-ink min-h-11 px-1",
        subtle: "text-ink-muted underline-offset-4 hover:text-ink hover:underline",
      },
    },
    defaultVariants: {
      variant: "inline",
    },
  },
);

export interface TextLinkProps
  extends React.AnchorHTMLAttributes<HTMLAnchorElement>, VariantProps<typeof linkVariants> {
  asChild?: boolean;
}

export function TextLink({
  asChild = false,
  variant,
  className,
  ...props
}: TextLinkProps): React.JSX.Element {
  const Comp = asChild ? Slot : "a";
  return (
    <Comp data-slot="text-link" className={cn(linkVariants({ variant }), className)} {...props} />
  );
}
