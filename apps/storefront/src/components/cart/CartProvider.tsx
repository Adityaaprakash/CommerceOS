"use client";

import * as React from "react";
import type { CartResponse } from "@commerceos/api-client";
import { createBrowserCartClient, type BrowserCartClient } from "../../lib/cart/cart-client";
import {
  EMPTY_CART_BOOTSTRAP,
  EMPTY_CART_SNAPSHOT,
  adaptCartResponse,
  buildAddCartItemPayload,
  classifyCartStatus,
  type CartBootstrapState,
  type CartServiceStatus,
  type CartSnapshot,
} from "../../lib/cart/cart-contract";
import { classifyCartError, type CartErrorSummary } from "../../lib/cart/cart-errors";
import {
  InMemoryCsrfManager,
  notifyPeerTabsCartInvalidated,
  subscribePeerTabsCartInvalidated,
} from "../../lib/cart/cart-session";
import type { Phase8ECartHandoff } from "../../lib/storefront/purchase-readiness";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export type CartMutationType =
  | "ADD"
  | "UPDATE"
  | "REMOVE"
  | "APPLY_COUPON"
  | "REMOVE_COUPON"
  | "CLEAR"
  | "REFRESH";

export interface CartMutatingAction {
  readonly type: CartMutationType;
  readonly itemId?: string;
}

export interface CartMutationOutcome {
  readonly ok: boolean;
  readonly cart: CartSnapshot | null;
  readonly error: CartErrorSummary | null;
  readonly reconciled: boolean;
}

export interface CartContextValue {
  readonly cartStatus: CartServiceStatus | "LOADING";
  readonly cart: CartSnapshot | null;
  readonly totalUnits: number | null;
  readonly isMutating: boolean;
  readonly mutatingAction: CartMutatingAction | null;
  readonly lastError: CartErrorSummary | null;
  readonly drawerOpen: boolean;
  readonly openDrawer: () => void;
  readonly closeDrawer: () => void;
  readonly clearError: () => void;
  readonly refreshCart: () => Promise<CartSnapshot | null>;
  readonly applyAuthoritativeCartResponse: (dto: CartResponse) => CartSnapshot;
  readonly addToCart: (handoff: Phase8ECartHandoff) => Promise<CartMutationOutcome>;
  readonly updateItemQuantity: (itemId: string, quantity: number) => Promise<CartMutationOutcome>;
  readonly removeItem: (itemId: string) => Promise<CartMutationOutcome>;
  readonly applyCoupon: (couponCode: string) => Promise<CartMutationOutcome>;
  readonly removeCoupon: () => Promise<CartMutationOutcome>;
  readonly clearCart: () => Promise<CartMutationOutcome>;
}

const CartContext = React.createContext<CartContextValue | null>(null);

export interface CartProviderProps {
  readonly initialCart?: CartBootstrapState;
  readonly clientFactory?: () => BrowserCartClient;
  readonly children: React.ReactNode;
}

interface CartClientOverride {
  readonly base: CartBootstrapState;
  readonly status: CartServiceStatus | "LOADING";
  readonly cart: CartSnapshot | null;
  readonly error: CartErrorSummary | null;
}

