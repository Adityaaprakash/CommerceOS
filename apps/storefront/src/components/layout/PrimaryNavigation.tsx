import Link from "next/link";
import { TextLink } from "@commerceos/ui";
import type { StorefrontNavLink } from "../../lib/navigation/storefront-navigation";

export interface PrimaryNavigationProps {
  readonly items: readonly StorefrontNavLink[];
}

export function PrimaryNavigation({ items }: PrimaryNavigationProps) {
  if (items.length === 0) {
    return null;
  }

  return (
    <nav
      aria-label="Primary navigation"
      className="hidden min-w-0 md:flex md:items-center md:gap-6"
    >
      {items.map((item) => (
        <TextLink
          key={item.href}
          asChild
          variant="nav"
          className="whitespace-nowrap text-sm font-medium"
        >
          <Link href={item.href} prefetch={false}>
            {item.label}
          </Link>
        </TextLink>
      ))}
    </nav>
  );
}
