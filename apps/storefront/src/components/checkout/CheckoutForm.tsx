"use client";

import * as React from "react";
import Link from "next/link";
import { Alert, Badge, Button, Text } from "@commerceos/ui";
import type { CartSnapshot } from "../../lib/cart/cart-contract";
import type { CartItemMediaMap } from "../../lib/cart/cart-media";
import {
  createBrowserCheckoutClient,
  type BrowserCheckoutClient,
} from "../../lib/checkout/checkout-client";
import {
  detectQuoteFinancialDelta,
  readMoneyMinor,
  type AuthenticatedCheckoutAccountState,
  type CheckoutAddressFormValues,
  type CheckoutContactFormValues,
  type CheckoutPaymentMethod,
  type CheckoutQuoteResponse,
  type CheckoutServiceabilityState,
  type QuoteDeltaComparison,
} from "../../lib/checkout/checkout-contract";
import {
  classifyCheckoutError,
  type CheckoutErrorSummary,
} from "../../lib/checkout/checkout-errors";
import {
  computeQuoteInputFingerprint,
  evaluateCheckoutReadiness,
} from "../../lib/checkout/checkout-readiness";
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
import { CheckoutOrderSummary } from "./CheckoutOrderSummary";
import { CheckoutPaymentOptions } from "./CheckoutPaymentOptions";
import { CheckoutQuoteStatus } from "./CheckoutQuoteStatus";
import { CheckoutShippingSection } from "./CheckoutShippingSection";
import { CheckoutValidationSummary } from "./CheckoutValidationSummary";

export interface CheckoutFormProps {
  readonly cart: CartSnapshot;
  readonly mediaByItemId: CartItemMediaMap;
  readonly initialAccountState: AuthenticatedCheckoutAccountState;
  readonly checkoutClientFactory?: () => BrowserCheckoutClient;
}

export function CheckoutForm({
  cart,
  mediaByItemId,
  initialAccountState,
  checkoutClientFactory,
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
  const [isQuotePending, setIsQuotePending] = React.useState(false);
  const [nowMs, setNowMs] = React.useState<number>(() => Date.now());

  const serviceabilitySeqRef = React.useRef(0);
  const quoteInFlightRef = React.useRef(false);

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
  }, []);

  const handleApplyCoupon = React.useCallback(
    async (code: string): Promise<boolean> => {
      setCouponError(null);
      setErrorSummary(null);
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
      setQuote(nextQuote);
      setQuoteFingerprint(nextFinger);
      setNowMs(Date.now());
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
    effectiveServiceability.status !== "UNSERVICEABLE" &&
    cart.items.every((item) => item.available);

  return (
    <div className="grid grid-cols-1 gap-8 lg:grid-cols-12" data-slot="checkout-workspace">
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
          disabled={isQuotePending}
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
          disabled={isQuotePending}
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
          isMutating={isCartMutating || isQuotePending}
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
          disabled={isQuotePending}
          onChangePaymentMethod={(method) => {
            setPaymentMethod(method);
            setCodRejectionReason(null);
            setErrorSummary(null);
          }}
        />

        <CheckoutQuoteStatus
          status={readiness.status}
          quote={quote}
          quoteDelta={quoteDelta}
          blockingReason={readiness.blockingReason}
          isQuotePending={isQuotePending}
          canCalculateQuote={canCalculateQuote}
          nowMs={nowMs}
          onRefreshQuote={() => {
            void handleCalculateQuote();
          }}
          onDismissDelta={() => setQuoteDelta(null)}
        />

        <section
          data-slot="checkout-ready-boundary"
          data-checkout-ready={readiness.status === "READY_FOR_ORDER_SUBMISSION" ? "true" : "false"}
          data-quote-id={readiness.handoff?.quoteId ?? ""}
          className="space-y-3 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
        >
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <Text className="text-sm font-semibold text-ink">
                Authoritative quote &amp; order submission boundary
              </Text>
              <Text variant="muted" className="text-xs">
                Checkout preparation creates no order, payment, or inventory reservation yet.
              </Text>
            </div>
            <Badge tone={readiness.status === "READY_FOR_ORDER_SUBMISSION" ? "success" : "neutral"}>
              {readiness.status}
            </Badge>
          </div>

          <div className="flex flex-col gap-3 sm:flex-row sm:items-center">
            <Button
              type="button"
              variant="primary"
              size="md"
              disabled={!canCalculateQuote}
              onClick={() => {
                void handleCalculateQuote();
              }}
              data-slot="checkout-calculate-quote-btn"
              className="min-h-11 sm:flex-1"
            >
              {isQuotePending
                ? "Calculating checkout quote…"
                : isQuoteCurrent
                  ? "Recalculate checkout quote"
                  : "Calculate checkout quote"}
            </Button>

            {readiness.status === "READY_FOR_ORDER_SUBMISSION" && readiness.handoff ? (
              <Button
                type="button"
                variant="outline"
                size="md"
                disabled
                data-slot="checkout-place-order-deferred"
                className="min-h-11 sm:flex-1"
              >
                Place order enabled in Phase 8E.4
              </Button>
            ) : null}
          </div>

          {readiness.status === "READY_FOR_ORDER_SUBMISSION" && readiness.handoff ? (
            <Alert tone="success" title="Checkout ready for Phase 8E.4 submission">
              <p className="text-xs">
                Authoritative Quote <span className="font-mono">{readiness.handoff.quoteId}</span>{" "}
                locked for Cart v{readiness.handoff.cartVersion} ({readiness.handoff.paymentMethod},
                payable minor units: {readMoneyMinor(readiness.handoff.expectedGrandTotal)} paise).
              </p>
            </Alert>
          ) : null}

          <div>
            <Link
              href="/cart"
              prefetch={false}
              className="text-xs font-medium text-accent-ink underline underline-offset-4"
            >
              Return to shopping bag
            </Link>
          </div>
        </section>
      </div>

      <div className="lg:col-span-5">
        <CheckoutOrderSummary
          cart={cart}
          mediaByItemId={mediaByItemId}
          quote={quote}
          isQuoteCurrent={isQuoteCurrent}
        />
      </div>
    </div>
  );
}
