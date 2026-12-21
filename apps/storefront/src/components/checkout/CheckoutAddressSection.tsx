"use client";

import * as React from "react";
import type { CustomerAddressResponse } from "@commerceos/api-client";
import { Field, Heading, Input, Radio, RadioGroup, Select, Text } from "@commerceos/ui";
import {
  INDIA_STATE_OPTIONS,
  type CheckoutAddressFormValues,
} from "../../lib/checkout/checkout-contract";
import type {
  CheckoutFieldErrors,
  CheckoutFieldName,
} from "../../lib/checkout/checkout-validation";

export interface CheckoutAddressSectionProps {
  readonly isAuthenticated: boolean;
  readonly savedAddresses: readonly CustomerAddressResponse[];
  readonly selectedAddressId: string | null;
  readonly useNewAddressForm: boolean;
  readonly values: CheckoutAddressFormValues;
  readonly errors: CheckoutFieldErrors;
  readonly disabled?: boolean;
  readonly onSelectSavedAddress: (addressId: string | null) => void;
  readonly onChange: (field: keyof CheckoutAddressFormValues, value: string) => void;
  readonly onBlurField?: (field: CheckoutFieldName) => void;
}

export function CheckoutAddressSection({
  isAuthenticated,
  savedAddresses,
  selectedAddressId,
  useNewAddressForm,
  values,
  errors,
  disabled = false,
  onSelectSavedAddress,
  onChange,
  onBlurField,
}: CheckoutAddressSectionProps): React.JSX.Element {
  return (
    <section
      aria-labelledby="checkout-address-heading"
      data-slot="checkout-address-section"
      className="space-y-4 rounded-[8px] border border-border bg-surface p-4 sm:p-6"
    >
      <div className="border-b border-border pb-3">
        <Heading as="h2" variant="section" id="checkout-address-heading">
          2. Delivery address
        </Heading>
        <Text variant="muted" className="text-xs">
          India delivery addresses (IN). PIN code determines merchant serviceability and GST place
          of supply.
        </Text>
      </div>

      {isAuthenticated && savedAddresses.length > 0 ? (
        <RadioGroup
          legend="Saved account addresses"
          error={errors.addressId}
          required
          className="space-y-2"
        >
          {savedAddresses.map((addr) => {
            const addrId = addr.id ?? "";
            const checked = !useNewAddressForm && selectedAddressId === addrId;
            return (
              <Radio
                key={addrId}
                name="savedAddressSelection"
                value={addrId}
                checked={checked}
                disabled={disabled}
                onChange={() => onSelectSavedAddress(addrId)}
                label={`${addr.recipientName ?? "Recipient"} — ${addr.postalCode ?? ""}${addr.defaultFlag ? " (Default)" : ""}`}
                description={[addr.line1, addr.line2, addr.city, addr.stateCode, addr.phone]
                  .filter(Boolean)
                  .join(", ")}
              />
            );
          })}
          <Radio
            name="savedAddressSelection"
            value="__new__"
            checked={useNewAddressForm}
            disabled={disabled}
            onChange={() => onSelectSavedAddress(null)}
            label="Deliver to a different address"
            description="Saves this delivery address to your shopper account when calculating the quote."
          />
        </RadioGroup>
      ) : null}

      {!isAuthenticated || useNewAddressForm || savedAddresses.length === 0 ? (
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <Field
            label="Address line 1"
            required
            error={errors.line1}
            disabled={disabled}
            className="sm:col-span-2"
          >
            <Input
              name="line1"
              autoComplete="address-line1"
              maxLength={200}
              value={values.line1}
              disabled={disabled}
              placeholder="Flat 402, Indiranagar Residency, 100 Feet Road"
              onChange={(e) => onChange("line1", e.target.value)}
              onBlur={() => onBlurField?.("line1")}
            />
          </Field>

          <Field
            label="Address line 2 (optional)"
            error={errors.line2}
            disabled={disabled}
            className="sm:col-span-2"
          >
            <Input
              name="line2"
              autoComplete="address-line2"
              maxLength={200}
              value={values.line2}
              disabled={disabled}
              placeholder="Landmark, floor, or building wing"
              onChange={(e) => onChange("line2", e.target.value)}
              onBlur={() => onBlurField?.("line2")}
            />
          </Field>

          <Field label="City" required error={errors.city} disabled={disabled}>
            <Input
              name="city"
              autoComplete="address-level2"
              maxLength={80}
              value={values.city}
              disabled={disabled}
              placeholder="Bengaluru"
              onChange={(e) => onChange("city", e.target.value)}
              onBlur={() => onBlurField?.("city")}
            />
          </Field>

          <Field label="State / UT" required error={errors.stateCode} disabled={disabled}>
            <Select
              name="stateCode"
              autoComplete="address-level1"
              value={values.stateCode}
              disabled={disabled}
              onChange={(e) => onChange("stateCode", e.target.value)}
              onBlur={() => onBlurField?.("stateCode")}
            >
              <option value="">Select state or UT</option>
              {INDIA_STATE_OPTIONS.map((state) => (
                <option key={state.code} value={state.code}>
                  {state.label}
                </option>
              ))}
            </Select>
          </Field>

          <Field
            label="6-digit PIN code"
            required
            error={errors.postalCode}
            description="Checked directly against merchant delivery zones."
            disabled={disabled}
          >
            <Input
              name="postalCode"
              type="text"
              inputMode="numeric"
              autoComplete="postal-code"
              maxLength={6}
              value={values.postalCode}
              disabled={disabled}
              placeholder="560001"
              onChange={(e) => onChange("postalCode", e.target.value)}
              onBlur={() => onBlurField?.("postalCode")}
            />
          </Field>

          <Field label="Country / Region" disabled>
            <Input
              name="country"
              value="India (IN)"
              readOnly
              disabled
              aria-label="Country India (IN)"
            />
          </Field>
        </div>
      ) : null}
    </section>
  );
}
