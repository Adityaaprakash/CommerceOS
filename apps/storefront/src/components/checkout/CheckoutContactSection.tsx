"use client";

import * as React from "react";
import Link from "next/link";
import { Badge, Field, Heading, Input, Text } from "@commerceos/ui";
import type { CheckoutContactFormValues } from "../../lib/checkout/checkout-contract";
import type {
  CheckoutFieldErrors,
  CheckoutFieldName,
} from "../../lib/checkout/checkout-validation";

export interface CheckoutContactSectionProps {
  readonly values: CheckoutContactFormValues;
  readonly errors: CheckoutFieldErrors;
  readonly isAuthenticated: boolean;
  readonly authenticatedEmailMasked?: string | null;
  readonly disabled?: boolean;
  readonly onChange: (field: keyof CheckoutContactFormValues, value: string) => void;
  readonly onBlurField?: (field: CheckoutFieldName) => void;
}

export function CheckoutContactSection({
  values,
  errors,
  isAuthenticated,
  authenticatedEmailMasked,
  disabled = false,
  onChange,
  onBlurField,
}: CheckoutContactSectionProps): React.JSX.Element {
  return (
    <section
      aria-labelledby="checkout-contact-heading"
      data-slot="checkout-contact-section"
      className="space-y-4 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
    >
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border pb-3">
        <div>
          <Heading as="h2" variant="section" id="checkout-contact-heading">
            1. Contact details
          </Heading>
          <Text variant="muted" className="text-xs">
            {isAuthenticated
              ? "Verified shopper session active. Order confirmation will use these contact details."
              : "Guest checkout — no account registration required."}
          </Text>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          {!isAuthenticated ? (
            <Link
              href="/auth/login?next=/checkout"
              prefetch={false}
              data-slot="checkout-signin-link"
              className="text-xs font-medium text-ink underline underline-offset-4 hover:opacity-80 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              Sign in for saved addresses
            </Link>
          ) : null}
          <Badge tone={isAuthenticated ? "success" : "neutral"}>
            {isAuthenticated
              ? authenticatedEmailMasked
                ? `Signed in (${authenticatedEmailMasked})`
                : "Signed in shopper"
              : "Guest checkout"}
          </Badge>
        </div>
      </div>

      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
        <Field
          label="Full name"
          required
          error={errors.recipientName}
          disabled={disabled}
          className="sm:col-span-2"
        >
          <Input
            name="recipientName"
            autoComplete="name"
            maxLength={120}
            value={values.recipientName}
            disabled={disabled}
            placeholder="Aarav Sharma"
            onChange={(e) => onChange("recipientName", e.target.value)}
            onBlur={() => onBlurField?.("recipientName")}
          />
        </Field>

        <Field
          label="Email address"
          required
          error={errors.email}
          description="Used for order updates and receipt details."
          disabled={disabled}
        >
          <Input
            name="email"
            type="email"
            inputMode="email"
            autoComplete="email"
            maxLength={320}
            value={values.email}
            disabled={disabled}
            placeholder="aarav@example.com"
            onChange={(e) => onChange("email", e.target.value)}
            onBlur={() => onBlurField?.("email")}
          />
        </Field>

        <Field
          label="Indian mobile number"
          required
          error={errors.phone}
          description="10-digit mobile number (with or without +91)."
          disabled={disabled}
        >
          <Input
            name="phone"
            type="tel"
            inputMode="tel"
            autoComplete="tel"
            maxLength={24}
            value={values.phone}
            disabled={disabled}
            placeholder="9876543210"
            onChange={(e) => onChange("phone", e.target.value)}
            onBlur={() => onBlurField?.("phone")}
          />
        </Field>
      </div>
    </section>
  );
}
