"use client";

import * as React from "react";
import type { CartSnapshot } from "../../lib/cart/cart-contract";
import type { CartItemMediaMap } from "../../lib/cart/cart-media";
import {
  createBrowserCheckoutClient,
  type BrowserCheckoutClient,
} from "../../lib/checkout/checkout-client";
import {
  detectQuoteFinancialDelta,
  type AuthenticatedCheckoutAccountState,
  type CheckoutAddressFormValues,
  type CheckoutContactFormValues,
  type CheckoutPaymentMethod,
  type CheckoutQuoteResponse,
  type CheckoutServiceabilityState,
  type OrderPlacementResponse,
  type QuoteDeltaComparison,
} from "../../lib/checkout/checkout-contract";
import {
  classifyCheckoutError,
  classifyOrderPlacementError,
  type CheckoutErrorSummary,
  type OrderPlacementErrorSummary,
} from "../../lib/checkout/checkout-errors";
import {
  computeQuoteInputFingerprint,
  evaluateCheckoutReadiness,
} from "../../lib/checkout/checkout-readiness";
import {
  acquireOrderPlacementAttempt,
  canSubmitOrderPlacement,
  resolveOrderSubmissionState,
  type LogicalOrderAttempt,
} from "../../lib/checkout/order-placement";
import {
  validateCheckoutAddress,
  validateCheckoutContact,
  validatePinFormat,
  type CheckoutFieldErrors,
  type CheckoutFieldName,
} from "../../lib/checkout/checkout-validation";
import { InMemoryCsrfManager } from "../../lib/cart/cart-session";
import { useCart } from "../cart/CartProvider";
import { useShopperSession } from "../auth/ShopperSessionProvider";
import { CheckoutAddressSection } from "./CheckoutAddressSection";
import { CheckoutContactSection } from "./CheckoutContactSection";
import { CheckoutCouponSection } from "./CheckoutCouponSection";
import { CheckoutOrderResultCard } from "./CheckoutOrderResultCard";
import { CheckoutOrderSubmissionSection } from "./CheckoutOrderSubmissionSection";
import { CheckoutOrderSummary } from "./CheckoutOrderSummary";
import { CheckoutPaymentOptions } from "./CheckoutPaymentOptions";
import { CheckoutQuoteStatus } from "./CheckoutQuoteStatus";
import { CheckoutShippingSection } from "./CheckoutShippingSection";
import { CheckoutValidationSummary } from "./CheckoutValidationSummary";

export interface CheckoutFormProps {
  readonly cart: CartSnapshot;
  readonly mediaByItemId: CartItemMediaMap;
  readonly initialAccountState: AuthenticatedCheckoutAccountState;
  readonly brandName?: string;
  readonly cspNonce?: string;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
  readonly onOrderCreated?: (order: OrderPlacementResponse) => void;
}

