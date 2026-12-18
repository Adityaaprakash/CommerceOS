import Link from "next/link";
import { Container, Divider, Text, TextLink } from "@commerceos/ui";
import type { StorefrontFooterData } from "../../lib/navigation/storefront-navigation";

export interface StorefrontFooterProps {
  readonly data: StorefrontFooterData;
}

export function StorefrontFooter({ data }: StorefrontFooterProps) {
  const hasLinks = data.navigationLinks.length > 0 || data.publishedPages.length > 0;
  const hasSupport = Boolean(
    data.supportEmail ||
    data.supportPhone ||
    data.grievanceOfficerName ||
    data.grievanceOfficerContact,
  );

  return (
    <footer className="border-t border-border bg-surface">
      <Container className="py-10 md:py-12">
        <div className="grid grid-cols-1 gap-8 md:grid-cols-3">
          <div className="min-w-0 space-y-2">
            <p className="break-words text-base font-semibold tracking-tight text-ink">
              {data.brandName}
            </p>
            {data.tagline ? (
              <Text variant="muted" className="max-w-sm break-words">
                {data.tagline}
              </Text>
            ) : null}
            {data.legalName && data.legalName !== data.brandName ? (
              <Text variant="subtle" className="break-words">
                {data.legalName}
              </Text>
            ) : null}
          </div>

          <div className="min-w-0 space-y-3">
            <Text variant="caption">Browse &amp; Information</Text>
            {hasLinks ? (
              <nav aria-label="Footer navigation">
                <ul className="flex flex-col gap-2">
                  {data.navigationLinks.map((item) => (
                    <li key={item.href}>
                      <TextLink asChild variant="subtle" className="text-sm">
                        <Link href={item.href} prefetch={false}>
                          {item.label}
                        </Link>
                      </TextLink>
                    </li>
                  ))}
                  {data.publishedPages.map((page) => (
                    <li key={page.href}>
                      <TextLink asChild variant="subtle" className="text-sm">
                        <Link href={page.href} prefetch={false}>
                          {page.label}
                        </Link>
                      </TextLink>
                    </li>
                  ))}
                </ul>
              </nav>
            ) : (
              <Text variant="muted">Storefront pages will appear here once published.</Text>
            )}
          </div>

          <div className="min-w-0 space-y-3">
            <Text variant="caption">Customer Support</Text>
            {hasSupport ? (
              <dl className="space-y-1.5 text-sm text-ink-muted">
                {data.supportEmail ? (
                  <div className="break-all">
                    <dt className="sr-only">Support email</dt>
                    <dd>
                      <TextLink href={`mailto:${data.supportEmail}`} variant="subtle">
                        {data.supportEmail}
                      </TextLink>
                    </dd>
                  </div>
                ) : null}
                {data.supportPhone ? (
                  <div>
                    <dt className="sr-only">Support phone</dt>
                    <dd>{data.supportPhone}</dd>
                  </div>
                ) : null}
                {data.grievanceOfficerName || data.grievanceOfficerContact ? (
                  <div className="pt-1 text-xs text-ink-subtle">
                    <dt className="font-medium text-ink-muted">Grievance Contact</dt>
                    <dd className="break-words">
                      {[data.grievanceOfficerName, data.grievanceOfficerContact]
                        .filter(Boolean)
                        .join(" · ")}
                    </dd>
                  </div>
                ) : null}
              </dl>
            ) : (
              <Text variant="muted">Merchant support contact details are not configured.</Text>
            )}
          </div>
        </div>

        <Divider className="my-8" />

        <div className="flex flex-col gap-2 text-xs text-ink-subtle sm:flex-row sm:items-center sm:justify-between">
          <p className="break-words">
            &copy; {new Date().getUTCFullYear()} {data.copyrightHolder}
          </p>
          <p>Powered by CommerceOS</p>
        </div>
      </Container>
    </footer>
  );
}
