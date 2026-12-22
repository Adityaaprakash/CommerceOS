"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import type { CustomerAddressResponse } from "@commerceos/api-client";
import { Alert, Button, Checkbox, Field, Input, Select, Text } from "@commerceos/ui";
import {
  createBrowserAccountClient,
  type BrowserAccountClient,
} from "../../lib/account/account-client";
import {
  EMPTY_ACCOUNT_ADDRESS_VALUES,
  classifyAccountError,
  toAccountAddressFormValues,
  validateAccountAddressForm,
  type AccountAddressFormValues,
} from "../../lib/account/account-validation";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { INDIA_STATE_OPTIONS } from "../../lib/checkout/checkout-contract";
import type { CheckoutFieldErrors } from "../../lib/checkout/checkout-validation";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export interface AccountAddressFormProps {
  readonly mode: "create" | "edit";
  readonly initialAddress?: CustomerAddressResponse;
  readonly clientFactory?: () => BrowserAccountClient;
}

export function AccountAddressForm({
  mode,
  initialAddress,
  clientFactory,
}: AccountAddressFormProps): React.JSX.Element {
  const router = useRouter();
  const { setSession } = useShopperSession();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserAccountClient()),
    [clientFactory],
  );

  const [currentAddress, setCurrentAddress] = React.useState<CustomerAddressResponse | undefined>(
    initialAddress,
  );
  const [values, setValues] = React.useState<AccountAddressFormValues>(() =>
    initialAddress ? toAccountAddressFormValues(initialAddress) : EMPTY_ACCOUNT_ADDRESS_VALUES,
  );
  const [errors, setErrors] = React.useState<CheckoutFieldErrors>({});
  const [banner, setBanner] = React.useState<{
    readonly tone: "warning" | "danger" | "success";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);
  const [saving, setSaving] = React.useState(false);
  const [reloading, setReloading] = React.useState(false);
  const inFlightRef = React.useRef(false);

  async function handleReloadLatest() {
    if (!currentAddress?.id || reloading) {
      return;
    }
    setReloading(true);
    setBanner(null);
    try {
      const latest = await client.getAddress(currentAddress.id);
      setCurrentAddress(latest);
      setValues(toAccountAddressFormValues(latest));
      setErrors({});
      setBanner({
        tone: "success",
        title: "Address reloaded",
        message: "Loaded the latest saved version of this address.",
      });
    } catch (error) {
      const classified = classifyAccountError(error);
      setBanner({
        tone: "danger",
        title: "Could not reload address",
        message: classified.message,
      });
    } finally {
      setReloading(false);
    }
  }

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }

    const validation = validateAccountAddressForm(values, currentAddress);
    if (!validation.valid || !validation.createPayload || !validation.updatePayload) {
      setErrors(validation.errors);
      setBanner({
        tone: "danger",
        title: "Review address details",
        message: "Please fix the highlighted fields before saving.",
      });
      return;
    }

    inFlightRef.current = true;
    setSaving(true);
    setErrors({});
    setBanner(null);

    try {
      const csrf = await client.getCsrfToken();
      const token = requireCsrfToken(csrf.csrfToken);
      if (mode === "edit" && currentAddress?.id) {
        await client.updateAddress(
          currentAddress.id,
          validation.updatePayload,
          typeof currentAddress.version === "number" ? currentAddress.version : 1,
          token,
        );
      } else {
        await client.createAddress(validation.createPayload, token);
      }
      router.push("/account/addresses");
      router.refresh();
    } catch (error) {
      const classified = classifyAccountError(error);
      if (classified.kind === "SESSION_EXPIRED") {
        setSession({ status: "SESSION_EXPIRED" });
        const nextPath =
          mode === "edit" && currentAddress?.id
            ? `/account/addresses/${currentAddress.id}/edit`
            : "/account/addresses/new";
        router.push(`/auth/login?next=${encodeURIComponent(nextPath)}&reason=expired`);
        return;
      }
      setErrors(classified.fieldErrors);
      setBanner({
        tone: classified.kind === "VERSION_CONFLICT" ? "warning" : "danger",
        title: classified.kind === "VERSION_CONFLICT" ? "Address updated elsewhere" : "Save failed",
        message: classified.message,
        showReload: mode === "edit" && classified.kind === "VERSION_CONFLICT",
      });
    } finally {
      inFlightRef.current = false;
      setSaving(false);
    }
  }

  function updateField<K extends keyof AccountAddressFormValues>(
    field: K,
    value: AccountAddressFormValues[K],
  ) {
    setValues((prev) => ({ ...prev, [field]: value }));
    if (field in errors) {
      setErrors((prev) => ({ ...prev, [field]: undefined }));
    }
  }

  return (
    <form
      onSubmit={handleSubmit}
      noValidate
      data-slot="account-address-form"
      className="space-y-5 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
    >
      <Text variant="muted" className="text-xs">
        Saving an address validates Indian address formatting only. Actual courier serviceability
        and COD eligibility are verified live during checkout.
      </Text>

      {banner ? (
        <Alert
          tone={banner.tone}
          title={banner.title}
          data-slot="account-address-form-feedback"
          action={
            banner.showReload ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                loading={reloading}
                loadingText="Reloading"
                onClick={handleReloadLatest}
              >
                Reload latest
              </Button>
            ) : undefined
          }
        >
          {banner.message}
        </Alert>
      ) : null}

      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
        <Field label="Recipient name" required error={errors.recipientName} disabled={saving}>
          <Input
            name="recipientName"
            autoComplete="name"
            maxLength={120}
            value={values.recipientName}
            disabled={saving}
            onChange={(e) => updateField("recipientName", e.target.value)}
          />
        </Field>

        <Field label="Mobile number" required error={errors.phone} disabled={saving}>
          <Input
            name="phone"
            type="tel"
            inputMode="tel"
            autoComplete="tel-national"
            maxLength={24}
            placeholder="9876543210"
            value={values.phone}
            disabled={saving}
            onChange={(e) => updateField("phone", e.target.value)}
          />
        </Field>

        <Field
          label="Address line 1"
          required
          error={errors.line1}
          disabled={saving}
          className="sm:col-span-2"
        >
          <Input
            name="line1"
            autoComplete="address-line1"
            maxLength={200}
            value={values.line1}
            disabled={saving}
            placeholder="Flat 402, Indiranagar Residency, 100 Feet Road"
            onChange={(e) => updateField("line1", e.target.value)}
          />
        </Field>

        <Field
          label="Address line 2 (optional)"
          error={errors.line2}
          disabled={saving}
          className="sm:col-span-2"
        >
          <Input
            name="line2"
            autoComplete="address-line2"
            maxLength={200}
            value={values.line2}
            disabled={saving}
            placeholder="Landmark, floor, or building wing"
            onChange={(e) => updateField("line2", e.target.value)}
          />
        </Field>

        <Field label="City" required error={errors.city} disabled={saving}>
          <Input
            name="city"
            autoComplete="address-level2"
            maxLength={80}
            value={values.city}
            disabled={saving}
            onChange={(e) => updateField("city", e.target.value)}
          />
        </Field>

        <Field label="State / UT" required error={errors.stateCode} disabled={saving}>
          <Select
            name="stateCode"
            autoComplete="address-level1"
            value={values.stateCode}
            disabled={saving}
            onChange={(e) => updateField("stateCode", e.target.value)}
          >
            <option value="">Select state or UT</option>
            {INDIA_STATE_OPTIONS.map((state) => (
              <option key={state.code} value={state.code}>
                {state.label}
              </option>
            ))}
          </Select>
        </Field>

        <Field label="6-digit PIN code" required error={errors.postalCode} disabled={saving}>
          <Input
            name="postalCode"
            type="text"
            inputMode="numeric"
            autoComplete="postal-code"
            maxLength={6}
            placeholder="560001"
            value={values.postalCode}
            disabled={saving}
            onChange={(e) => updateField("postalCode", e.target.value)}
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

      <Checkbox
        name="defaultFlag"
        checked={values.defaultFlag}
        disabled={saving}
        onChange={(e) => updateField("defaultFlag", e.target.checked)}
        label="Set as default delivery address"
        description="Pre-selected automatically whenever you open checkout."
      />

      <div className="flex flex-wrap items-center gap-3 pt-2">
        <Button
          type="submit"
          variant="primary"
          loading={saving}
          loadingText="Saving"
          data-slot="account-address-save"
        >
          {mode === "edit" ? "Save address" : "Add address"}
        </Button>
        <Button asChild variant="outline">
          <Link href="/account/addresses" prefetch={false}>
            Cancel
          </Link>
        </Button>
      </div>
    </form>
  );
}