export function CheckoutForm({
  cart,
  mediaByItemId,
  initialAccountState,
  brandName,
  cspNonce,
  checkoutClientFactory,
  onOrderCreated,
}: CheckoutFormProps): React.JSX.Element {
  const { session } = useShopperSession();
  const { applyCoupon, removeCoupon, refreshCart, isMutating: isCartMutating } = useCart();

  const checkoutClient = React.useMemo(
    () => (checkoutClientFactory ? checkoutClientFactory() : createBrowserCheckoutClient()),
    [checkoutClientFactory],
  );
  const csrfManagerRef = React.useRef<InMemoryCsrfManager | null>(null);
  const getCsrfManager = React.useCallback(() => {
    if (!csrfManagerRef.current) {
      csrfManagerRef.current = new InMemoryCsrfManager();
    }
    return csrfManagerRef.current;
  }, []);

  const isAuthenticated = session.status === "AUTHENTICATED" || initialAccountState.authenticated;
  const savedAddresses = React.useMemo(
    () => initialAccountState.addresses,
    [initialAccountState.addresses],
  );
  const [createdAddresses, setCreatedAddresses] = React.useState(savedAddresses);
  const [selectedAddressId, setSelectedAddressId] = React.useState<string | null>(
    initialAccountState.selectedAddressId,
  );
  const [useNewAddressForm, setUseNewAddressForm] = React.useState(
    !isAuthenticated || initialAccountState.addresses.length === 0,
  );

  const initialDefaultAddress = React.useMemo(() => {
    const chosen =
      savedAddresses.find((a) => a.id === initialAccountState.selectedAddressId) ??
      savedAddresses[0];
    return chosen ?? null;
  }, [savedAddresses, initialAccountState.selectedAddressId]);

  const [contact, setContact] = React.useState<CheckoutContactFormValues>(() => ({
    recipientName:
      initialDefaultAddress?.recipientName ??
      initialAccountState.profile?.displayName ??
      (session.status === "AUTHENTICATED" ? session.shopper.displayName : ""),
    email: initialAccountState.profile?.normalizedEmail ?? "",
    phone: initialDefaultAddress?.phone ?? initialAccountState.profile?.phone ?? "",
  }));

  const [address, setAddress] = React.useState<CheckoutAddressFormValues>({
    line1: "",
    line2: "",
    city: "",
    stateCode: "",
    postalCode: "",
    country: "IN",
  });

  const [paymentMethod, setPaymentMethod] = React.useState<CheckoutPaymentMethod>("PREPAID");
  const [fieldErrors, setFieldErrors] = React.useState<CheckoutFieldErrors>({});
  const [clientErrorMessages, setClientErrorMessages] = React.useState<readonly string[]>([]);
  const [errorSummary, setErrorSummary] = React.useState<CheckoutErrorSummary | null>(null);
  const [couponError, setCouponError] = React.useState<string | null>(null);
  const [codRejectionReason, setCodRejectionReason] = React.useState<string | null>(null);

  const [serviceability, setServiceability] = React.useState<CheckoutServiceabilityState>({
    status: "IDLE",
    postalCode: null,
    serviceable: false,
    codAvailable: false,
    message: null,
  });

  const [quote, setQuote] = React.useState<CheckoutQuoteResponse | null>(null);
  const [quoteFingerprint, setQuoteFingerprint] = React.useState<string | null>(null);
  const [quoteDelta, setQuoteDelta] = React.useState<QuoteDeltaComparison | null>(null);
  const [quoteChangeAckRequired, setQuoteChangeAckRequired] = React.useState(false);
  const [isQuotePending, setIsQuotePending] = React.useState(false);
  const [isOrderSubmitting, setIsOrderSubmitting] = React.useState(false);
  const [pendingAmbiguousAttempt, setPendingAmbiguousAttempt] =
    React.useState<LogicalOrderAttempt | null>(null);
  const [lastOrderError, setLastOrderError] = React.useState<OrderPlacementErrorSummary | null>(
    null,
  );
  const [localCreatedOrder, setLocalCreatedOrder] = React.useState<OrderPlacementResponse | null>(
    null,
  );
  const [isRefreshingOrderStatus, setIsRefreshingOrderStatus] = React.useState(false);
  const [orderStatusError, setOrderStatusError] = React.useState<string | null>(null);
  const [nowMs, setNowMs] = React.useState<number>(() => Date.now());

  const serviceabilitySeqRef = React.useRef(0);
  const quoteInFlightRef = React.useRef(false);
  const orderSubmitInFlightRef = React.useRef(false);
  const logicalAttemptRef = React.useRef<LogicalOrderAttempt | null>(null);

  const activeAddressRecord = React.useMemo(() => {
    if (!isAuthenticated || useNewAddressForm || !selectedAddressId) {
      return null;
    }
    return createdAddresses.find((a) => a.id === selectedAddressId) ?? null;
  }, [isAuthenticated, useNewAddressForm, selectedAddressId, createdAddresses]);

  const effectiveAddressForFingerprint: CheckoutAddressFormValues = React.useMemo(
    () =>
      activeAddressRecord
        ? {
            line1: activeAddressRecord.line1 ?? "",
            line2: activeAddressRecord.line2 ?? "",
            city: activeAddressRecord.city ?? "",
            stateCode: activeAddressRecord.stateCode ?? "",
            postalCode: activeAddressRecord.postalCode ?? "",
            country: "IN",
          }
        : address,
    [activeAddressRecord, address],
  );

  const effectiveContactForFingerprint: CheckoutContactFormValues = React.useMemo(
    () =>
      activeAddressRecord
        ? {
            recipientName: activeAddressRecord.recipientName ?? contact.recipientName,
            email: contact.email,
            phone: activeAddressRecord.phone ?? contact.phone,
          }
        : contact,
    [activeAddressRecord, contact],
  );

  const activePostalCode = effectiveAddressForFingerprint.postalCode;

  const currentFingerprint = computeQuoteInputFingerprint({
    cartId: cart.cartId,
    cartVersion: cart.version,
    appliedCouponCode: cart.appliedCouponCode,
    isAuthenticated,
    selectedAddressId: activeAddressRecord?.id ?? null,
    contact: effectiveContactForFingerprint,
    address: effectiveAddressForFingerprint,
    paymentMethod,
  });

  // Periodic tick while an active valid quote exists so natural 10-minute expiry updates UI.
  React.useEffect(() => {
    if (!quote?.expiresAt) {
      return;
    }
    const id = setInterval(() => {
      setNowMs(Date.now());
    }, 10_000);
    return () => clearInterval(id);
  }, [quote?.expiresAt]);

  const runServiceabilityCheck = React.useCallback(
    async (rawPin: string, externalSignal?: AbortSignal) => {
      const check = validatePinFormat(rawPin);
      if (!check.valid) {
        setServiceability({
          status: rawPin.trim().length === 0 ? "IDLE" : "INVALID_PIN",
          postalCode: rawPin.trim() || null,
          serviceable: false,
          codAvailable: false,
          message:
            rawPin.trim().length === 0
              ? null
              : (check.error ?? "Enter a valid 6-digit Indian PIN code."),
        });
        return;
      }

      const seq = ++serviceabilitySeqRef.current;
      setServiceability({
        status: "CHECKING",
        postalCode: check.pin,
        serviceable: false,
        codAvailable: false,
        message: null,
      });

      try {
        const res = await checkoutClient.checkServiceability(check.pin, externalSignal);
        if (seq !== serviceabilitySeqRef.current) {
          return;
        }
        const serviceable = Boolean(res.serviceable);
        const codAvailable = serviceable && Boolean(res.codAvailable);
        setServiceability({
          status: serviceable ? "SERVICEABLE" : "UNSERVICEABLE",
          postalCode: res.postalCode ?? check.pin,
          serviceable,
          codAvailable,
          message: serviceable
            ? null
            : `PIN ${res.postalCode ?? check.pin} is outside active delivery zones.`,
        });
        if (serviceable && !codAvailable && paymentMethod === "COD") {
          setPaymentMethod("PREPAID");
          setCodRejectionReason("Cash on Delivery is unavailable for this PIN code.");
        } else if (codAvailable) {
          setCodRejectionReason(null);
        }
      } catch (err) {
        if (externalSignal?.aborted || seq !== serviceabilitySeqRef.current) {
          return;
        }
        const classified = classifyCheckoutError(err);
        if (classified.kind === "VALIDATION_FAILED") {
          setServiceability({
            status: "INVALID_PIN",
            postalCode: check.pin,
            serviceable: false,
            codAvailable: false,
            message: classified.message,
          });
          return;
        }
        setServiceability({
          status: "PROVIDER_UNAVAILABLE",
          postalCode: check.pin,
          serviceable: false,
          codAvailable: false,
          message: classified.message,
        });
      }
    },
    [checkoutClient, paymentMethod],
  );

  // Debounced automatic PIN serviceability lookup when a complete 6-digit PIN is present.
  React.useEffect(() => {
    const trimmed = activePostalCode.trim();
    if (!/^[1-9][0-9]{5}$/.test(trimmed)) {
      return;
    }

    const controller = new AbortController();
    const timer = setTimeout(() => {
      void runServiceabilityCheck(trimmed, controller.signal);
    }, 250);

    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [activePostalCode, runServiceabilityCheck]);

  const trimmedActivePin = activePostalCode.trim();
  const effectiveServiceability = React.useMemo<CheckoutServiceabilityState>(
    () =>
      trimmedActivePin.length === 0
        ? {
            status: "IDLE",
            postalCode: null,
            serviceable: false,
            codAvailable: false,
            message: null,
          }
        : !/^[1-9][0-9]{5}$/.test(trimmedActivePin)
          ? trimmedActivePin.length >= 6
            ? {
                status: "INVALID_PIN",
                postalCode: trimmedActivePin,
                serviceable: false,
                codAvailable: false,
                message: "Enter a valid 6-digit Indian PIN code starting with 1-9.",
              }
            : {
                status: "IDLE",
                postalCode: null,
                serviceable: false,
                codAvailable: false,
                message: null,
              }
          : serviceability.postalCode === trimmedActivePin
            ? serviceability
            : {
                status: "CHECKING",
                postalCode: trimmedActivePin,
                serviceable: false,
                codAvailable: false,
                message: null,
              },
    [trimmedActivePin, serviceability],
  );

  const handleContactChange = React.useCallback(
    (field: keyof CheckoutContactFormValues, value: string) => {
      setContact((prev) => ({ ...prev, [field]: value }));
      setFieldErrors((prev) => {
        if (!prev[field]) {
          return prev;
        }
        const next = { ...prev };
        delete next[field];
        return next;
      });
      setErrorSummary(null);
      setLastOrderError(null);
      setQuoteChangeAckRequired(false);
      setClientErrorMessages([]);
    },
    [],
  );

  const handleAddressChange = React.useCallback(
    (field: keyof CheckoutAddressFormValues, value: string) => {
      setAddress((prev) => ({ ...prev, [field]: value }));
      setFieldErrors((prev) => {
        if (!prev[field]) {
          return prev;
        }
        const next = { ...prev };
        delete next[field];
        return next;
      });
      setErrorSummary(null);
      setLastOrderError(null);
      setQuoteChangeAckRequired(false);
      setClientErrorMessages([]);
    },
    [],
  );

  const handleBlurField = React.useCallback(
    (field: CheckoutFieldName) => {
      const contactCheck = validateCheckoutContact(contact);
      const addrCheck = validateCheckoutAddress(contact, address);
      const combined = { ...addrCheck.errors, ...contactCheck.errors };
      setFieldErrors((prev) => {
        const next = { ...prev };
        if (combined[field]) {
          next[field] = combined[field];
        } else {
          delete next[field];
        }
        return next;
      });
    },
    [contact, address],
  );

  const handleSelectSavedAddress = React.useCallback((addrId: string | null) => {
    if (addrId) {
      setSelectedAddressId(addrId);
      setUseNewAddressForm(false);
    } else {
      setUseNewAddressForm(true);
    }
    setFieldErrors({});
    setClientErrorMessages([]);
    setErrorSummary(null);
    setLastOrderError(null);
    setQuoteChangeAckRequired(false);
  }, []);

  const handleApplyCoupon = React.useCallback(
    async (code: string): Promise<boolean> => {
      setCouponError(null);
      setErrorSummary(null);
      setLastOrderError(null);
      setQuoteChangeAckRequired(false);
      const outcome = await applyCoupon(code);
      if (!outcome.ok) {
        setCouponError(outcome.error?.message ?? "Coupon could not be applied.");
        return false;
      }
      return true;
    },
    [applyCoupon],
  );

  const handleRemoveCoupon = React.useCallback(async (): Promise<boolean> => {
    setCouponError(null);
    setErrorSummary(null);
    setLastOrderError(null);
    setQuoteChangeAckRequired(false);
    const outcome = await removeCoupon();
    if (!outcome.ok) {
      setCouponError(outcome.error?.message ?? "Coupon could not be removed.");
      return false;
    }
    return true;
  }, [removeCoupon]);

  const handleCalculateQuote = React.useCallback(async () => {
    if (quoteInFlightRef.current || isCartMutating) {
      return;
    }

    const contactCheck = validateCheckoutContact(effectiveContactForFingerprint);
    const useSavedId = isAuthenticated && !useNewAddressForm && Boolean(activeAddressRecord?.id);
    const addrCheck = useSavedId
      ? null
      : validateCheckoutAddress(effectiveContactForFingerprint, address);

    const combinedErrors: CheckoutFieldErrors = {
      ...(addrCheck?.errors ?? {}),
      ...contactCheck.errors,
    };

    if (Object.keys(combinedErrors).length > 0 || !contactCheck.valid) {
      setFieldErrors(combinedErrors);
      setClientErrorMessages(Object.values(combinedErrors).filter((v): v is string => Boolean(v)));
      return;
    }

    if (effectiveServiceability.status === "UNSERVICEABLE") {
      setClientErrorMessages([
        effectiveServiceability.message ??
          "Destination PIN code is outside active merchant delivery zones.",
      ]);
      return;
    }

    setFieldErrors({});
    setClientErrorMessages([]);
    setErrorSummary(null);
    setCodRejectionReason(null);
    quoteInFlightRef.current = true;
    setIsQuotePending(true);

    const csrfManager = getCsrfManager();
    const requestCartVersion = cart.version;

    try {
      let csrfToken = await csrfManager.getToken(checkoutClient);
      let resolvedAddressId = activeAddressRecord?.id ?? null;

      // Authenticated shoppers using a new delivery address save it cleanly first so Backend
      // CheckoutQuoteService receives an owned addressId without forcing separate page navigation.
      if (isAuthenticated && !resolvedAddressId && addrCheck?.accountAddress) {
        try {
          const saved = await checkoutClient.createAccountAddress(
            addrCheck.accountAddress,
            csrfToken,
          );
          if (saved.id) {
            resolvedAddressId = saved.id;
            setCreatedAddresses((prev) => [...prev, saved]);
            setSelectedAddressId(saved.id);
            setUseNewAddressForm(false);
          }
        } catch (err) {
          const check = classifyCheckoutError(err);
          if (check.kind === "CSRF_INVALID") {
            csrfManager.reset();
            csrfToken = await csrfManager.getToken(checkoutClient, true);
            const saved = await checkoutClient.createAccountAddress(
              addrCheck.accountAddress,
              csrfToken,
            );
            if (saved.id) {
              resolvedAddressId = saved.id;
              setCreatedAddresses((prev) => [...prev, saved]);
              setSelectedAddressId(saved.id);
              setUseNewAddressForm(false);
            }
          } else {
            throw err;
          }
        }
      }

      const payload = isAuthenticated
        ? {
            cartVersion: requestCartVersion,
            addressId: resolvedAddressId ?? undefined,
            paymentMethod,
          }
        : {
            cartVersion: requestCartVersion,
            guestAddress: addrCheck?.guestAddress ?? undefined,
            paymentMethod,
          };

      let nextQuote: CheckoutQuoteResponse;
      try {
        nextQuote = await checkoutClient.createQuote(payload, csrfToken);
      } catch (err) {
        const firstCheck = classifyCheckoutError(err);
        if (firstCheck.kind === "CSRF_INVALID") {
          csrfManager.reset();
          csrfToken = await csrfManager.getToken(checkoutClient, true);
          nextQuote = await checkoutClient.createQuote(payload, csrfToken);
        } else {
          throw err;
        }
      }

      const nextFinger = computeQuoteInputFingerprint({
        cartId: cart.cartId,
        cartVersion: requestCartVersion,
        appliedCouponCode: cart.appliedCouponCode,
        isAuthenticated,
        selectedAddressId: resolvedAddressId,
        contact: effectiveContactForFingerprint,
        address: activeAddressRecord
          ? {
              line1: activeAddressRecord.line1 ?? address.line1,
              line2: activeAddressRecord.line2 ?? address.line2,
              city: activeAddressRecord.city ?? address.city,
              stateCode: activeAddressRecord.stateCode ?? address.stateCode,
              postalCode: activeAddressRecord.postalCode ?? address.postalCode,
              country: "IN",
            }
          : address,
        paymentMethod,
      });

      const delta = detectQuoteFinancialDelta(quote, nextQuote);
      setQuoteDelta(delta);
      setQuoteChangeAckRequired(delta !== null);
      setLastOrderError(null);
      setQuote(nextQuote);
      setQuoteFingerprint(nextFinger);
      setNowMs(Date.now());
      return nextQuote;
    } catch (err) {
      const classified = classifyCheckoutError(err);
      if (Object.keys(classified.fieldErrors).length > 0) {
        setFieldErrors((prev) => ({ ...prev, ...classified.fieldErrors }));
      }
      if (classified.kind === "COD_INELIGIBLE") {
        setCodRejectionReason(classified.message);
      }
      if (classified.shouldRefreshCart) {
        void refreshCart();
      }
      setErrorSummary(classified);
      return null;
    } finally {
      quoteInFlightRef.current = false;
      setIsQuotePending(false);
    }
  }, [
    isCartMutating,
    effectiveContactForFingerprint,
    isAuthenticated,
    useNewAddressForm,
    activeAddressRecord,
    address,
    effectiveServiceability,
    getCsrfManager,
    cart.version,
    cart.cartId,
    cart.appliedCouponCode,
    checkoutClient,
    paymentMethod,
    quote,
    refreshCart,
  ]);

  const executeOrderAttempt = React.useCallback(
    async (attempt: LogicalOrderAttempt) => {
      orderSubmitInFlightRef.current = true;
      setIsOrderSubmitting(true);
      setLastOrderError(null);
      setErrorSummary(null);
      const csrfManager = getCsrfManager();
      const previousLockedQuote = quote;

      try {
        let csrfToken = await csrfManager.getToken(checkoutClient);
        let order: OrderPlacementResponse;
        try {
          order = await checkoutClient.placeOrder(
            attempt.request,
            csrfToken,
            attempt.idempotencyKey,
          );
        } catch (err) {
          const initialClass = classifyOrderPlacementError(err);
          if (initialClass.status === 403 && initialClass.code === "CSRF_INVALID") {
            csrfManager.reset();
            csrfToken = await csrfManager.getToken(checkoutClient, true);
            order = await checkoutClient.placeOrder(
              attempt.request,
              csrfToken,
              attempt.idempotencyKey,
            );
          } else {
            throw err;
          }
        }

        logicalAttemptRef.current = null;
        setPendingAmbiguousAttempt(null);
        setQuoteDelta(null);
        setQuoteChangeAckRequired(false);
        setLocalCreatedOrder(order);
        onOrderCreated?.(order);
        void refreshCart();
      } catch (err) {
        const classified = classifyOrderPlacementError(err);
        if (classified.outcomeCategory === "OUTCOME_UNKNOWN") {
          const ambiguous: LogicalOrderAttempt = {
            ...attempt,
            status: "AMBIGUOUS",
          };
          logicalAttemptRef.current = ambiguous;
          setPendingAmbiguousAttempt(ambiguous);
          setLastOrderError(classified);
          return;
        }

        logicalAttemptRef.current = {
          ...attempt,
          status: "REJECTED",
        };
        setPendingAmbiguousAttempt(null);
        if (Object.keys(classified.fieldErrors).length > 0) {
          setFieldErrors((prev) => ({ ...prev, ...classified.fieldErrors }));
        }
        setLastOrderError(classified);

        if (classified.code === "QUOTE_CHANGED") {
          const fresh = await handleCalculateQuote();
          if (fresh && previousLockedQuote) {
            const delta = detectQuoteFinancialDelta(previousLockedQuote, fresh);
            if (delta) {
              setQuoteDelta(delta);
            }
            setQuoteChangeAckRequired(true);
            setLastOrderError(classified);
          } else {
            setQuoteFingerprint(null);
          }
        } else {
          if (classified.shouldRefreshQuote) {
            setQuoteFingerprint(null);
          }
          if (classified.shouldRefreshCart) {
            void refreshCart();
          }
        }
      } finally {
        orderSubmitInFlightRef.current = false;
        setIsOrderSubmitting(false);
      }
    },
    [getCsrfManager, checkoutClient, quote, onOrderCreated, refreshCart, handleCalculateQuote],
  );

  const readiness = evaluateCheckoutReadiness({
    cart,
    isCartMutating,
    isAuthenticated,
    selectedAddressId: activeAddressRecord?.id ?? null,
    contact: effectiveContactForFingerprint,
    address: effectiveAddressForFingerprint,
    serviceability: effectiveServiceability,
    paymentMethod,
    quote,
    quoteFingerprint,
    currentFingerprint,
    isQuotePending,
    nowMs,
  });

  const isQuoteCurrent = Boolean(quote && quoteFingerprint === currentFingerprint);
  const canCalculateQuote =
    !isCartMutating &&
    !isQuotePending &&
    !isOrderSubmitting &&
    effectiveServiceability.status !== "UNSERVICEABLE" &&
    cart.items.every((item) => item.available);

  const submissionState = resolveOrderSubmissionState({
    readiness,
    isSubmitting: isOrderSubmitting,
    pendingAmbiguousAttempt,
    quoteChangeAckRequired,
    lastOrderFailure: lastOrderError,
    createdOrder: localCreatedOrder,
  });

  const canPlaceOrder = canSubmitOrderPlacement({
    submissionState,
    readiness,
    quoteChangeAckRequired,
    pendingAmbiguousAttempt,
    isSubmitting: isOrderSubmitting,
    isCartMutating,
    isQuotePending,
  });

  const handlePlaceOrder = React.useCallback(async () => {
    if (
      orderSubmitInFlightRef.current ||
      isOrderSubmitting ||
      !canPlaceOrder ||
      !readiness.handoff
    ) {
      return;
    }
    const acquired = acquireOrderPlacementAttempt(logicalAttemptRef.current, readiness.handoff);
    if (acquired.mode === "RESUME_AMBIGUOUS") {
      await executeOrderAttempt(acquired.attempt);
      return;
    }
    logicalAttemptRef.current = acquired.attempt;
    await executeOrderAttempt(acquired.attempt);
  }, [isOrderSubmitting, canPlaceOrder, readiness.handoff, executeOrderAttempt]);

  const handleRecoverAmbiguousAttempt = React.useCallback(async () => {
    if (orderSubmitInFlightRef.current || isOrderSubmitting || !pendingAmbiguousAttempt) {
      return;
    }
    await executeOrderAttempt(pendingAmbiguousAttempt);
  }, [isOrderSubmitting, pendingAmbiguousAttempt, executeOrderAttempt]);

  const handleDiscardAmbiguousAttempt = React.useCallback(() => {
    if (orderSubmitInFlightRef.current || isOrderSubmitting) {
      return;
    }
    logicalAttemptRef.current = null;
    setPendingAmbiguousAttempt(null);
    setLastOrderError(null);
  }, [isOrderSubmitting]);

  const handleRefreshCreatedOrderStatus = React.useCallback(async () => {
    const orderId = localCreatedOrder?.orderId;
    if (!orderId || isRefreshingOrderStatus) {
      return;
    }
    setIsRefreshingOrderStatus(true);
    setOrderStatusError(null);
    try {
      const updated = await checkoutClient.getOrderStatus(orderId);
      setLocalCreatedOrder(updated);
    } catch (err) {
      const classified = classifyOrderPlacementError(err);
      setOrderStatusError(classified.message);
    } finally {
      setIsRefreshingOrderStatus(false);
    }
  }, [localCreatedOrder?.orderId, isRefreshingOrderStatus, checkoutClient]);

  if (localCreatedOrder) {
    return (
      <CheckoutOrderResultCard
        order={localCreatedOrder}
        brandName={brandName}
        cspNonce={cspNonce}
        checkoutClientFactory={checkoutClientFactory}
        isRefreshingStatus={isRefreshingOrderStatus}
        statusRefreshError={orderStatusError}
        onRefreshStatus={() => {
          void handleRefreshCreatedOrderStatus();
        }}
        onOrderUpdated={setLocalCreatedOrder}
      />
    );
  }

  return (
    <form
      noValidate
      onSubmit={(event) => {
        event.preventDefault();
      }}
      className="grid grid-cols-1 gap-8 lg:grid-cols-12"
      data-slot="checkout-workspace"
    >
      <div className="space-y-6 lg:col-span-7">
        <CheckoutValidationSummary
          errorSummary={errorSummary}
          clientErrorMessages={clientErrorMessages}
          onDismiss={() => setErrorSummary(null)}
          onRefreshCart={() => {
            void refreshCart();
          }}
        />

        <CheckoutContactSection
          values={contact}
          errors={fieldErrors}
          isAuthenticated={isAuthenticated}
          authenticatedEmailMasked={
            session.status === "AUTHENTICATED" ? session.shopper.emailMasked : null
          }
          disabled={isQuotePending || isOrderSubmitting}
          onChange={handleContactChange}
          onBlurField={handleBlurField}
        />

        <CheckoutAddressSection
          isAuthenticated={isAuthenticated}
          savedAddresses={createdAddresses}
          selectedAddressId={selectedAddressId}
          useNewAddressForm={useNewAddressForm}
          values={address}
          errors={fieldErrors}
          disabled={isQuotePending || isOrderSubmitting}
          onSelectSavedAddress={handleSelectSavedAddress}
          onChange={handleAddressChange}
          onBlurField={handleBlurField}
        />

        <CheckoutShippingSection
          activePostalCode={activePostalCode}
          serviceability={effectiveServiceability}
          currentQuote={quote}
          isQuoteCurrent={isQuoteCurrent}
          onCheckServiceability={(pin) => {
            void runServiceabilityCheck(pin);
          }}
        />

        <CheckoutCouponSection
          appliedCouponCode={cart.appliedCouponCode}
          coupon={cart.coupon}
          isMutating={isCartMutating || isQuotePending || isOrderSubmitting}
          couponError={couponError}
          onApplyCoupon={handleApplyCoupon}
          onRemoveCoupon={handleRemoveCoupon}
          onClearCouponError={() => setCouponError(null)}
        />

        <CheckoutPaymentOptions
          paymentMethod={paymentMethod}
          serviceability={effectiveServiceability}
          currentQuote={quote}
          isQuoteCurrent={isQuoteCurrent}
          codRejectionReason={codRejectionReason}
          disabled={isQuotePending || isOrderSubmitting}
          onChangePaymentMethod={(method) => {
            setPaymentMethod(method);
            setCodRejectionReason(null);
            setErrorSummary(null);
            setLastOrderError(null);
            setQuoteChangeAckRequired(false);
          }}
        />

        <CheckoutQuoteStatus
          status={readiness.status}
          quote={quote}
          quoteDelta={quoteDelta}
          quoteChangeAckRequired={quoteChangeAckRequired}
          blockingReason={readiness.blockingReason}
          isQuotePending={isQuotePending}
          canCalculateQuote={canCalculateQuote}
          nowMs={nowMs}
          onRefreshQuote={() => {
            void handleCalculateQuote();
          }}
          onAcknowledgeDelta={() => {
            setQuoteChangeAckRequired(false);
            setLastOrderError(null);
          }}
          onDismissDelta={() => setQuoteDelta(null)}
        />

        <CheckoutOrderSubmissionSection
          submissionState={submissionState}
          readiness={readiness}
          paymentMethod={paymentMethod}
          isQuotePending={isQuotePending}
          isQuoteCurrent={isQuoteCurrent}
          canCalculateQuote={canCalculateQuote}
          isSubmitting={isOrderSubmitting}
          canPlaceOrder={canPlaceOrder}
          quoteChangeAckRequired={quoteChangeAckRequired}
          pendingAmbiguousAttempt={pendingAmbiguousAttempt}
          lastOrderError={lastOrderError}
          onCalculateQuote={() => {
            void handleCalculateQuote();
          }}
          onPlaceOrder={() => {
            void handlePlaceOrder();
          }}
          onRecoverAmbiguousAttempt={() => {
            void handleRecoverAmbiguousAttempt();
          }}
          onDiscardAmbiguousAttempt={handleDiscardAmbiguousAttempt}
          onRefreshCart={() => {
            void refreshCart();
          }}
        />
      </div>

      <div className="lg:col-span-5">
        <CheckoutOrderSummary
          cart={cart}
          mediaByItemId={mediaByItemId}
          quote={quote}
          isQuoteCurrent={isQuoteCurrent}
        />
      </div>
    </form>
  );
}