export function CartProvider({
  initialCart = EMPTY_CART_BOOTSTRAP,
  clientFactory,
  children,
}: CartProviderProps): React.JSX.Element {
  const { session } = useShopperSession();
  const [clientOverride, setClientOverride] = React.useState<CartClientOverride | null>(null);
  const [mutatingAction, setMutatingAction] = React.useState<CartMutatingAction | null>(null);
  const [drawerOpen, setDrawerOpen] = React.useState(false);

  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserCartClient()),
    [clientFactory],
  );
  const csrfManagerRef = React.useRef<InMemoryCsrfManager | null>(null);
  const getCsrfManager = React.useCallback(() => {
    if (!csrfManagerRef.current) {
      csrfManagerRef.current = new InMemoryCsrfManager();
    }
    return csrfManagerRef.current;
  }, []);

  const mutationInFlightRef = React.useRef(false);
  const snapshotSeqRef = React.useRef(0);
  const lastAuthStatusRef = React.useRef(session.status);

  const activeOverride =
    clientOverride && clientOverride.base === initialCart ? clientOverride : null;
  const cartStatus: CartServiceStatus | "LOADING" = activeOverride
    ? activeOverride.status
    : initialCart.status;
  const cart: CartSnapshot | null = activeOverride ? activeOverride.cart : initialCart.cart;
  const lastError: CartErrorSummary | null = activeOverride ? activeOverride.error : null;

  const setCartSnapshotState = React.useCallback(
    (
      nextStatus: CartServiceStatus | "LOADING",
      nextCart: CartSnapshot | null,
      nextError: CartErrorSummary | null = null,
    ) => {
      setClientOverride({
        base: initialCart,
        status: nextStatus,
        cart: nextCart,
        error: nextError,
      });
    },
    [initialCart],
  );

  const commitSnapshot = React.useCallback(
    (snapshot: CartSnapshot, seq: number, error: CartErrorSummary | null = null) => {
      if (seq < snapshotSeqRef.current) {
        return;
      }
      snapshotSeqRef.current = seq;
      setCartSnapshotState(classifyCartStatus(snapshot), snapshot, error);
    },
    [setCartSnapshotState],
  );

  const applyAuthoritativeCartResponse = React.useCallback(
    (dto: CartResponse): CartSnapshot => {
      const seq = ++snapshotSeqRef.current;
      const snapshot = adaptCartResponse(dto);
      setCartSnapshotState(classifyCartStatus(snapshot), snapshot, null);
      notifyPeerTabsCartInvalidated();
      void seq;
      return snapshot;
    },
    [setCartSnapshotState],
  );

  const fetchAndCommitCart = React.useCallback(async (): Promise<CartSnapshot | null> => {
    const seq = ++snapshotSeqRef.current;
    try {
      const dto = await client.getCart();
      if (seq < snapshotSeqRef.current) {
        return null;
      }
      const snapshot = adaptCartResponse(dto);
      commitSnapshot(snapshot, seq, null);
      return snapshot;
    } catch (error) {
      if (seq < snapshotSeqRef.current) {
        return null;
      }
      const classified = classifyCartError(error);
      if (classified.kind === "EXPIRED_SESSION") {
        setCartSnapshotState("EXPIRED", EMPTY_CART_SNAPSHOT, null);
        return EMPTY_CART_SNAPSHOT;
      }
      setCartSnapshotState("UNAVAILABLE", null, classified);
      return null;
    }
  }, [client, commitSnapshot, setCartSnapshotState]);

  // Clear expired guest cart cookie cleanly on first client mount if SSR detected a stale cookie.
  React.useEffect(() => {
    if (!initialCart.needsCookieClear) {
      return;
    }
    let cancelled = false;
    void Promise.resolve().then(async () => {
      if (!cancelled) {
        await fetchAndCommitCart();
      }
    });
    return () => {
      cancelled = true;
    };
  }, [initialCart.needsCookieClear, fetchAndCommitCart]);

  // Reset CSRF cache & refresh cart when shopper authentication status changes (e.g., sign out).
  React.useEffect(() => {
    if (lastAuthStatusRef.current === session.status) {
      return;
    }
    lastAuthStatusRef.current = session.status;
    getCsrfManager().reset();
    let cancelled = false;
    void Promise.resolve().then(async () => {
      if (!cancelled) {
        await fetchAndCommitCart();
      }
    });
    return () => {
      cancelled = true;
    };
  }, [session.status, fetchAndCommitCart, getCsrfManager]);

  // Reconcile on non-sensitive peer-tab invalidation signals.
  React.useEffect(() => {
    return subscribePeerTabsCartInvalidated(() => {
      if (!mutationInFlightRef.current) {
        void fetchAndCommitCart();
      }
    });
  }, [fetchAndCommitCart]);

  const executeMutation = React.useCallback(
    async (
      action: CartMutatingAction,
      runner: (activeClient: BrowserCartClient, csrfToken: string) => Promise<CartResponse>,
    ): Promise<CartMutationOutcome> => {
      if (mutationInFlightRef.current) {
        return {
          ok: false,
          cart,
          error: {
            kind: "UNKNOWN",
            status: 409,
            code: "MUTATION_IN_FLIGHT",
            message: "Another shopping bag update is already in progress.",
            violations: [],
            recoverableByRefresh: false,
          },
          reconciled: false,
        };
      }

      mutationInFlightRef.current = true;
      setMutatingAction(action);
      const csrfManager = getCsrfManager();

      try {
        let csrfToken = await csrfManager.getToken(client);
        let dto: CartResponse;
        try {
          dto = await runner(client, csrfToken);
        } catch (err) {
          const firstCheck = classifyCartError(err);
          if (firstCheck.kind === "CSRF_INVALID") {
            csrfManager.reset();
            csrfToken = await csrfManager.getToken(client, true);
            dto = await runner(client, csrfToken);
          } else {
            throw err;
          }
        }

        const seq = ++snapshotSeqRef.current;
        const snapshot = adaptCartResponse(dto);
        commitSnapshot(snapshot, seq, null);
        notifyPeerTabsCartInvalidated();
        return { ok: true, cart: snapshot, error: null, reconciled: false };
      } catch (error) {
        const classified = classifyCartError(error);
        let reconciled = false;
        let currentCart = cart;

        if (
          classified.kind === "AMBIGUOUS_NETWORK" ||
          classified.kind === "VERSION_CONFLICT" ||
          classified.kind === "NOT_FOUND"
        ) {
          const seq = ++snapshotSeqRef.current;
          try {
            const dto = await client.getCart();
            const refreshed = adaptCartResponse(dto);
            commitSnapshot(refreshed, seq, classified);
            reconciled = true;
            currentCart = refreshed;
          } catch {
            setCartSnapshotState(cartStatus, cart, classified);
          }
        } else if (classified.kind === "EXPIRED_SESSION") {
          csrfManager.reset();
          setCartSnapshotState("EXPIRED", EMPTY_CART_SNAPSHOT, classified);
          currentCart = EMPTY_CART_SNAPSHOT;
          reconciled = true;
        } else {
          setCartSnapshotState(cartStatus, cart, classified);
        }

        return { ok: false, cart: currentCart, error: classified, reconciled };
      } finally {
        mutationInFlightRef.current = false;
        setMutatingAction(null);
      }
    },
    [cart, cartStatus, client, commitSnapshot, getCsrfManager, setCartSnapshotState],
  );

  const addToCart = React.useCallback(
    async (handoff: Phase8ECartHandoff): Promise<CartMutationOutcome> => {
      let payload: ReturnType<typeof buildAddCartItemPayload>;
      try {
        payload = buildAddCartItemPayload(handoff);
      } catch (err) {
        const classified = classifyCartError(err);
        setCartSnapshotState(cartStatus, cart, classified);
        return { ok: false, cart, error: classified, reconciled: false };
      }
      return executeMutation({ type: "ADD" }, (activeClient, csrfToken) =>
        activeClient.addItem(payload, csrfToken),
      );
    },
    [cart, cartStatus, executeMutation, setCartSnapshotState],
  );

  const updateItemQuantity = React.useCallback(
    async (itemId: string, quantity: number): Promise<CartMutationOutcome> => {
      const version = cart?.version ?? 0;
      if (version < 1) {
        const refreshed = await fetchAndCommitCart();
        const latestVersion = refreshed?.version ?? 0;
        if (latestVersion < 1) {
          const classified = classifyCartError(
            new Error("Cart version unavailable. Please refresh your bag."),
          );
          setCartSnapshotState(cartStatus, refreshed, classified);
          return { ok: false, cart: refreshed, error: classified, reconciled: true };
        }
        return executeMutation({ type: "UPDATE", itemId }, (activeClient, csrfToken) =>
          activeClient.updateItemQuantity(itemId, latestVersion, { quantity }, csrfToken),
        );
      }
      return executeMutation({ type: "UPDATE", itemId }, (activeClient, csrfToken) =>
        activeClient.updateItemQuantity(itemId, version, { quantity }, csrfToken),
      );
    },
    [cart, cartStatus, executeMutation, fetchAndCommitCart, setCartSnapshotState],
  );

  const removeItem = React.useCallback(
    async (itemId: string): Promise<CartMutationOutcome> => {
      const version = cart && cart.version >= 1 ? cart.version : null;
      return executeMutation({ type: "REMOVE", itemId }, (activeClient, csrfToken) =>
        activeClient.removeItem(itemId, version, csrfToken),
      );
    },
    [cart, executeMutation],
  );

  const clearCart = React.useCallback(async (): Promise<CartMutationOutcome> => {
    return executeMutation({ type: "CLEAR" }, (activeClient, csrfToken) =>
      activeClient.clearCart(csrfToken),
    );
  }, [executeMutation]);

  const applyCoupon = React.useCallback(
    async (couponCode: string): Promise<CartMutationOutcome> => {
      return executeMutation({ type: "APPLY_COUPON" }, (activeClient, csrfToken) =>
        activeClient.applyCoupon({ couponCode }, csrfToken),
      );
    },
    [executeMutation],
  );

  const removeCoupon = React.useCallback(async (): Promise<CartMutationOutcome> => {
    return executeMutation({ type: "REMOVE_COUPON" }, (activeClient, csrfToken) =>
      activeClient.removeCoupon(csrfToken),
    );
  }, [executeMutation]);

  const openDrawer = React.useCallback(() => setDrawerOpen(true), []);
  const closeDrawer = React.useCallback(() => setDrawerOpen(false), []);
  const clearError = React.useCallback(() => {
    setCartSnapshotState(cartStatus, cart, null);
  }, [cart, cartStatus, setCartSnapshotState]);

  const totalUnits = cartStatus === "UNAVAILABLE" ? null : cart ? cart.totalUnits : 0;

  const value = React.useMemo<CartContextValue>(
    () => ({
      cartStatus,
      cart,
      totalUnits,
      isMutating: mutatingAction !== null,
      mutatingAction,
      lastError,
      drawerOpen,
      openDrawer,
      closeDrawer,
      clearError,
      refreshCart: fetchAndCommitCart,
      applyAuthoritativeCartResponse,
      addToCart,
      updateItemQuantity,
      removeItem,
      applyCoupon,
      removeCoupon,
      clearCart,
    }),
    [
      cartStatus,
      cart,
      totalUnits,
      mutatingAction,
      lastError,
      drawerOpen,
      openDrawer,
      closeDrawer,
      clearError,
      fetchAndCommitCart,
      applyAuthoritativeCartResponse,
      addToCart,
      updateItemQuantity,
      removeItem,
      applyCoupon,
      removeCoupon,
      clearCart,
    ],
  );

  return <CartContext.Provider value={value}>{children}</CartContext.Provider>;
}

export function useCart(): CartContextValue {
  const ctx = React.useContext(CartContext);
  if (!ctx) {
    return {
      cartStatus: "EMPTY",
      cart: EMPTY_CART_SNAPSHOT,
      totalUnits: 0,
      isMutating: false,
      mutatingAction: null,
      lastError: null,
      drawerOpen: false,
      openDrawer: () => undefined,
      closeDrawer: () => undefined,
      clearError: () => undefined,
      refreshCart: async () => EMPTY_CART_SNAPSHOT,
      applyAuthoritativeCartResponse: adaptCartResponse,
      addToCart: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
      updateItemQuantity: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
      removeItem: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
      applyCoupon: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
      removeCoupon: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
      clearCart: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
    };
  }
  return ctx;
}
