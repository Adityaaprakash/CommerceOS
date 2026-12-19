import { Heading, Stack, Text, TextLink } from "@commerceos/ui";
import type { MerchantDisclosureModel } from "../../lib/storefront/page-presentation";
import { sanitizeRichTextHref } from "../../lib/storefront/rich-text";

export interface GrievanceInformationProps {
  readonly disclosures: MerchantDisclosureModel;
}

function resolveGrievanceContactHref(rawContact: string | null): string | null {
  if (!rawContact) {
    return null;
  }
  if (rawContact.includes("@") && !rawContact.includes(" ")) {
    return sanitizeRichTextHref(`mailto:${rawContact}`)?.href ?? null;
  }
  if (/^\+?[0-9][0-9().\s-]{5,24}$/.test(rawContact)) {
    return sanitizeRichTextHref(`tel:${rawContact}`)?.href ?? null;
  }
  return sanitizeRichTextHref(rawContact)?.href ?? null;
}

export function GrievanceInformation({ disclosures }: GrievanceInformationProps) {
  const officerName = disclosures.grievanceOfficerName;
  const officerContact = disclosures.grievanceOfficerContact;
  const contactHref = resolveGrievanceContactHref(officerContact);
  const isConfigured = Boolean(officerName || officerContact);

  return (
    <section
      aria-labelledby="grievance-disclosure-heading"
      data-slot="grievance-disclosure"
      className="rounded-[8px] border border-border bg-surface p-6"
    >
      <Stack gap="md">
        <Stack gap="xs">
          <Text variant="caption" className="text-accent-ink">
            Grievance Redressal
          </Text>
          <Heading id="grievance-disclosure-heading" as="h2" variant="section">
            Customer Grievance Contact
          </Heading>
          <Text variant="muted" className="text-sm">
            Escalation point of contact for order, privacy, or consumer grievance inquiries.
          </Text>
        </Stack>

        {isConfigured ? (
          <dl className="grid grid-cols-1 gap-4 text-sm sm:grid-cols-2">
            <div className="min-w-0 space-y-1">
              <dt className="text-xs font-medium uppercase tracking-wide text-ink-subtle">
                Grievance Officer
              </dt>
              <dd className="break-words font-medium text-ink">
                {officerName ?? (
                  <span className="font-normal text-ink-muted">Not configured by merchant</span>
                )}
              </dd>
            </div>

            <div className="min-w-0 space-y-1">
              <dt className="text-xs font-medium uppercase tracking-wide text-ink-subtle">
                Officer Contact
              </dt>
              <dd className="break-all text-ink">
                {officerContact && contactHref ? (
                  <TextLink
                    href={contactHref}
                    target={contactHref.startsWith("https:") ? "_blank" : undefined}
                    rel={contactHref.startsWith("https:") ? "noopener noreferrer" : undefined}
                    variant="inline"
                    className="underline underline-offset-4"
                  >
                    {officerContact}
                  </TextLink>
                ) : officerContact ? (
                  officerContact
                ) : (
                  <span className="text-ink-muted">Not configured by merchant</span>
                )}
              </dd>
            </div>
          </dl>
        ) : (
          <Text variant="muted" className="text-sm">
            A dedicated grievance officer name or escalation contact has not been published by this
            merchant yet.
          </Text>
        )}
      </Stack>
    </section>
  );
}
