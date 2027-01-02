import Link from "next/link";
import { Container, Divider, Text, TextLink } from "@commerceos/ui";
import type { StorefrontFooterData } from "../../lib/navigation/storefront-navigation";

export interface StorefrontFooterProps {
  readonly data: StorefrontFooterData;
}

export function StorefrontFooter({ data }: StorefrontFooterProps) {
  const publishedHrefs = new Set(data.publishedPages.map((page) => page.href));
  const uniqueBrowseLinks = data.navigationLinks.filter((item) => !publishedHrefs.has(item.href));
  const baseBrowseLinks = uniqueBrowseLinks.length > 0 ? uniqueBrowseLinks : data.navigationLinks;
  const browseLinks =
    baseBrowseLinks.length > 0 && !baseBrowseLinks.some((item) => item.href === "/products")
      ? [...baseBrowseLinks, { label: "Catalog", href: "/products" }]
      : baseBrowseLinks;
  const hasNavLinks = browseLinks.length > 0;
  const hasPages = data.publishedPages.length > 0;
  const hasSupport = Boolean(
    data.supportEmail ||
    data.supportPhone ||
    data.grievanceOfficerName ||
    data.grievanceOfficerContact,
  );

  return (
    <footer className="border-t border-border bg-surface">
      <Container className="py-10 md:py-12">
        <div className="grid grid-cols-1 gap-8 sm:grid-cols-2 lg:grid-cols-4">
          <div className="min-w-0 space-y-2 sm:col-span-2 lg:col-span-1">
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

          <nav
            aria-label="Footer navigation"
            className="grid grid-cols-1 gap-8 sm:col-span-2 sm:grid-cols-2 lg:col-span-2"
          >
            <div className="min-w-0 space-y-3">
              <Text variant="caption">Browse</Text>
              {hasNavLinks ? (
                <ul className="flex flex-col gap-2">
                  {browseLinks.map((item) => (
                    <li key={item.href}>
                      <TextLink asChild variant="subtle" className="text-sm">
                        <Link href={item.href} prefetch={false}>
                          {item.label}
                        </Link>
                      </TextLink>
                    </li>
                  ))}
                </ul>
              ) : (
                <Text variant="muted">Navigation links will appear once configured.</Text>
              )}
            </div>

            <div className="min-w-0 space-y-3">
              <Text variant="caption">Policies &amp; Info</Text>
              {hasPages ? (
                <ul className="flex flex-col gap-2">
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
              ) : (
                <Text variant="muted">Storefront pages will appear here once published.</Text>
              )}
            </div>
          </nav>

          <div className="min-w-0 space-y-3 sm:col-span-2 lg:col-span-1">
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
          {data.showPlatformBadge ? <p>Powered by CommerceOS</p> : null}
        </div>
      </Container>
    </footer>
  );
}
