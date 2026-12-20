"use client";

import * as React from "react";
import { Truck } from "lucide-react";
import { Alert, Button, Input } from "@commerceos/ui";

const INDIAN_PIN_RE = /^[1-9][0-9]{5}$/;

type ServiceabilityState =
  | { readonly kind: "IDLE" }
  | { readonly kind: "INVALID_PIN"; readonly message: string }
  | { readonly kind: "CHECKING"; readonly pin: string }
  | { readonly kind: "SERVICEABLE"; readonly pin: string; readonly codAvailable: boolean }
  | { readonly kind: "NOT_SERVICEABLE"; readonly pin: string }
  | { readonly kind: "RATE_LIMITED"; readonly message: string }
  | { readonly kind: "UNAVAILABLE"; readonly message: string };

export function ProductDeliveryCheck({ contextKey = "" }: { readonly contextKey?: string }) {
  const [pinInput, setPinInput] = React.useState("");
  const pinInputId = React.useId();
  const pinErrorId = `${pinInputId}-error`;
  const [result, setResult] = React.useState<
    (ServiceabilityState & { readonly key: string }) | null
  >(null);
  const requestSeqRef = React.useRef(0);
  const abortControllerRef = React.useRef<AbortController | null>(null);

  React.useEffect(() => {
    return () => {
      abortControllerRef.current?.abort();
    };
  }, []);

  const currentResultKey = `${contextKey}|${pinInput.trim()}`;
  const activeState: ServiceabilityState =
    result && result.key === currentResultKey ? result : { kind: "IDLE" };

  const handleCheck = React.useCallback(
    async (event?: React.FormEvent) => {
      event?.preventDefault();
      const cleaned = pinInput.replace(/\s+/g, "").trim();
      setPinInput(cleaned);
      const nextKey = `${contextKey}|${cleaned}`;

      if (!INDIAN_PIN_RE.test(cleaned)) {
        abortControllerRef.current?.abort();
        setResult({
          key: nextKey,
          kind: "INVALID_PIN",
          message: "Enter a valid 6-digit Indian PIN code (starting with 1–9).",
        });
        return;
      }

      abortControllerRef.current?.abort();
      const controller = new AbortController();
      abortControllerRef.current = controller;
      const seq = ++requestSeqRef.current;

      setResult({ key: nextKey, kind: "CHECKING", pin: cleaned });

      try {
        const response = await fetch(
          `/api/v1/storefront/serviceability?postalCode=${encodeURIComponent(cleaned)}`,
          {
            method: "GET",
            headers: { Accept: "application/json" },
            cache: "no-store",
            signal: controller.signal,
          },
        );
        if (seq !== requestSeqRef.current) {
          return;
        }

        const payload = (await response.json().catch(() => null)) as Record<string, unknown> | null;
        if (seq !== requestSeqRef.current) {
          return;
        }

        if (response.status === 422 || response.status === 400) {
          setResult({
            key: nextKey,
            kind: "INVALID_PIN",
            message: "Enter a valid 6-digit Indian PIN code.",
          });
          return;
        }
        if (response.status === 429) {
          setResult({
            key: nextKey,
            kind: "RATE_LIMITED",
            message: "Too many delivery checks. Please wait a moment and retry.",
          });
          return;
        }
        if (!response.ok || !payload || typeof payload.serviceable !== "boolean") {
          setResult({
            key: nextKey,
            kind: "UNAVAILABLE",
            message:
              "Delivery serviceability could not be checked right now. Please try again later.",
          });
          return;
        }

        if (payload.serviceable) {
          setResult({
            key: nextKey,
            kind: "SERVICEABLE",
            pin: cleaned,
            codAvailable: payload.codAvailable === true,
          });
        } else {
          setResult({
            key: nextKey,
            kind: "NOT_SERVICEABLE",
            pin: cleaned,
          });
        }
      } catch (err) {
        if ((err as { name?: string })?.name === "AbortError" || seq !== requestSeqRef.current) {
          return;
        }
        setResult({
          key: nextKey,
          kind: "UNAVAILABLE",
          message: "Delivery serviceability is temporarily unavailable. Please try again later.",
        });
      }
    },
    [pinInput, contextKey],
  );

  return (
    <section
      aria-label="Delivery serviceability check"
      data-slot="product-delivery-check"
      data-delivery-status={activeState.kind}
      className="space-y-3 border-t border-border pt-5"
    >
      <div className="flex items-center gap-2 text-sm font-semibold text-ink">
        <Truck className="h-4 w-4 text-ink-muted" aria-hidden="true" />
        <h2>Check delivery availability</h2>
      </div>

      <form
        onSubmit={handleCheck}
        noValidate
        className="flex flex-col gap-2 sm:flex-row sm:items-start"
      >
        <div className="min-w-0 flex-1 space-y-1.5">
          <label htmlFor={pinInputId} className="sr-only">
            Delivery PIN code
          </label>
          <Input
            id={pinInputId}
            type="text"
            inputMode="numeric"
            maxLength={12}
            autoComplete="postal-code"
            placeholder="Enter 6-digit PIN code"
            value={pinInput}
            invalid={activeState.kind === "INVALID_PIN"}
            aria-describedby={activeState.kind === "INVALID_PIN" ? pinErrorId : undefined}
            data-slot="delivery-pin-input"
            onChange={(event) => {
              const digitsOnly = event.target.value.replace(/\s+/g, "");
              setPinInput(digitsOnly);
            }}
            className="min-h-[44px]"
          />
          {activeState.kind === "INVALID_PIN" ? (
            <p id={pinErrorId} role="alert" className="text-xs font-medium text-danger">
              {activeState.message}
            </p>
          ) : null}
        </div>
        <Button
          type="submit"
          variant="outline"
          disabled={activeState.kind === "CHECKING"}
          data-slot="delivery-check-button"
          className="min-h-[44px] shrink-0"
        >
          {activeState.kind === "CHECKING" ? "Checking…" : "Check delivery"}
        </Button>
      </form>

      <div aria-live="polite" data-slot="delivery-serviceability-result">
        {activeState.kind === "SERVICEABLE" ? (
          <Alert tone="success" title={`Delivery available for ${activeState.pin}`}>
            {activeState.codAvailable
              ? "Merchant-configured zone supports delivery and Cash on Delivery."
              : "Merchant-configured zone supports prepaid delivery only."}
          </Alert>
        ) : null}

        {activeState.kind === "NOT_SERVICEABLE" ? (
          <Alert tone="warning" title={`Currently unavailable for ${activeState.pin}`}>
            This merchant does not currently configure delivery for that PIN code.
          </Alert>
        ) : null}

        {activeState.kind === "RATE_LIMITED" ? (
          <Alert tone="warning" title="Please wait">
            {activeState.message}
          </Alert>
        ) : null}

        {activeState.kind === "UNAVAILABLE" ? (
          <Alert tone="neutral" title="Serviceability unavailable">
            {activeState.message}
          </Alert>
        ) : null}
      </div>

      <p className="text-[11px] text-ink-subtle">
        Checks merchant-configured PIN zones. Courier availability and shipping charges are
        confirmed during checkout.
      </p>
    </section>
  );
}
