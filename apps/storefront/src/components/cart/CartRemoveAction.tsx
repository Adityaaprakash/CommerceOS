"use client";

import * as React from "react";
import { Trash2 } from "lucide-react";
import { Button } from "@commerceos/ui";

export interface CartRemoveActionProps {
  readonly itemId: string;
  readonly productTitle: string;
  readonly sku: string;
  readonly pending?: boolean;
  readonly disabled?: boolean;
  readonly onRemove: () => void;
}

export function CartRemoveAction({
  itemId,
  productTitle,
  sku,
  pending = false,
  disabled = false,
  onRemove,
}: CartRemoveActionProps): React.JSX.Element {
  const labelSuffix = sku ? ` (${sku})` : "";
  return (
    <Button
      type="button"
      variant="ghost"
      size="sm"
      disabled={disabled || pending}
      loading={pending}
      loadingText="Removing…"
      onClick={onRemove}
      data-slot="cart-remove-action"
      data-item-id={itemId}
      aria-label={`Remove ${productTitle}${labelSuffix} from bag`}
      className="min-h-11 gap-1.5 px-2.5 text-xs text-ink-muted hover:text-danger"
    >
      <Trash2 className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
      <span>Remove</span>
    </Button>
  );
}
