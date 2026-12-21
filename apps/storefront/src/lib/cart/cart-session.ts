import type { BrowserCartClient } from "./cart-client";

const CART_SYNC_CHANNEL_NAME = "commerceos_cart_sync";

/**
 * In-memory per-client CSRF synchronizer token manager.
 * Never persists CSRF tokens or guest cart credentials to localStorage/sessionStorage.
 */
export class InMemoryCsrfManager {
  private token: string | null = null;
  private inflight: Promise<string> | null = null;

  public reset(): void {
    this.token = null;
  }

  public async getToken(
    client: Pick<BrowserCartClient, "getCsrfToken">,
    forceRefresh = false,
  ): Promise<string> {
    if (!forceRefresh && this.token) {
      return this.token;
    }
    if (!forceRefresh && this.inflight) {
      return this.inflight;
    }
    const pending = client
      .getCsrfToken()
      .then((res) => {
        if (!res.csrfToken || res.csrfToken.trim().length === 0) {
          throw new Error("Missing CSRF token from storefront security endpoint.");
        }
        this.token = res.csrfToken;
        return res.csrfToken;
      })
      .finally(() => {
        if (this.inflight === pending) {
          this.inflight = null;
        }
      });
    this.inflight = pending;
    return pending;
  }
}

export interface CartSyncMessage {
  readonly type: "CART_INVALIDATED";
  readonly host: string;
  readonly senderId: string;
}

const TAB_SENDER_ID =
  typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
    ? crypto.randomUUID()
    : `tab-${Math.random().toString(36).slice(2)}`;

/**
 * Broadcasts non-sensitive invalidation signals across tabs of the same origin so peer tabs
 * reconcile against the backend without sharing tokens, shopper IDs, or cart contents.
 */
export function notifyPeerTabsCartInvalidated(): void {
  if (typeof window === "undefined" || typeof BroadcastChannel === "undefined") {
    return;
  }
  try {
    const channel = new BroadcastChannel(CART_SYNC_CHANNEL_NAME);
    const msg: CartSyncMessage = {
      type: "CART_INVALIDATED",
      host: window.location.host,
      senderId: TAB_SENDER_ID,
    };
    channel.postMessage(msg);
    channel.close();
  } catch {
    // Ignore restricted BroadcastChannel environments cleanly.
  }
}

export function subscribePeerTabsCartInvalidated(onInvalidate: () => void): () => void {
  if (typeof window === "undefined" || typeof BroadcastChannel === "undefined") {
    return () => undefined;
  }
  try {
    const channel = new BroadcastChannel(CART_SYNC_CHANNEL_NAME);
    const handler = (event: MessageEvent<unknown>) => {
      const data = event.data as Partial<CartSyncMessage> | null;
      if (
        data &&
        data.type === "CART_INVALIDATED" &&
        typeof data.host === "string" &&
        data.host === window.location.host &&
        data.senderId !== TAB_SENDER_ID
      ) {
        onInvalidate();
      }
    };
    channel.addEventListener("message", handler);
    return () => {
      channel.removeEventListener("message", handler);
      channel.close();
    };
  } catch {
    return () => undefined;
  }
}
