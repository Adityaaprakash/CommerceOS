"use client";

import * as React from "react";
import type { CartResponse, SessionResponse } from "@commerceos/api-client";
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
  IDLE_CART_MERGE_STATE,
  classifyCartMergeOutcome,
  classifyMergedCartWarnings,
  clearPendingCartMergeNotice,
  readPendingCartMergeNotice,
  recordPendingCartMergeNotice,
  type CartMergeBannerState,
} from "../../lib/cart/cart-merge";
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
  | "MERGE"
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
  readonly mergeState: CartMergeBannerState;
  readonly drawerOpen: boolean;
  readonly openDrawer: () => void;
  readonly closeDrawer: () => void;
  readonly clearError: () => void;
  readonly dismissMergeState: () => void;
  readonly refreshCart: () => Promise<CartSnapshot | null>;
  readonly applyAuthoritativeCartResponse: (dto: CartResponse) => CartSnapshot;
  readonly handlePostLoginCartMerge: (sessionResponse: SessionResponse) => Promise<void>;
  readonly retryGuestCartMerge: () => Promise<CartMutationOutcome>;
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
  const [mergeState, setMergeState] = React.useState<CartMergeBannerState>(IDLE_CART_MERGE_STATE);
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

  const sessionIdentityKey =
    session.status === "AUTHENTICATED"
      ? `AUTH:${session.shopper.displayName}:${session.shopper.emailMasked ?? ""}`
      : session.status;

  const mutationInFlightRef = React.useRef(false);
  const mergeInFlightRef = React.useRef(false);
  const snapshotSeqRef = React.useRef(0);
  const authEpochRef = React.useRef(0);
  const lastAuthIdentityRef = React.useRef(sessionIdentityKey);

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

  const fetchAndCommitCart = React.useCallback(
    async (options?: { readonly preserveError?: boolean }): Promise<CartSnapshot | null> => {
      const epoch = authEpochRef.current;
      const seq = ++snapshotSeqRef.current;
      try {
        const dto = await client.getCart();
        if (epoch !== authEpochRef.current || seq < snapshotSeqRef.current) {
          return null;
        }
        const snapshot = adaptCartResponse(dto);
        if (options?.preserveError) {
          if (seq < snapshotSeqRef.current) {
            return null;
          }
          snapshotSeqRef.current = seq;
          setClientOverride((prev) => {
            const existingError = prev && prev.base === initialCart ? prev.error : null;
            const retainedError =
              existingError && existingError.kind !== "AMBIGUOUS_NETWORK" ? existingError : null;
            return {
              base: initialCart,
              status: classifyCartStatus(snapshot),
              cart: snapshot,
              error: retainedError,
            };
          });
        } else {
          commitSnapshot(snapshot, seq, null);
        }
        return snapshot;
      } catch (error) {
        if (epoch !== authEpochRef.current || seq < snapshotSeqRef.current) {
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
    },
    [client, commitSnapshot, initialCart, setCartSnapshotState],
  );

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

  // Restore ephemeral non-PII merge status notices across SPA redirects (e.g. /auth/login -> /cart)
  React.useEffect(() => {
    if (!sessionIdentityKey.startsWith("AUTH:")) {
      return;
    }
    let cancelled = false;
    void Promise.resolve().then(() => {
      if (cancelled) {
        return;
      }
      const pending = readPendingCartMergeNotice(sessionIdentityKey);
      if (pending.status !== "NOT_REQUIRED") {
        setMergeState((prev) => (prev.status === "NOT_REQUIRED" ? pending : prev));
      }
    });
    return () => {
      cancelled = true;
    };
  }, [sessionIdentityKey]);

  // Reset CSRF cache, fence in-flight responses, clear merge notices on sign-out/switch, and refresh cart.
  React.useEffect(() => {
    if (lastAuthIdentityRef.current === sessionIdentityKey) {
      return;
    }
    const previousIdentity = lastAuthIdentityRef.current;
    lastAuthIdentityRef.current = sessionIdentityKey;
    authEpochRef.current += 1;
    getCsrfManager().reset();

    if (!sessionIdentityKey.startsWith("AUTH:") || previousIdentity.startsWith("AUTH:")) {
      clearPendingCartMergeNotice();
      setMergeState(IDLE_CART_MERGE_STATE);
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
  }, [sessionIdentityKey, fetchAndCommitCart, getCsrfManager]);

  // Reconcile on non-sensitive peer-tab invalidation signals without silently wiping active notices.
  React.useEffect(() => {
    return subscribePeerTabsCartInvalidated(() => {
      if (!mutationInFlightRef.current && !mergeInFlightRef.current) {
        void fetchAndCommitCart({ preserveError: true });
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

      const epoch = authEpochRef.current;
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

        if (epoch !== authEpochRef.current) {
          return { ok: false, cart: null, error: null, reconciled: false };
        }
        const seq = ++snapshotSeqRef.current;
        const snapshot = adaptCartResponse(dto);
        commitSnapshot(snapshot, seq, null);
        notifyPeerTabsCartInvalidated();
        return { ok: true, cart: snapshot, error: null, reconciled: false };
      } catch (error) {
        if (epoch !== authEpochRef.current) {
          return { ok: false, cart: null, error: null, reconciled: false };
        }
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
        const refreshed = await fetchAndCommitCart({ preserveError: true });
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

  const retryGuestCartMerge = React.useCallback(async (): Promise<CartMutationOutcome> => {
    if (mergeInFlightRef.current || mutationInFlightRef.current) {
      return {
        ok: false,
        cart,
        error: null,
        reconciled: false,
      };
    }

    const epoch = authEpochRef.current;
    mergeInFlightRef.current = true;
    mutationInFlightRef.current = true;
    setMutatingAction({ type: "MERGE" });
    setMergeState({ status: "MERGING", warnings: [], message: null });
    const csrfManager = getCsrfManager();

    try {
      let csrfToken = await csrfManager.getToken(client);
      let dto: CartResponse;
      try {
        dto = await client.mergeGuestCart(csrfToken);
      } catch (err) {
        const firstCheck = classifyCartError(err);
        if (firstCheck.kind === "CSRF_INVALID") {
          csrfManager.reset();
          csrfToken = await csrfManager.getToken(client, true);
          dto = await client.mergeGuestCart(csrfToken);
        } else {
          throw err;
        }
      }

      if (epoch !== authEpochRef.current) {
        return { ok: false, cart: null, error: null, reconciled: false };
      }
      const seq = ++snapshotSeqRef.current;
      const snapshot = adaptCartResponse(dto);
      commitSnapshot(snapshot, seq, null);
      const nextMergeState = classifyMergedCartWarnings(snapshot.warnings, true);
      recordPendingCartMergeNotice(lastAuthIdentityRef.current, nextMergeState);
      setMergeState(nextMergeState);
      notifyPeerTabsCartInvalidated();
      return { ok: true, cart: snapshot, error: null, reconciled: false };
    } catch (error) {
      if (epoch !== authEpochRef.current) {
        return { ok: false, cart: null, error: null, reconciled: false };
      }
      const classified = classifyCartError(error);
      let currentCart = cart;
      let reconciled = false;

      if (classified.kind === "AMBIGUOUS_NETWORK" || classified.kind === "VERSION_CONFLICT") {
        // Reconcile authoritative account cart before allowing another merge retry
        const refreshed = await fetchAndCommitCart({ preserveError: true });
        if (epoch !== authEpochRef.current) {
          return { ok: false, cart: null, error: null, reconciled: false };
        }
        reconciled = refreshed !== null;
        currentCart = refreshed;
        const unknownState: CartMergeBannerState = {
          status: "OUTCOME_UNKNOWN",
          warnings: [],
          message:
            "The connection interrupted while combining your bags. Check your bag status before trying again.",
        };
        recordPendingCartMergeNotice(lastAuthIdentityRef.current, unknownState);
        setMergeState(unknownState);
      } else if (classified.kind === "EXPIRED_SESSION") {
        csrfManager.reset();
        setCartSnapshotState("EXPIRED", EMPTY_CART_SNAPSHOT, classified);
        const expiredState: CartMergeBannerState = {
          status: "TERMINAL_ERROR",
          warnings: [],
          message: "Your session expired. Sign in again to combine your shopping bag.",
        };
        clearPendingCartMergeNotice();
        setMergeState(expiredState);
        currentCart = EMPTY_CART_SNAPSHOT;
        reconciled = true;
      } else {
        const retryState: CartMergeBannerState = {
          status: "RETRY_REQUIRED",
          warnings: [],
          message: classified.message,
        };
        recordPendingCartMergeNotice(lastAuthIdentityRef.current, retryState);
        setMergeState(retryState);
      }
      return { ok: false, cart: currentCart, error: classified, reconciled };
    } finally {
      mergeInFlightRef.current = false;
      mutationInFlightRef.current = false;
      setMutatingAction(null);
    }
  }, [cart, client, commitSnapshot, fetchAndCommitCart, getCsrfManager, setCartSnapshotState]);

  const handlePostLoginCartMerge = React.useCallback(
    async (sessionResponse: SessionResponse): Promise<void> => {
      if (sessionResponse.authenticated !== true || sessionResponse.audience !== "SHOPPER") {
        return;
      }
      const displayName =
        typeof sessionResponse.displayName === "string" &&
        sessionResponse.displayName.trim().length > 0
          ? sessionResponse.displayName.trim()
          : "Account";
      const emailMasked =
        typeof sessionResponse.emailMasked === "string" &&
        sessionResponse.emailMasked.trim().length > 0
          ? sessionResponse.emailMasked.trim()
          : "";
      const nextIdentityKey = `AUTH:${displayName}:${emailMasked}`;
      lastAuthIdentityRef.current = nextIdentityKey;
      authEpochRef.current += 1;
      getCsrfManager().reset();

      const classifiedMerge = classifyCartMergeOutcome(sessionResponse.cartMerge);
      if (classifiedMerge.status === "RETRY_REQUIRED") {
        recordPendingCartMergeNotice(nextIdentityKey, classifiedMerge);
        setMergeState(classifiedMerge);
        await retryGuestCartMerge();
        return;
      }

      recordPendingCartMergeNotice(nextIdentityKey, classifiedMerge);
      setMergeState(classifiedMerge);
      await fetchAndCommitCart();
      notifyPeerTabsCartInvalidated();
    },
    [fetchAndCommitCart, getCsrfManager, retryGuestCartMerge],
  );

  const openDrawer = React.useCallback(() => setDrawerOpen(true), []);
  const closeDrawer = React.useCallback(() => setDrawerOpen(false), []);
  const dismissMergeState = React.useCallback(() => {
    clearPendingCartMergeNotice();
    setMergeState(IDLE_CART_MERGE_STATE);
  }, []);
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
      mergeState,
      drawerOpen,
      openDrawer,
      closeDrawer,
      clearError,
      dismissMergeState,
      refreshCart: fetchAndCommitCart,
      applyAuthoritativeCartResponse,
      handlePostLoginCartMerge,
      retryGuestCartMerge,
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
      mergeState,
      drawerOpen,
      openDrawer,
      closeDrawer,
      clearError,
      dismissMergeState,
      fetchAndCommitCart,
      applyAuthoritativeCartResponse,
      handlePostLoginCartMerge,
      retryGuestCartMerge,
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
      mergeState: IDLE_CART_MERGE_STATE,
      drawerOpen: false,
      openDrawer: () => undefined,
      closeDrawer: () => undefined,
      clearError: () => undefined,
      dismissMergeState: () => undefined,
      refreshCart: async () => EMPTY_CART_SNAPSHOT,
      applyAuthoritativeCartResponse: adaptCartResponse,
      handlePostLoginCartMerge: async () => undefined,
      retryGuestCartMerge: async () => ({
        ok: false,
        cart: EMPTY_CART_SNAPSHOT,
        error: null,
        reconciled: false,
      }),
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
