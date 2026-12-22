"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { LogOut, User } from "lucide-react";
import { Button } from "@commerceos/ui";
import { createBrowserStorefrontClient } from "../../lib/api/browser-client";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export function StorefrontAccountAction(): React.JSX.Element {
  const router = useRouter();
  const { session, setSession } = useShopperSession();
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
      router.refresh();
    } catch {
      // Keep current session indicator on transient outage without faking logout
    } finally {
      setSigningOut(false);
    }
  }

  if (session.status === "AUTHENTICATED") {
    return (
      <div
        className="flex min-w-0 items-center gap-1 sm:gap-2"
        data-testid="shopper-session-status"
      >
        <Link
          href="/account"
          prefetch={false}
          aria-label={`My account: ${session.shopper.displayName}`}
          className="inline-flex min-h-11 items-center gap-1.5 rounded-[6px] px-2 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
        >
          <User className="h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
          <span className="hidden max-w-[140px] truncate sm:inline">
            {session.shopper.displayName}
          </span>
        </Link>
        <Button
          variant="ghost"
          size="sm"
          loading={signingOut}
          loadingText="Signing out"
          onClick={handleSignOut}
          aria-label="Sign out"
        >
          <LogOut className="h-3.5 w-3.5" aria-hidden="true" />
          <span className="hidden sm:inline">Sign out</span>
        </Button>
      </div>
    );
  }

  if (session.status === "SESSION_EXPIRED") {
    return (
      <Link
        href="/auth/login?reason=expired"
        prefetch={false}
        data-testid="shopper-session-status"
        className="inline-flex min-h-11 items-center gap-1.5 rounded-[6px] px-2 text-sm font-medium text-warning hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
      >
        <User className="h-4 w-4 shrink-0" aria-hidden="true" />
        <span>Sign in</span>
      </Link>
    );
  }

  if (session.status === "AUTH_UNAVAILABLE") {
    return (
      <span
        data-testid="shopper-session-status"
        className="inline-flex min-h-11 items-center gap-1.5 text-sm text-ink-muted"
      >
        <User className="h-4 w-4 shrink-0" aria-hidden="true" />
        <span>Account unavailable</span>
      </span>
    );
  }

  return (
    <Link
      href="/auth/login"
      prefetch={false}
      data-testid="shopper-session-status"
      aria-label="Sign in"
      className="inline-flex min-h-11 items-center gap-1.5 rounded-[6px] px-2 text-sm font-medium text-ink-muted hover:bg-surface-subtle hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
    >
      <User className="h-4 w-4 shrink-0" aria-hidden="true" />
      <span className="hidden sm:inline">Sign in</span>
    </Link>
  );
}
