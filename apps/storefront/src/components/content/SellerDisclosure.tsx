import { Heading, Stack, Text, TextLink } from "@commerceos/ui";
import type { MerchantDisclosureModel } from "../../lib/storefront/page-presentation";
import { sanitizeRichTextHref } from "../../lib/storefront/rich-text";

export interface SellerDisclosureProps {
  readonly disclosures: MerchantDisclosureModel;
}

export function SellerDisclosure({ disclosures }: SellerDisclosureProps) {
  const emailHref = disclosures.supportEmail
    ? sanitizeRichTextHref(`mailto:${disclosures.supportEmail}`)
    : null;
  const phoneHref = disclosures.supportPhone
    ? sanitizeRichTextHref(`tel:${disclosures.supportPhone}`)
    : null;

  return (
    <section
      aria-labelledby="seller-disclosure-heading"
      data-slot="seller-disclosure"
      className="rounded-[8px] border border-border bg-surface p-6"
    >
      <Stack gap="md">
        <Stack gap="xs">
          <Text variant="caption" className="text-accent-ink">
            Seller Disclosure
          </Text>
          <Heading id="seller-disclosure-heading" as="h2" variant="section">
            Merchant &amp; Support Details
          </Heading>
          <Text variant="muted" className="text-sm">
            Seller identity and customer support information published by this storefront.
          </Text>
        </Stack>

        <dl className="grid grid-cols-1 gap-4 text-sm sm:grid-cols-2">
          <div className="min-w-0 space-y-1">
            <dt className="text-xs font-medium uppercase tracking-wide text-ink-subtle">
              Storefront Brand
            </dt>
            <dd className="break-words font-medium text-ink">{disclosures.displayName}</dd>
          </div>

          <div className="min-w-0 space-y-1">
            <dt className="text-xs font-medium uppercase tracking-wide text-ink-subtle">
              Registered / Legal Name
            </dt>
            <dd className="break-words text-ink">
              {disclosures.legalName ?? (
                <span className="text-ink-muted">Not configured by merchant</span>
              )}
            </dd>
          </div>

          <div className="min-w-0 space-y-1">
            <dt className="text-xs font-medium uppercase tracking-wide text-ink-subtle">
              Support Email
            </dt>
            <dd className="break-all text-ink">
              {emailHref && disclosures.supportEmail ? (
                <TextLink
                  href={emailHref.href}
                  variant="inline"
                  className="underline underline-offset-4"
                >
                  {disclosures.supportEmail}
                </TextLink>
              ) : disclosures.supportEmail ? (
                disclosures.supportEmail
              ) : (
                <span className="text-ink-muted">Not configured by merchant</span>
              )}
            </dd>
          </div>

          <div className="min-w-0 space-y-1">
            <dt className="text-xs font-medium uppercase tracking-wide text-ink-subtle">
              Support Phone
            </dt>
            <dd className="break-words text-ink">
              {phoneHref && disclosures.supportPhone ? (
                <TextLink
                  href={phoneHref.href}
                  variant="inline"
                  className="underline underline-offset-4"
                >
                  {disclosures.supportPhone}
                </TextLink>
              ) : disclosures.supportPhone ? (
                disclosures.supportPhone
              ) : (
                <span className="text-ink-muted">Not configured by merchant</span>
              )}
            </dd>
          </div>
        </dl>

        <Text variant="subtle" className="text-xs">
          Storefront registration address and tax registration details appear only where supplied in
          merchant policy copy.
        </Text>
      </Stack>
    </section>
  );
}
