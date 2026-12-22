import Link from "next/link";
import type { CustomerAddressResponse, CustomerProfileResponse } from "@commerceos/api-client";
import { Badge, Button, Heading, Stack, Text } from "@commerceos/ui";

export interface AccountDashboardViewProps {
  readonly profile: CustomerProfileResponse;
  readonly addresses: readonly CustomerAddressResponse[];
}

export function AccountDashboardView({
  profile,
  addresses,
}: AccountDashboardViewProps): React.JSX.Element {
  const defaultAddress = addresses.find((a) => a.defaultFlag) ?? addresses[0] ?? null;

  return (
    <div className="space-y-6" data-slot="account-dashboard">
      <div className="rounded-[8px] border border-border bg-surface p-5 sm:p-6">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="space-y-1">
            <Heading as="h2" variant="section">
              Welcome back, {profile.displayName || "Customer"}
            </Heading>
            <Text variant="muted" className="break-all text-sm">
              {profile.normalizedEmail}
            </Text>
          </div>
          {profile.emailVerified ? (
            <Badge tone="success">Verified email</Badge>
          ) : (
            <Badge tone="warning">Verification pending</Badge>
          )}
        </div>
      </div>

      <div className="grid grid-cols-1 gap-6 md:grid-cols-2">
        <section
          aria-labelledby="account-profile-summary-heading"
          className="flex flex-col justify-between gap-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
        >
          <Stack gap="sm">
            <Heading as="h2" variant="section" id="account-profile-summary-heading">
              Profile details
            </Heading>
            <dl className="space-y-2 text-sm">
              <div className="flex justify-between gap-3">
                <dt className="text-ink-muted">Name</dt>
                <dd className="min-w-0 break-words text-right font-medium text-ink">
                  {profile.displayName || "—"}
                </dd>
              </div>
              <div className="flex justify-between gap-3">
                <dt className="text-ink-muted">Mobile</dt>
                <dd className="text-right font-medium text-ink">{profile.phone || "Not added"}</dd>
              </div>
              <div className="flex justify-between gap-3">
                <dt className="text-ink-muted">Updates &amp; offers</dt>
                <dd className="text-right font-medium text-ink">
                  {profile.marketingConsent ? "Subscribed" : "Unsubscribed"}
                </dd>
              </div>
            </dl>
          </Stack>
          <div>
            <Button asChild variant="outline" size="sm">
              <Link href="/account/profile" prefetch={false}>
                Edit profile
              </Link>
            </Button>
          </div>
        </section>

        <section
          aria-labelledby="account-address-summary-heading"
          className="flex flex-col justify-between gap-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6"
        >
          <Stack gap="sm">
            <div className="flex items-center justify-between gap-2">
              <Heading as="h2" variant="section" id="account-address-summary-heading">
                Default delivery address
              </Heading>
              <Badge tone="neutral">{addresses.length} saved</Badge>
            </div>
            {defaultAddress ? (
              <address className="not-italic text-sm leading-relaxed text-ink-muted">
                <p className="font-medium text-ink">{defaultAddress.recipientName}</p>
                <p>{defaultAddress.line1}</p>
                {defaultAddress.line2 ? <p>{defaultAddress.line2}</p> : null}
                <p>
                  {defaultAddress.city}, {defaultAddress.stateCode} {defaultAddress.postalCode}
                </p>
                <p className="mt-1">Mobile: {defaultAddress.phone}</p>
              </address>
            ) : (
              <Text variant="muted" className="text-sm">
                No saved delivery addresses yet. Add one to speed up checkout.
              </Text>
            )}
          </Stack>
          <div className="flex flex-wrap gap-2">
            <Button asChild variant="outline" size="sm">
              <Link href="/account/addresses" prefetch={false}>
                Manage addresses
              </Link>
            </Button>
            {addresses.length === 0 ? (
              <Button asChild variant="primary" size="sm">
                <Link href="/account/addresses/new" prefetch={false}>
                  Add address
                </Link>
              </Button>
            ) : null}
          </div>
        </section>

        <section
          aria-labelledby="account-orders-summary-heading"
          className="flex flex-col justify-between gap-4 rounded-[8px] border border-border bg-surface p-5 sm:p-6 md:col-span-2"
        >
          <Stack gap="sm">
            <Heading as="h2" variant="section" id="account-orders-summary-heading">
              Orders &amp; tracking
            </Heading>
            <Text variant="muted" className="max-w-prose text-sm">
              Review past purchases, check shipment status and split deliveries, and download
              private GST invoices.
            </Text>
          </Stack>
          <div className="flex flex-wrap gap-2">
            <Button asChild variant="outline" size="sm">
              <Link href="/account/orders" prefetch={false}>
                View orders
              </Link>
            </Button>
            <Button asChild variant="outline" size="sm">
              <Link href="/account/returns" prefetch={false}>
                Returns &amp; exchanges
              </Link>
            </Button>
            <Button asChild variant="outline" size="sm">
              <Link href="/account/privacy" prefetch={false}>
                Privacy &amp; data
              </Link>
            </Button>
            <Button asChild variant="ghost" size="sm">
              <Link href="/track" prefetch={false}>
                Track a guest order
              </Link>
            </Button>
          </div>
        </section>
      </div>
    </div>
  );
}
