"use client";

import * as React from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import type { CustomerProfileResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Checkbox, Field, Input, Text } from "@commerceos/ui";
import {
  createBrowserAccountClient,
  type BrowserAccountClient,
} from "../../lib/account/account-client";
import {
  classifyAccountError,
  toProfileFormValues,
  validateProfileForm,
  type ProfileFieldErrors,
  type ProfileFormValues,
} from "../../lib/account/account-validation";
import { requireCsrfToken } from "../../lib/auth/auth-validation";
import { useShopperSession } from "../auth/ShopperSessionProvider";

export interface ProfileFormProps {
  readonly initialProfile: CustomerProfileResponse;
  readonly clientFactory?: () => BrowserAccountClient;
}

export function ProfileForm({
  initialProfile,
  clientFactory,
}: ProfileFormProps): React.JSX.Element {
  const router = useRouter();
  const { session, setSession } = useShopperSession();
  const client = React.useMemo(
    () => (clientFactory ? clientFactory() : createBrowserAccountClient()),
    [clientFactory],
  );

  const [profile, setProfile] = React.useState<CustomerProfileResponse>(initialProfile);
  const [values, setValues] = React.useState<ProfileFormValues>(() =>
    toProfileFormValues(initialProfile),
  );
  const [fieldErrors, setFieldErrors] = React.useState<ProfileFieldErrors>({});
  const [banner, setBanner] = React.useState<{
    readonly tone: "success" | "warning" | "danger";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);
  const [saving, setSaving] = React.useState(false);
  const [reloading, setReloading] = React.useState(false);
  const inFlightRef = React.useRef(false);

  const isDirty =
    values.displayName !== (profile.displayName ?? "") ||
    values.phone !== (profile.phone ?? "") ||
    values.marketingConsent !== Boolean(profile.marketingConsent);

  async function handleReloadLatest() {
    if (reloading) {
      return;
    }
    setReloading(true);
    setBanner(null);
    try {
      const latest = await client.getProfile();
      setProfile(latest);
      setValues(toProfileFormValues(latest));
      setFieldErrors({});
      setBanner({
        tone: "success",
        title: "Profile reloaded",
        message: "Latest account details have been loaded.",
      });
    } catch (error) {
      const classified = classifyAccountError(error);
      setBanner({ tone: "danger", title: "Could not reload profile", message: classified.message });
    } finally {
      setReloading(false);
    }
  }

  async function handleSubmit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (inFlightRef.current) {
      return;
    }

    const validation = validateProfileForm(values, profile);
    if (!validation.valid || !validation.payload) {
      setFieldErrors(validation.errors);
      setBanner({
        tone: "danger",
        title: "Review profile details",
        message: "Please fix the highlighted fields before saving.",
      });
      return;
    }

    const currentVersion = typeof profile.version === "number" ? profile.version : 1;
    inFlightRef.current = true;
    setSaving(true);
    setFieldErrors({});
    setBanner(null);

    try {
      const csrf = await client.getCsrfToken();
      const updated = await client.updateProfile(
        validation.payload,
        currentVersion,
        requireCsrfToken(csrf.csrfToken),
      );
      setProfile(updated);
      setValues(toProfileFormValues(updated));
      if (session.status === "AUTHENTICATED" && updated.displayName) {
        setSession({
          status: "AUTHENTICATED",
          shopper: {
            ...session.shopper,
            displayName: updated.displayName,
            emailVerified: Boolean(updated.emailVerified),
          },
        });
      }
      setBanner({
        tone: "success",
        title: "Profile saved",
        message: "Your profile preferences have been updated.",
      });
      router.refresh();
    } catch (error) {
      const classified = classifyAccountError(error);
      if (classified.kind === "SESSION_EXPIRED") {
        setSession({ status: "SESSION_EXPIRED" });
        router.push("/auth/login?next=%2Faccount%2Fprofile&reason=expired");
        return;
      }
      setFieldErrors({
        displayName: classified.fieldErrors.displayName,
        phone: classified.fieldErrors.phone,
      });
      setBanner({
        tone: classified.kind === "VERSION_CONFLICT" ? "warning" : "danger",
        title:
          classified.kind === "VERSION_CONFLICT" ? "Profile updated elsewhere" : "Update failed",
        message: classified.message,
        showReload: classified.kind === "VERSION_CONFLICT",
      });
    } finally {
      inFlightRef.current = false;
      setSaving(false);
    }
  }

  return (
    <form
      onSubmit={handleSubmit}
      noValidate
      data-slot="account-profile-form"
      className="space-y-6 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
    >
      {banner ? (
        <Alert
          tone={banner.tone}
          title={banner.title}
          data-slot="account-profile-feedback"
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

      <div className="space-y-2 border-b border-border pb-4">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <Text variant="caption" className="text-ink-muted">
            Sign-in email (immutable)
          </Text>
          {profile.emailVerified ? (
            <Badge tone="success">Verified</Badge>
          ) : (
            <Badge tone="warning">Pending verification</Badge>
          )}
        </div>
        <Input
          name="email"
          type="email"
          value={profile.normalizedEmail ?? ""}
          readOnly
          disabled
          aria-label="Sign-in email address"
        />
        <Text variant="muted" className="text-xs">
          Email addresses cannot be changed here. Need to change your password?{" "}
          <Link
            href="/auth/forgot-password"
            prefetch={false}
            className="font-medium text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            Request a password reset link
          </Link>
          .
        </Text>
      </div>

      <Field label="Display name" required error={fieldErrors.displayName} disabled={saving}>
        <Input
          name="displayName"
          type="text"
          autoComplete="name"
          maxLength={120}
          value={values.displayName}
          disabled={saving}
          onChange={(e) => {
            setValues((prev) => ({ ...prev, displayName: e.target.value }));
            if (fieldErrors.displayName) {
              setFieldErrors((prev) => ({ ...prev, displayName: undefined }));
            }
          }}
        />
      </Field>

      <Field
        label="Mobile number (optional)"
        error={fieldErrors.phone}
        description="10-digit Indian mobile number starting with 6–9. Leave blank to remove."
        disabled={saving}
      >
        <Input
          name="phone"
          type="tel"
          inputMode="tel"
          autoComplete="tel-national"
          maxLength={24}
          value={values.phone}
          disabled={saving}
          placeholder="9876543210"
          onChange={(e) => {
            setValues((prev) => ({ ...prev, phone: e.target.value }));
            if (fieldErrors.phone) {
              setFieldErrors((prev) => ({ ...prev, phone: undefined }));
            }
          }}
        />
      </Field>

      <Checkbox
        name="marketingConsent"
        checked={values.marketingConsent}
        disabled={saving}
        onChange={(e) => setValues((prev) => ({ ...prev, marketingConsent: e.target.checked }))}
        label="Receive product updates and promotional offers"
        description="Transactional order, shipping, and security emails are always sent regardless of this preference."
      />

      <div className="flex flex-wrap items-center gap-3 pt-2">
        <Button
          type="submit"
          variant="primary"
          loading={saving}
          loadingText="Saving"
          disabled={!isDirty || saving}
          data-slot="account-profile-save"
        >
          Save changes
        </Button>
        {isDirty ? (
          <Button
            type="button"
            variant="ghost"
            disabled={saving}
            onClick={() => {
              setValues(toProfileFormValues(profile));
              setFieldErrors({});
              setBanner(null);
            }}
          >
            Discard changes
          </Button>
        ) : null}
      </div>
    </form>
  );
}
