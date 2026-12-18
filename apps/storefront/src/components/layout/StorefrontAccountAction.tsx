"use client";

import * as React from "react";
import { LogOut, User } from "lucide-react";
import { Badge, Button } from "@commerceos/ui";
import { createBrowserStorefrontClient } from "../../lib/api/browser-client";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export function StorefrontAccountAction(): React.JSX.Element {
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
    } catch {
      // Keep current session indicator on transient outage without faking logout
    } finally {
      setSigningOut(false);
    }
  }

  if (session.status === "AUTHENTICATED") {
    return (
      <div className="flex min-w-0 items-center gap-2" data-testid="shopper-session-status">
        <span className="inline-flex min-h-11 items-center gap-1.5 text-sm font-medium text-ink">
          <User className="h-4 w-4 shrink-0 text-ink-muted" aria-hidden="true" />
          <span className="max-w-[140px] truncate">{session.shopper.displayName}</span>
        </span>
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
      <Badge tone="warning" data-testid="shopper-session-status">
        Session expired
      </Badge>
    );
  }

  if (session.status === "AUTH_UNAVAILABLE") {
    return (
      <Badge tone="neutral" data-testid="shopper-session-status">
        Account unavailable
      </Badge>
    );
  }

  return (
    <span
      data-testid="shopper-session-status"
      className="inline-flex min-h-11 items-center gap-1.5 text-sm text-ink-muted"
    >
      <User className="h-4 w-4 shrink-0" aria-hidden="true" />
      <span>Guest</span>
    </span>
  );
}
