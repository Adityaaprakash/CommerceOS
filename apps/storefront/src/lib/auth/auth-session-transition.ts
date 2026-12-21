import type { SessionResponse } from "@commerceos/api-client";
import type { SsrShopperSession } from "./session-types";

/**
 * Converts a backend `SessionResponse` into the safe client/SSR shopper identity snapshot.
 * Never persists raw session tokens, CSRF tokens, user IDs, or passwords.
 */
export function toSafeShopperSession(response: SessionResponse): SsrShopperSession {
  if (response.authenticated !== true || response.audience !== "SHOPPER") {
    return { status: "ANONYMOUS" };
  }
  const displayName =
    typeof response.displayName === "string" && response.displayName.trim().length > 0
      ? response.displayName.trim()
      : "Account";
  const emailMasked =
    typeof response.emailMasked === "string" && response.emailMasked.trim().length > 0
      ? response.emailMasked.trim()
      : null;

  return {
    status: "AUTHENTICATED",
    shopper: {
      displayName,
      emailMasked,
      emailVerified: Boolean(response.emailVerified),
    },
  };
}
