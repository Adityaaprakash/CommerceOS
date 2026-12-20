"use client";

import * as React from "react";
import { ChevronLeft, ChevronRight } from "lucide-react";
import { Button, Dialog, MediaFrame } from "@commerceos/ui";
import type { ProductGalleryImageModel } from "../../lib/storefront/product-detail-types";

export interface ProductMediaDialogProps {
  readonly open: boolean;
  readonly onClose: () => void;
  readonly productTitle: string;
  readonly images: readonly ProductGalleryImageModel[];
  readonly activeIndex: number;
  readonly onSelectIndex: (nextIndex: number) => void;
}

export function ProductMediaDialog({
  open,
  onClose,
  productTitle,
  images,
  activeIndex,
  onSelectIndex,
}: ProductMediaDialogProps) {
  const safeIndex = images.length > 0 ? Math.min(Math.max(activeIndex, 0), images.length - 1) : 0;
  const activeImage = images[safeIndex] ?? null;
  const hasMultiple = images.length > 1;

  React.useEffect(() => {
    if (!open || !hasMultiple) {
      return;
    }
    function handleKeyDown(event: KeyboardEvent) {
      if (event.key === "ArrowLeft") {
        event.preventDefault();
        onSelectIndex((safeIndex - 1 + images.length) % images.length);
      } else if (event.key === "ArrowRight") {
        event.preventDefault();
        onSelectIndex((safeIndex + 1) % images.length);
      }
    }
    document.addEventListener("keydown", handleKeyDown);
    return () => {
      document.removeEventListener("keydown", handleKeyDown);
    };
  }, [open, hasMultiple, safeIndex, images.length, onSelectIndex]);

  if (!activeImage) {
    return null;
  }

  return (
    <Dialog
      open={open}
      onClose={onClose}
      title={`${productTitle} (${safeIndex + 1} of ${images.length})`}
      description={activeImage.alt}
      closeLabel="Close image enlargement"
      className="max-w-2xl"
    >
      <div className="space-y-4" data-slot="product-media-dialog">
        <div className="mx-auto max-w-md">
          <MediaFrame src={activeImage.src} alt={activeImage.alt} ratio="4/5" loading="eager" />
        </div>

        {hasMultiple ? (
          <div className="flex flex-wrap items-center justify-between gap-3 border-t border-border pt-3">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => onSelectIndex((safeIndex - 1 + images.length) % images.length)}
              aria-label="Previous enlarged image"
            >
              <ChevronLeft className="h-4 w-4" aria-hidden="true" />
              <span>Previous</span>
            </Button>

            <span className="text-xs font-medium text-ink-muted">
              Image {safeIndex + 1} of {images.length}
            </span>

            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => onSelectIndex((safeIndex + 1) % images.length)}
              aria-label="Next enlarged image"
            >
              <span>Next</span>
              <ChevronRight className="h-4 w-4" aria-hidden="true" />
            </Button>
          </div>
        ) : null}
      </div>
    </Dialog>
  );
}
