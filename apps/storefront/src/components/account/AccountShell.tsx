"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import {
  Home,
  LogOut,
  MapPin,
  Package,
  RotateCcw,
  ShieldCheck,
  ShoppingBag,
  User,
} from "lucide-react";
import { Breadcrumb, Button, Container, Heading, Section, Text, cn } from "@commerceos/ui";
import { createBrowserStorefrontClient } from "../../lib/api/browser-client";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export type AccountNavSection =
  | "overview"
  | "orders"
  | "returns"
  | "profile"
  | "addresses"
  | "privacy";

export interface AccountShellProps {
  readonly brandName: string;
  readonly activeSection: AccountNavSection;
  readonly title: string;
  readonly description?: string;
  readonly children: React.ReactNode;
}

const NAV_ITEMS: ReadonlyArray<{
  readonly id: AccountNavSection;
  readonly href: string;
  readonly label: string;
  readonly icon: React.ComponentType<{
    readonly className?: string;
    readonly "aria-hidden"?: boolean;
  }>;
}> = [
  { id: "overview", href: "/account", label: "Overview", icon: Home },
  { id: "orders", href: "/account/orders", label: "Orders", icon: Package },
  { id: "returns", href: "/account/returns", label: "Returns", icon: RotateCcw },
  { id: "profile", href: "/account/profile", label: "Profile", icon: User },
  { id: "addresses", href: "/account/addresses", label: "Addresses", icon: MapPin },
  { id: "privacy", href: "/account/privacy", label: "Privacy", icon: ShieldCheck },
];

export function AccountShell({
  brandName,
  activeSection,
  title,
  description,
  children,
}: AccountShellProps): React.JSX.Element {
  const router = useRouter();
  const { setSession } = useShopperSession();
  const [signingOut, setSigningOut] = React.useState(false);

  async function handleSignOut() {
    if (signingOut) {
      return;
    }
    setSigningOut(true);
    try {
      const client = createBrowserStorefrontClient();
      const current = await client.getSession();
      if (current.csrfToken) {
        await client.logout(current.csrfToken);
      }
      setSession({ status: "ANONYMOUS" });
      router.push("/");
      router.refresh();
    } catch {
      setSigningOut(false);
    }
  }

  return (
    <Section spacing="md">
      <Container className="space-y-6">
        <Breadcrumb
          items={
            activeSection === "overview"
              ? [{ label: "Home", href: "/" }, { label: "My account" }]
              : [
                  { label: "Home", href: "/" },
                  { label: "My account", href: "/account" },
                  { label: title },
                ]
          }
        />

        <div className="border-b border-border pb-4">
          <Text variant="caption" className="uppercase tracking-wider text-ink-muted">
            {brandName}
          </Text>
          <Heading as="h1" variant="page" className="mt-1">
            {title}
          </Heading>
          {description ? (
            <Text variant="muted" className="mt-1 max-w-prose">
              {description}
            </Text>
          ) : null}
        </div>

        <div className="grid grid-cols-1 gap-6 lg:grid-cols-[240px_minmax(0,1fr)]">
          <aside className="min-w-0">
            <nav
              aria-label="Account navigation"
              data-slot="account-nav"
              className="flex gap-1 overflow-x-auto pb-1 lg:flex-col lg:overflow-visible lg:pb-0"
            >
              {NAV_ITEMS.map((item) => {
                const Icon = item.icon;
                const active = item.id === activeSection;
                return (
                  <Link
                    key={item.id}
                    href={item.href}
                    prefetch={false}
                    aria-current={active ? "page" : undefined}
                    className={cn(
                      "inline-flex min-h-11 shrink-0 items-center gap-2.5 rounded-[6px] px-3 py-2 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus",
                      active
                        ? "bg-surface text-ink ring-1 ring-border-strong"
                        : "text-ink-muted hover:bg-surface-subtle hover:text-ink",
                    )}
                  >
                    <Icon className="h-4 w-4 shrink-0" aria-hidden={true} />
                    <span>{item.label}</span>
                  </Link>
                );
              })}

              <Link
                href="/products"
                prefetch={false}
                className="inline-flex min-h-11 shrink-0 items-center gap-2.5 rounded-[6px] px-3 py-2 text-sm font-medium text-ink-muted transition-colors hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
              >
                <ShoppingBag className="h-4 w-4 shrink-0" aria-hidden={true} />
                <span>Continue shopping</span>
              </Link>

              <div className="hidden border-t border-border pt-2 lg:block">
                <Button
                  type="button"
                  variant="ghost"
                  className="w-full justify-start"
                  loading={signingOut}
                  loadingText="Signing out"
                  onClick={handleSignOut}
                  data-slot="account-signout-btn"
                >
                  <LogOut className="h-4 w-4 shrink-0" aria-hidden={true} />
                  <span>Sign out</span>
                </Button>
              </div>
            </nav>
          </aside>

          <div className="min-w-0">{children}</div>
        </div>
      </Container>
    </Section>
  );
}
