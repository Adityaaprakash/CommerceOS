"use client";

import * as React from "react";
import type {
  ShopperOrderDetailResponse,
  ShopperOrderPaymentSummaryResponse,
  ShopperShipmentResponse,
} from "@commerceos/api-client";
import { Alert, Button, Field, Heading, Input, Text } from "@commerceos/ui";
import { StorefrontApiError } from "../../lib/api/errors";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import {
  createBrowserOrdersClient,
  type BrowserOrdersClient,
} from "../../lib/orders/orders-client";
import { OrderDetailView } from "./OrderDetailView";

export interface GuestOrderTrackViewProps {
  readonly brandName: string;
  readonly clientFactory?: () => BrowserOrdersClient;
}

export function GuestOrderTrackView({
  brandName,
  clientFactory,
}: GuestOrderTrackViewProps): React.JSX.Element {
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserOrdersClient()),
    [clientFactory],
  );
  const [step, setStep] = React.useState<"REQUEST" | "VERIFY" | "VERIFIED">("REQUEST");
  const [orderNumber, setOrderNumber] = React.useState("");
  const [email, setEmail] = React.useState("");
  const [code, setCode] = React.useState("");
  const [notice, setNotice] = React.useState<string | null>(null);
  const [errorMsg, setErrorMsg] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [trackedOrder, setTrackedOrder] = React.useState<ShopperOrderDetailResponse | null>(null);
  const [shipments, setShipments] = React.useState<readonly ShopperShipmentResponse[]>([]);
  const [paymentSummary, setPaymentSummary] =
    React.useState<ShopperOrderPaymentSummaryResponse | null>(null);

  async function handleRequestChallenge(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) {
      return;
    }
    const cleanNumber = orderNumber.trim();
    const cleanEmail = email.trim().toLowerCase();
    if (!cleanNumber || !/^[A-Za-z0-9-]+$/.test(cleanNumber)) {
      setErrorMsg("Enter a valid order number (letters, numbers, and hyphens only).");
      return;
    }
    if (!cleanEmail || !cleanEmail.includes("@")) {
      setErrorMsg("Enter the email address used when placing the order.");
      return;
    }

    setBusy(true);
    setErrorMsg(null);
    setNotice(null);
    try {
      const csrf = await client.getCsrfToken();
      const res = await client.requestTrackingChallenge(
        { orderNumber: cleanNumber, email: cleanEmail },
        requireCsrfToken(csrf.csrfToken),
      );
      setNotice(
        res.message ??
          "If a matching guest order exists, a 6-digit verification code has been sent to that email address.",
      );
      setStep("VERIFY");
    } catch (err) {
      setErrorMsg(
        err instanceof StorefrontApiError && err.status === 429
          ? "Too many tracking requests right now. Please wait before trying again."
          : err instanceof StorefrontApiError
            ? err.detail
            : "Could not send verification code right now.",
      );
    } finally {
      setBusy(false);
    }
  }

  async function handleVerify(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) {
      return;
    }
    const cleanCode = code.trim();
    if (!/^[0-9]{6}$/.test(cleanCode)) {
      setErrorMsg("Enter the 6-digit numeric verification code.");
      return;
    }

    setBusy(true);
    setErrorMsg(null);
    try {
      const csrf = await client.getCsrfToken();
      const order = await client.verifyTrackingChallenge(
        {
          orderNumber: orderNumber.trim(),
          email: email.trim().toLowerCase(),
          code: cleanCode,
        },
        requireCsrfToken(csrf.csrfToken),
      );
      setCode("");
      const orderId = order.orderId;
      let loadedShipments: readonly ShopperShipmentResponse[] = [];
      let loadedPayments: ShopperOrderPaymentSummaryResponse | null = null;
      if (orderId) {
        const [shipRes, payRes] = await Promise.allSettled([
          client.listTrackedGuestShipments(orderId),
          client.getTrackedGuestPayments(orderId),
        ]);
        if (shipRes.status === "fulfilled") {
          loadedShipments = shipRes.value;
        }
        if (payRes.status === "fulfilled") {
          loadedPayments = payRes.value;
        }
      }
      setTrackedOrder(order);
      setShipments(loadedShipments);
      setPaymentSummary(loadedPayments);
      setStep("VERIFIED");
    } catch (err) {
      setErrorMsg(
        err instanceof StorefrontApiError && err.status === 429
          ? "Too many verification attempts. Please wait before trying again."
          : err instanceof StorefrontApiError
            ? err.detail
            : "Verification code is invalid or expired.",
      );
    } finally {
      setBusy(false);
    }
  }

  if (step === "VERIFIED" && trackedOrder) {
    return (
      <div className="space-y-4" data-slot="guest-tracking-verified">
        <Alert tone="success" title="Guest order verified">
          Showing verified order and shipment status for this session. This access expires
          automatically after 30 minutes.
        </Alert>
        <OrderDetailView
          order={trackedOrder}
          shipments={shipments}
          paymentSummary={paymentSummary}
          showFinancialDocuments={false}
          backHref=""
          backLabel=""
          clientFactory={clientFactory}
        />
        <div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => {
              setTrackedOrder(null);
              setShipments([]);
              setPaymentSummary(null);
              setCode("");
              setNotice(null);
              setErrorMsg(null);
              setStep("REQUEST");
            }}
          >
            Track another order
          </Button>
        </div>
      </div>
    );
  }

  return (
    <div
      className="mx-auto max-w-lg space-y-5 rounded-[8px] border border-border bg-surface p-6 sm:p-8"
      data-slot="guest-tracking-card"
    >
      <div className="space-y-1">
        <Text variant="caption" className="uppercase tracking-wider text-ink-muted">
          {brandName}
        </Text>
        <Heading as="h1" variant="page">
          Track a guest order
        </Heading>
        <Text variant="muted" className="text-sm">
          Verify your order number and checkout email with a one-time 6-digit code to view status
          and shipments. Have an account? Sign in to view all orders and GST invoices.
        </Text>
      </div>

      {errorMsg ? (
        <Alert tone="danger" title="Tracking verification error" data-slot="track-error-alert">
          {errorMsg}
        </Alert>
      ) : null}
      {notice ? (
        <Alert tone="info" title="Check your email" data-slot="track-notice-alert">
          {notice}
        </Alert>
      ) : null}

      {step === "REQUEST" ? (
        <form onSubmit={handleRequestChallenge} noValidate className="space-y-4">
          <Field label="Order number" required disabled={busy}>
            <Input
              name="orderNumber"
              autoComplete="off"
              maxLength={40}
              placeholder="e.g. KR-2026-00001"
              value={orderNumber}
              disabled={busy}
              onChange={(e) => setOrderNumber(e.target.value)}
            />
          </Field>
          <Field label="Checkout email address" required disabled={busy}>
            <Input
              name="email"
              type="email"
              inputMode="email"
              autoComplete="email"
              maxLength={320}
              value={email}
              disabled={busy}
              onChange={(e) => setEmail(e.target.value)}
            />
          </Field>
          <Button
            type="submit"
            variant="primary"
            className="w-full"
            loading={busy}
            loadingText="Sending code"
            data-slot="track-request-btn"
          >
            Send verification code
          </Button>
        </form>
      ) : (
        <form onSubmit={handleVerify} noValidate className="space-y-4">
          <Text variant="muted" className="text-xs">
            Order <span className="font-medium text-ink">{orderNumber.trim()}</span> ·{" "}
            <span className="font-medium text-ink">{email.trim().toLowerCase()}</span>
          </Text>
          <Field
            label="6-digit verification code"
            required
            description="Paste or enter the code from your verification email."
            disabled={busy}
          >
            <Input
              name="code"
              type="text"
              inputMode="numeric"
              autoComplete="one-time-code"
              maxLength={6}
              placeholder="000000"
              value={code}
              disabled={busy}
              onChange={(e) => setCode(e.target.value.replace(/[^0-9]/g, ""))}
            />
          </Field>
          <div className="flex flex-wrap gap-2">
            <Button
              type="submit"
              variant="primary"
              className="flex-1"
              loading={busy}
              loadingText="Verifying"
              data-slot="track-verify-btn"
            >
              Verify &amp; view order
            </Button>
            <Button
              type="button"
              variant="outline"
              disabled={busy}
              onClick={() => {
                setCode("");
                setErrorMsg(null);
                setStep("REQUEST");
              }}
            >
              Back
            </Button>
          </div>
        </form>
      )}
    </div>
  );
}
