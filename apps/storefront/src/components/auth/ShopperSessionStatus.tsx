"use client";

import { Badge } from "@commerceos/ui";
import { useShopperSession } from "./ShopperSessionProvider";

export function ShopperSessionStatus(): React.JSX.Element {
  const { session } = useShopperSession();

  if (session.status === "AUTHENTICATED") {
    return (
      <Badge tone="success" data-testid="shopper-session-status">
        Signed in: {session.shopper.displayName}
      </Badge>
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
        Account status unavailable
      </Badge>
    );
  }
  return (
    <Badge tone="neutral" data-testid="shopper-session-status">
      Guest session
    </Badge>
  );
}
