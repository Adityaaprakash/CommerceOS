"use client";

import * as React from "react";
import Link from "next/link";
import { Menu } from "lucide-react";
import { Button, Divider, Drawer, Stack, Text } from "@commerceos/ui";
import type { StorefrontNavLink } from "../../lib/navigation/storefront-navigation";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export interface MobileNavigationProps {
  readonly brandName: string;
  readonly items: readonly StorefrontNavLink[];
  readonly publishedPages: readonly StorefrontNavLink[];
}

export function MobileNavigation({
  brandName,
  items,
  publishedPages,
}: MobileNavigationProps): React.JSX.Element {
  const [open, setOpen] = React.useState(false);
  const { session } = useShopperSession();
  const drawerId = React.useId();

  return (
    <div className="md:hidden">
      <Button
        variant="ghost"
        size="icon"
        aria-label="Open navigation menu"
        aria-expanded={open}
        aria-controls={open ? drawerId : undefined}
        onClick={() => setOpen(true)}
      >
        <Menu className="h-5 w-5" aria-hidden="true" />
      </Button>

      <Drawer
        open={open}
        onClose={() => setOpen(false)}
        side="left"
        title={brandName}
        description="Storefront navigation"
        closeLabel="Close navigation menu"
      >
        <div id={drawerId} className="flex flex-col gap-5">
          {items.length > 0 ? (
            <nav aria-label="Mobile navigation">
              <Stack gap="xs">
                {items.map((item) => (
                  <Link
                    key={item.href}
                    href={item.href}
                    prefetch={false}
                    onClick={() => setOpen(false)}
                    className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-base font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                  >
                    {item.label}
                  </Link>
                ))}
              </Stack>
            </nav>
          ) : (
            <Text variant="muted">Browse storefront collections and products as they publish.</Text>
          )}

          {publishedPages.length > 0 ? (
            <>
              <Divider />
              <nav aria-label="Storefront pages">
                <Stack gap="xs">
                  <Text variant="caption" className="px-3">
                    Information
                  </Text>
                  {publishedPages.map((page) => (
                    <Link
                      key={page.href}
                      href={page.href}
                      prefetch={false}
                      onClick={() => setOpen(false)}
                      className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                    >
                      {page.label}
                    </Link>
                  ))}
                </Stack>
              </nav>
            </>
          ) : null}

          <Divider />
          <div className="px-3">
            <Text variant="caption">Account</Text>
            <Text variant="bodySm" className="mt-1">
              {session.status === "AUTHENTICATED"
                ? `Signed in as ${session.shopper.displayName}`
                : session.status === "SESSION_EXPIRED"
                  ? "Session expired"
                  : session.status === "AUTH_UNAVAILABLE"
                    ? "Account status unavailable"
                    : "Browsing as guest"}
            </Text>
            {session.status === "AUTHENTICATED" ? (
              <Stack gap="xs" className="mt-2">
                <Link
                  href="/account"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  My account
                </Link>
                <Link
                  href="/account/orders"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Orders
                </Link>
                <Link
                  href="/account/returns"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Returns
                </Link>
                <Link
                  href="/account/profile"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Profile
                </Link>
                <Link
                  href="/account/addresses"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Saved addresses
                </Link>
                <Link
                  href="/account/privacy"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Privacy &amp; data
                </Link>
              </Stack>
            ) : (
              <Stack gap="xs" className="mt-2">
                <Link
                  href="/auth/login"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Sign in
                </Link>
                <Link
                  href="/auth/register"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Create account
                </Link>
                <Link
                  href="/track"
                  prefetch={false}
                  onClick={() => setOpen(false)}
                  className="flex min-h-11 items-center rounded-[6px] px-3 py-2 text-sm text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                >
                  Track order
                </Link>
              </Stack>
            )}
          </div>
        </div>
      </Drawer>
    </div>
  );
}
