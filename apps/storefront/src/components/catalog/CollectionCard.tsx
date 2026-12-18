import Link from "next/link";
import { ArrowRight } from "lucide-react";
import type { StorefrontCollectionCardModel } from "../../lib/storefront/content-types";

export interface CollectionCardProps {
  readonly collection: StorefrontCollectionCardModel;
}

export function CollectionCard({ collection }: CollectionCardProps) {
  const monogram = collection.title.trim().slice(0, 1).toUpperCase() || "C";

  return (
    <article
      data-slot="collection-card"
      className="group flex min-w-0 flex-col rounded-[8px] border border-border bg-surface transition-colors duration-200 hover:border-border-hover"
    >
      <Link
        href={collection.href}
        prefetch={false}
        className="flex h-full min-w-0 flex-col justify-between gap-5 p-6 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
      >
        <div className="flex min-w-0 flex-col gap-3">
          <span
            aria-hidden="true"
            className="inline-flex h-10 w-10 items-center justify-center rounded-[6px] border border-border bg-surface-subtle text-sm font-semibold text-ink"
          >
            {monogram}
          </span>

          <h3 className="break-words text-lg font-semibold tracking-tight text-ink group-hover:underline group-hover:underline-offset-4">
            {collection.title}
          </h3>

          {collection.description ? (
            <p className="line-clamp-3 break-words text-sm leading-relaxed text-ink-muted">
              {collection.description}
            </p>
          ) : null}
        </div>

        <span className="inline-flex items-center gap-1.5 text-sm font-medium text-accent-ink">
          View collection
          <ArrowRight
            className="h-4 w-4 shrink-0 transition-transform duration-200 group-hover:translate-x-0.5"
            aria-hidden="true"
          />
        </span>
      </Link>
    </article>
  );
}
