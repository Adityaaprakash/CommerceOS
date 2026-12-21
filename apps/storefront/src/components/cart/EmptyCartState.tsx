import Link from "next/link";
import { ShoppingBag } from "lucide-react";
import { Button, EmptyState } from "@commerceos/ui";

export interface EmptyCartStateProps {
  readonly compact?: boolean;
  readonly onContinueShopping?: () => void;
}

export function EmptyCartState({
  compact = false,
  onContinueShopping,
}: EmptyCartStateProps): React.JSX.Element {
  return (
    <div data-slot="empty-cart-state">
      <EmptyState
        className={compact ? "border-none bg-transparent px-2 py-8" : undefined}
        icon={<ShoppingBag className="h-5 w-5" aria-hidden="true" />}
        title="Your shopping bag is empty"
        description="Explore published pieces and custom configurations to start building your bag."
        action={
          <Button
            asChild
            variant="primary"
            size={compact ? "sm" : "md"}
            onClick={onContinueShopping}
          >
            <Link href="/products" prefetch={false}>
              Browse catalog
            </Link>
          </Button>
        }
      />
    </div>
  );
}
