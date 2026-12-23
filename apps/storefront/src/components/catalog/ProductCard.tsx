import Link from "next/link";
import { MediaFrame, PriceDisplay } from "@commerceos/ui";
import type { StorefrontProductCardModel } from "../../lib/storefront/content-types";

export interface ProductCardProps {
  readonly product: StorefrontProductCardModel;
  readonly priorityImage?: boolean;
}

export function ProductCard({ product, priorityImage = false }: ProductCardProps) {
  const categoryLabel = product.categoryTitles[0] ?? null;

  return (
    <article data-slot="product-card" className="group flex min-w-0 flex-col">
      <Link
        href={product.href}
        prefetch={false}
        className="flex min-w-0 flex-col gap-3 rounded-[8px] focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-focus"
      >
        <MediaFrame
          src={product.primaryImage?.src ?? null}
          alt={product.primaryImage?.alt ?? product.title}
          ratio="4/5"
          loading={priorityImage ? "eager" : "lazy"}
          fetchPriority={priorityImage ? "high" : "auto"}
          className="transition-colors duration-200 group-hover:border-border-hover"
        />

        <div className="flex min-w-0 flex-col gap-1">
          {categoryLabel ? (
            <span className="truncate text-[11px] font-medium uppercase tracking-[0.08em] text-ink-subtle">
              {categoryLabel}
            </span>
          ) : null}

          <h3 className="line-clamp-2 break-words text-sm font-medium leading-snug text-ink group-hover:underline group-hover:underline-offset-4 md:text-base">
            {product.title}
          </h3>

          {product.price ? (
            product.price.isRange ? (
              <div data-slot="price-display" className="inline-flex flex-wrap items-baseline gap-2">
                <span className="cos-tabular text-base font-semibold text-ink">
                  {product.price.formattedPrice}
                </span>
              </div>
            ) : (
              <PriceDisplay
                amountMinor={product.price.minAmountMinor}
                compareAtMinor={product.price.compareAtMinor}
                currency={product.price.currency}
              />
            )
          ) : (
            <span className="text-xs text-ink-muted">Pricing unavailable</span>
          )}
        </div>
      </Link>
    </article>
  );
}
