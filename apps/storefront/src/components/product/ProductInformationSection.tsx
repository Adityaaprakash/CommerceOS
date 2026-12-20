import Link from "next/link";
import { Heading, TextLink } from "@commerceos/ui";
import type { ProductDetailModel } from "../../lib/storefront/product-detail-types";

export interface ProductInformationSectionProps {
  readonly product: ProductDetailModel;
  readonly publishedPageSlugs?: readonly string[];
}

const POLICY_LINK_MAP: ReadonlyArray<{ readonly slug: string; readonly label: string }> = [
  { slug: "shipping-and-delivery", label: "Shipping and delivery terms" },
  { slug: "returns-and-refunds", label: "Returns and refund policy" },
];

export function ProductInformationSection({
  product,
  publishedPageSlugs = [],
}: ProductInformationSectionProps) {
  const availableSlugs = new Set(publishedPageSlugs);
  const policyLinks = POLICY_LINK_MAP.filter((entry) => availableSlugs.has(entry.slug));
  const hasSpecs = product.attributes.length > 0 || product.countryOfOriginLabel !== null;

  if (!hasSpecs && policyLinks.length === 0) {
    return null;
  }

  return (
    <section
      aria-label="Product specifications and disclosures"
      data-slot="product-information-section"
      className="space-y-6 border-t border-border pt-6"
    >
      {hasSpecs ? (
        <div className="space-y-3">
          <Heading as="h2" variant="card">
            Product specifications
          </Heading>
          <dl className="grid grid-cols-1 gap-x-6 gap-y-3 text-sm sm:grid-cols-2">
            {product.attributes.map((attr) => (
              <div key={attr.code} className="min-w-0">
                <dt className="text-xs font-medium uppercase tracking-[0.06em] text-ink-subtle">
                  {attr.label}
                </dt>
                <dd className="mt-0.5 break-words text-ink">{attr.values.join(", ")}</dd>
              </div>
            ))}
            {product.countryOfOriginLabel ? (
              <div className="min-w-0">
                <dt className="text-xs font-medium uppercase tracking-[0.06em] text-ink-subtle">
                  Country of origin
                </dt>
                <dd className="mt-0.5 break-words text-ink">{product.countryOfOriginLabel}</dd>
              </div>
            ) : null}
          </dl>
        </div>
      ) : null}

      {policyLinks.length > 0 ? (
        <div className="space-y-2 border-t border-border pt-4">
          <Heading as="h2" variant="card">
            Store policies
          </Heading>
          <ul className="flex flex-wrap gap-x-5 gap-y-2 text-sm">
            {policyLinks.map((policy) => (
              <li key={policy.slug}>
                <TextLink asChild variant="subtle" className="underline underline-offset-4">
                  <Link href={`/pages/${encodeURIComponent(policy.slug)}`} prefetch={false}>
                    {policy.label}
                  </Link>
                </TextLink>
              </li>
            ))}
          </ul>
        </div>
      ) : null}
    </section>
  );
}
