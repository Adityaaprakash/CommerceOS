"use client";

import * as React from "react";
import { ChevronLeft, ChevronRight, Expand } from "lucide-react";
import { Button, MediaFrame, cn } from "@commerceos/ui";
import type { ProductGalleryImageModel } from "../../lib/storefront/product-detail-types";
import { ProductMediaDialog } from "./ProductMediaDialog";

export interface ProductGalleryProps {
  readonly productTitle: string;
  readonly images: readonly ProductGalleryImageModel[];
}

export function ProductGallery({ productTitle, images }: ProductGalleryProps) {
  const [selectedMediaId, setSelectedMediaId] = React.useState<string | null>(null);
  const [dialogOpen, setDialogOpen] = React.useState(false);

  const matchedIndex = selectedMediaId
    ? images.findIndex((image) => image.mediaId === selectedMediaId)
    : -1;
  const safeIndex = matchedIndex >= 0 ? matchedIndex : 0;
  const activeImage = images[safeIndex] ?? null;
  const hasMultiple = images.length > 1;

  const selectIndex = React.useCallback(
    (nextIndex: number) => {
      if (images.length === 0) {
        setSelectedMediaId(null);
        return;
      }
      const wrapped = ((nextIndex % images.length) + images.length) % images.length;
      setSelectedMediaId(images[wrapped]?.mediaId ?? null);
    },
    [images],
  );

  const handleGalleryKeyDown = React.useCallback(
    (event: React.KeyboardEvent<HTMLDivElement>) => {
      if (!hasMultiple || dialogOpen) {
        return;
      }
      if (event.key === "ArrowLeft") {
        event.preventDefault();
        selectIndex(safeIndex - 1);
      } else if (event.key === "ArrowRight") {
        event.preventDefault();
        selectIndex(safeIndex + 1);
      }
    },
    [hasMultiple, dialogOpen, safeIndex, selectIndex],
  );

  if (!activeImage) {
    return (
      <div data-slot="product-gallery" className="min-w-0">
        <MediaFrame src={null} alt={productTitle} ratio="4/5" loading="eager" />
      </div>
    );
  }

  return (
    <div data-slot="product-gallery" className="min-w-0 space-y-3" onKeyDown={handleGalleryKeyDown}>
      <div className="relative">
        <button
          type="button"
          onClick={() => setDialogOpen(true)}
          aria-label={`View larger image: ${activeImage.alt}`}
          data-slot="gallery-enlarge-trigger"
          className="group relative block w-full overflow-hidden rounded-[8px] text-left focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-focus"
        >
          <MediaFrame
            src={activeImage.src}
            alt={activeImage.alt}
            ratio="4/5"
            loading={safeIndex === 0 ? "eager" : "lazy"}
            fetchPriority={safeIndex === 0 ? "high" : "auto"}
            className="transition-colors duration-200 group-hover:border-border-hover"
          />
          <span className="pointer-events-none absolute right-3 bottom-3 inline-flex items-center gap-1.5 rounded-full border border-border bg-surface/92 px-3 py-1.5 text-xs font-medium text-ink shadow-xs">
            <Expand className="h-3.5 w-3.5" aria-hidden="true" />
            <span>View larger</span>
          </span>
        </button>

        {hasMultiple ? (
          <div className="mt-3 flex items-center justify-between gap-2 sm:hidden">
            <Button
              type="button"
              variant="outline"
              size="sm"
              aria-label="Previous product image"
              onClick={() => selectIndex(safeIndex - 1)}
            >
              <ChevronLeft className="h-4 w-4" aria-hidden="true" />
              <span>Previous</span>
            </Button>
            <span className="text-xs text-ink-muted">
              {safeIndex + 1} / {images.length}
            </span>
            <Button
              type="button"
              variant="outline"
              size="sm"
              aria-label="Next product image"
              onClick={() => selectIndex(safeIndex + 1)}
            >
              <span>Next</span>
              <ChevronRight className="h-4 w-4" aria-hidden="true" />
            </Button>
          </div>
        ) : null}
      </div>

      {hasMultiple ? (
        <div className="flex items-center justify-between gap-3">
          <ul
            aria-label="Product image thumbnails"
            className="flex min-w-0 flex-1 items-center gap-2.5 overflow-x-auto py-1"
          >
            {images.map((image, idx) => {
              const isSelected = idx === safeIndex;
              return (
                <li key={image.mediaId} className="shrink-0">
                  <button
                    type="button"
                    aria-pressed={isSelected}
                    aria-label={`View image ${idx + 1} of ${images.length}: ${image.alt}`}
                    onClick={() => selectIndex(idx)}
                    data-slot="gallery-thumbnail"
                    className={cn(
                      "block w-16 overflow-hidden rounded-[6px] border transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus sm:w-20",
                      isSelected
                        ? "border-accent ring-2 ring-accent/25"
                        : "border-border hover:border-border-hover",
                    )}
                  >
                    <MediaFrame
                      src={image.src}
                      alt={image.alt}
                      ratio="4/5"
                      loading="lazy"
                      className="rounded-none border-0"
                    />
                  </button>
                </li>
              );
            })}
          </ul>

          <div className="hidden shrink-0 items-center gap-1.5 sm:flex">
            <Button
              type="button"
              variant="outline"
              size="sm"
              aria-label="Previous product image"
              onClick={() => selectIndex(safeIndex - 1)}
            >
              <ChevronLeft className="h-4 w-4" aria-hidden="true" />
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              aria-label="Next product image"
              onClick={() => selectIndex(safeIndex + 1)}
            >
              <ChevronRight className="h-4 w-4" aria-hidden="true" />
            </Button>
          </div>
        </div>
      ) : null}

      <ProductMediaDialog
        open={dialogOpen}
        onClose={() => setDialogOpen(false)}
        productTitle={productTitle}
        images={images}
        activeIndex={safeIndex}
        onSelectIndex={selectIndex}
      />
    </div>
  );
}
