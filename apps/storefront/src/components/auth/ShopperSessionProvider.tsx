"use client";

import * as React from "react";
import type { SsrShopperSession } from "../../lib/auth/session-types";

export type ClientShopperSession = SsrShopperSession;

interface ShopperSessionContextValue {
  readonly session: ClientShopperSession;
  readonly setSession: React.Dispatch<React.SetStateAction<ClientShopperSession>>;
}

const ShopperSessionContext = React.createContext<ShopperSessionContextValue | null>(null);

export interface ShopperSessionProviderProps {
  readonly initialSession: ClientShopperSession;
  readonly children: React.ReactNode;
}

/**
 * Hydrates client shopper state directly from the SSR-resolved safe identity representation
 * without firing an initial unauthenticated flash or storing credentials in client state.
 */
export function ShopperSessionProvider({
  initialSession,
  children,
}: ShopperSessionProviderProps): React.JSX.Element {
  const [clientOverride, setClientOverride] = React.useState<{
    readonly base: ClientShopperSession;
    readonly value: ClientShopperSession;
  } | null>(null);

  const session =
    clientOverride && clientOverride.base === initialSession
      ? clientOverride.value
      : initialSession;

  const setSession = React.useCallback<React.Dispatch<React.SetStateAction<ClientShopperSession>>>(
    (updater) => {
      setClientOverride((prev) => {
        const current = prev && prev.base === initialSession ? prev.value : initialSession;
        const next = typeof updater === "function" ? updater(current) : updater;
        return { base: initialSession, value: next };
      });
    },
    [initialSession],
  );

  const value = React.useMemo(() => ({ session, setSession }), [session, setSession]);
  return <ShopperSessionContext.Provider value={value}>{children}</ShopperSessionContext.Provider>;
}

export function useShopperSession(): ShopperSessionContextValue {
  const ctx = React.useContext(ShopperSessionContext);
  if (!ctx) {
    return {
      session: { status: "ANONYMOUS" },
      setSession: () => undefined,
    };
  }
  return ctx;
}
